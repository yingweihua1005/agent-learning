package com.ai.agentlearning.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.VersionedState;
import io.agentscope.extensions.redis.state.RedisAgentStateStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.JedisPooled;

/**
 * {@link TtlAgentStateStore} 的集成测试：验证「状态键真正带上了滑动空闲过期时间」。
 *
 * <p><b>为什么是集成测试而不是纯单元测试</b>：本类的全部价值在于「Redis 里那三个键的 TTL
 * 从 -1 变成配置值」。用 mock 验证不了这件事——mock 只能证明「调用了 EXPIRE」，
 * 不能证明「拼出来的键名与 SDK 实际写入的键名一致」。而键名拼错时 {@code EXPIRE} 对不存在的键
 * 是空操作，不会抛异常，TTL 依然是 -1，缺陷会静默存在。因此这里用真实 Redis，
 * 直接断言「SDK 写出的键」与「装饰器续期的键」是同一批。
 *
 * <p>Redis 不可用时整类跳过（{@code assumeTrue}）：本类验证的是 TTL 语义，
 * 不该因为环境没起 Redis 而让构建失败；但也不能用 mock 假装通过。
 */
class TtlAgentStateStoreTest {

    /** 测试专用键前缀；与业务前缀隔离，用完即删。 */
    private static final String PREFIX = "ttl-test:";
    /** 测试用空闲过期秒数；取小值便于断言边界。 */
    private static final long TTL_SECONDS = 120L;
    /** Redis 连接地址；与 application.yml 的默认值一致。 */
    private static final String REDIS_URL = "redis://localhost:6379";

    /** 底层 Redis 客户端；测试前后用它清理探针键。 */
    private JedisPooled jedis;
    /** 被测装饰器。 */
    private TtlAgentStateStore store;

    /**
     * 每个用例前建立连接并构造装饰器；Redis 不可用则跳过整个用例。
     */
    @BeforeEach
    void setUp() {
        jedis = new JedisPooled(REDIS_URL);
        try {
            jedis.ping();
        } catch (RuntimeException error) {
            Assumptions.assumeTrue(false, "Redis 不可用，跳过 TTL 集成测试：" + error.getClass().getSimpleName());
        }
        cleanProbeKeys();
        RedisAgentStateStore delegate = RedisAgentStateStore.builder()
                .jedisClient(jedis)
                .keyPrefix(PREFIX)
                .build();
        store = new TtlAgentStateStore(delegate, jedis, PREFIX, TTL_SECONDS, new SimpleMeterRegistry());
    }

    /** 每个用例后清理探针键，避免污染后续用例与真实业务键空间。 */
    @AfterEach
    void tearDown() {
        if (jedis != null) {
            cleanProbeKeys();
            jedis.close();
        }
    }

    /** 单状态写入后，状态键、版本键、索引键三者都必须带过期时间——这正是修复前 TTL 恒为 -1 的缺口。 */
    @Test
    void singleStateKeysExpireAfterSave() {
        store.save("u1", "s1", "agent_state", AgentState.builder().build());

        assertTtlSet(PREFIX + "u1/s1:agent_state");
        assertTtlSet(PREFIX + "u1/s1:agent_state:ver");
        assertTtlSet(PREFIX + "u1/s1:_keys");
    }

    /** 列表状态写入后，列表键与列表摘要键也要过期；列表不产生版本键。 */
    @Test
    void listStateKeysExpireAfterSave() {
        AgentState state = AgentState.builder().build();
        store.save("u1", "s1", "mylist", List.of(state, state));

        assertTtlSet(PREFIX + "u1/s1:mylist:list");
        assertTtlSet(PREFIX + "u1/s1:mylist:list:_hash");
        assertTtlSet(PREFIX + "u1/s1:_keys");
        // 列表状态不写版本键：确认装饰器没有给不存在的键空转续期。
        assertFalse(jedis.exists(PREFIX + "u1/s1:mylist:ver"), "列表状态不应产生版本键");
    }

    /** 读取命中时续期：滑动过期意味着「只要还在用就不会消失」。 */
    @Test
    void getRefreshesTtlWhenStatePresent() {
        store.save("u1", "s1", "agent_state", AgentState.builder().build());
        // 人为把 TTL 压低，模拟「已经空闲了一段时间」，再读一次验证它被拉回配置值。
        String stateKey = PREFIX + "u1/s1:agent_state";
        jedis.expire(stateKey, 5);

        store.get("u1", "s1", "agent_state", AgentState.class);

        assertEquals(TTL_SECONDS, jedis.ttl(stateKey), "读取命中后应续期回配置的空闲时长");
    }

    /** 读取未命中时不得凭空造键：给不存在的键续期没有意义，且会污染索引键。 */
    @Test
    void getDoesNotCreateKeysWhenAbsent() {
        store.get("u1", "never-existed", "agent_state", AgentState.class);

        Set<String> keys = jedis.keys(PREFIX + "u1/never-existed*");
        assertTrue(keys.isEmpty(), "读取不存在的会话不应产生任何键，实际：" + keys);
    }

    /** CAS 成功才续期；CAS 失败说明别的写入者已抢先并自行续期，此处不应再动 TTL。 */
    @Test
    void saveIfVersionRefreshesOnlyOnSuccess() {
        AgentState state = AgentState.builder().build();
        store.save("u1", "s1", "agent_state", state);
        String stateKey = PREFIX + "u1/s1:agent_state";

        VersionedState<AgentState> versioned = store.getVersioned("u1", "s1", "agent_state", AgentState.class);
        assertTrue(versioned.isPresent(), "刚写入的状态应能读到");
        long expected = versioned.version();

        jedis.expire(stateKey, 5);
        long newVersion = store.saveIfVersion("u1", "s1", "agent_state", state, expected);
        assertTrue(newVersion != AgentStateStore.UNVERSIONED, "版本匹配时 CAS 应成功");
        assertEquals(TTL_SECONDS, jedis.ttl(stateKey), "CAS 成功后应续期");

        // 用一个已经过期的期望版本再写一次：必然冲突，且不应续期。
        jedis.expire(stateKey, 5);
        long conflictVersion = store.saveIfVersion("u1", "s1", "agent_state", state, expected - 1);
        assertEquals(AgentStateStore.UNVERSIONED, conflictVersion, "过期版本号应导致 CAS 失败");
        assertEquals(5, jedis.ttl(stateKey), "CAS 失败时不应续期，否则会抹平冲突信号");
    }

    /** 匿名用户：userId 为 null 时 SDK 归一化为 __anon__，装饰器必须续期到同一个槽位。 */
    @Test
    void anonymousUserSlotGetsTtl() {
        store.save(null, "s2", "agent_state", AgentState.builder().build());

        assertTtlSet(PREFIX + "__anon__/s2:agent_state");
        assertTtlSet(PREFIX + "__anon__/s2:_keys");
    }

    /** 乐观锁能力必须透传：装饰器若漏掉这个方法，AgentScope 的 CAS 通道会被静默关掉。 */
    @Test
    void versioningCapabilityIsDelegated() {
        assertTrue(store.supportsVersioning(), "装饰器必须透传底层存储的版本能力");
    }

    /** 非正过期时长必须在构造期就拒绝，避免配置写错时静默退化成「状态永不过期」。 */
    @Test
    void rejectsNonPositiveTtl() {
        RedisAgentStateStore delegate = RedisAgentStateStore.builder()
                .jedisClient(jedis)
                .keyPrefix(PREFIX)
                .build();
        assertThrows(IllegalArgumentException.class, () -> new TtlAgentStateStore(
                delegate, jedis, PREFIX, 0L, new SimpleMeterRegistry()));
        assertThrows(IllegalArgumentException.class, () -> new TtlAgentStateStore(
                delegate, jedis, PREFIX, -1L, new SimpleMeterRegistry()));
    }

    /** 删除不续期：键即将消失，续期只会让残留索引键多活一个周期。 */
    @Test
    void deleteDoesNotRefreshTtl() {
        store.save("u1", "s1", "agent_state", AgentState.builder().build());
        store.delete("u1", "s1");

        Set<String> keys = jedis.keys(PREFIX + "u1/s1*");
        assertTrue(keys.isEmpty(), "删除后不应残留任何键，实际：" + keys);
    }

    /**
     * 断言某个键存在且带上了配置的空闲过期时间。
     *
     * <p>同时校验上界：TTL 不应显著超过配置值，否则说明续期用了错误的时长。
     *
     * @param key Redis 键
     */
    private void assertTtlSet(String key) {
        assertTrue(jedis.exists(key), "键应存在：" + key);
        long ttl = jedis.ttl(key);
        assertTrue(ttl > 0 && ttl <= TTL_SECONDS,
                "键应带空闲过期时间且不超过配置值：" + key + " ttl=" + ttl);
    }

    /** 清理本测试写入的全部探针键。 */
    private void cleanProbeKeys() {
        Set<String> keys = jedis.keys(PREFIX + "*");
        if (!keys.isEmpty()) {
            jedis.del(keys.toArray(new String[0]));
        }
    }
}
