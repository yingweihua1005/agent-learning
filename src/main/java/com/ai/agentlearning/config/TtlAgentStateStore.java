package com.ai.agentlearning.config;

import com.ai.agentlearning.agent.OwnedStateStore;
import com.ai.agentlearning.concurrency.SessionLock;
import io.agentscope.core.util.JsonUtils;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ClassPathResource;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.state.VersionedState;
import io.agentscope.extensions.redis.state.RedisAgentStateStore;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import redis.clients.jedis.UnifiedJedis;

/**
 * 为 AgentScope 的 Redis 会话状态键和索引键增加滑动空闲过期时间。
 *
 * <p>本类是 {@link RedisAgentStateStore} 的装饰器。除续期外，它还承担一个容易漏掉的职责：
 * <b>把底层存储的乐观锁能力透传出去</b>。{@link AgentStateStore} 对
 * {@code supportsVersioning} / {@code getVersioned} / {@code saveIfVersion} 都提供了默认实现
 * （分别是「不支持版本」「版本恒为 -1」「无条件覆盖并返回 -1」），装饰器如果只覆盖读写方法而
 * 不覆盖这三个，AgentScope 的 CAS 通道就会被静默关掉，{@code ConflictPolicy} 形同虚设。
 */
final class TtlAgentStateStore implements OwnedStateStore {
    private static final String SAVE_OWNED;

    static {
        try {
            SAVE_OWNED = new ClassPathResource("redis/save-owned-state.lua")
                    .getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** 与 AgentScope 2.0.5 的 V0 键布局及 JSON 编码一致。失败返回 SDK 的版本冲突标识。 */
    @Override
    public long saveOwned(String userId, String sessionId, String stateName, State state,
            long expectedVersion, SessionLock lock) {
        String slot = prefix + userId + "/" + sessionId;
        String key = slot + ":" + stateName;
        long result = (Long) jedis.eval(SAVE_OWNED,
                List.of(lock.key(), key, key + VERSION_SUFFIX, slot + KEYS_SUFFIX),
                List.of(lock.token(), Long.toString(expectedVersion), JsonUtils.getJsonCodec().toJson(state),
                        stateName, Long.toString(ttlSeconds)));
        return result < 0 ? AgentStateStore.UNVERSIONED : result;
    }


    /** 乐观锁版本键相对状态键的后缀；与 RedisAgentStateStore 的 V0 键布局保持一致。 */
    private static final String VERSION_SUFFIX = ":ver";
    /** 会话键索引（记录该会话有哪些状态键）的后缀；与 V0 键布局保持一致。 */
    private static final String KEYS_SUFFIX = ":_keys";

    /**
     * 原子续期脚本：给传入的全部键设置同一个空闲过期时间。
     *
     * <p>必须放在一次 EVAL 里执行，而不是逐个调用 EXPIRE，原因有两个：
     * <ol>
     *   <li><b>防止版本键比状态键活得久</b>。状态键、版本键、索引键是三个独立的 Redis 键，
     *       如果分三次 EXPIRE，进程恰好在中间被杀，就会留下「状态键已过期、版本键还在」的组合。
     *       此时 AgentScope 读到状态不存在、期望版本为 0，而 Redis 里的 Lua 脚本
     *       {@code current_version()} 仍返回旧版本号，CAS 必然失败；配合
     *       {@code ConflictPolicy.FAIL} 会让这个会话此后每一轮都 409，永久写不进去。</li>
     *   <li><b>三次往返压成一次</b>。一轮问答至少触发两次续期（读状态、写状态），合并后每轮
     *       省掉 4 次网络往返。</li>
     * </ol>
     * Redis 单线程执行整个脚本，且脚本内的时间取自脚本开始时的缓存值，因此三个键拿到的
     * 过期时刻一致，不存在先后偏差。EXPIRE 对不存在的键是空操作，不会凭空造键。
     */
    private static final String REFRESH_SCRIPT = """
            for i = 1, #KEYS do
              redis.call('EXPIRE', KEYS[i], ARGV[1])
            end
            return 1
            """;

    /** AgentScope 提供的 Redis 状态读写实现。 */
    private final RedisAgentStateStore delegate;
    /** 用于在 AgentScope 保存或读取状态后续期相关 Redis 键。 */
    private final UnifiedJedis jedis;
    /** AgentScope 状态键所使用的应用隔离前缀。 */
    private final String prefix;
    /** Redis 短期状态的滑动空闲过期秒数。 */
    private final long ttlSeconds;

    /** 创建状态存储装饰器，并拒绝可能导致状态永不过期的无效时长。 */
    TtlAgentStateStore(RedisAgentStateStore delegate, UnifiedJedis jedis,
                       String prefix, long ttlSeconds) {
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("状态空闲过期时长必须大于零");
        }
        this.delegate = delegate;
        this.jedis = jedis;
        this.prefix = prefix;
        this.ttlSeconds = ttlSeconds;
    }

    /** 保存单个状态，然后为对应 Redis 键设置空闲过期时间。 */
    @Override
    public void save(String userId, String sessionId, String stateName, State state) {
        delegate.save(userId, sessionId, stateName, state);
        refresh(userId, sessionId, stateName);
    }

    /** 保存多个状态，然后为对应 Redis 键设置空闲过期时间。 */
    @Override
    public void save(String userId, String sessionId, String stateName, List<? extends State> states) {
        delegate.save(userId, sessionId, stateName, states);
        refresh(userId, sessionId, stateName);
    }

    /** 读取状态；状态存在时才续期。 */
    @Override
    public <T extends State> Optional<T> get(String userId, String sessionId, String stateName, Class<T> type) {
        Optional<T> value = delegate.get(userId, sessionId, stateName, type);
        if (value.isPresent()) refresh(userId, sessionId, stateName);
        return value;
    }

    /** 读取状态列表；列表非空时才续期。 */
    @Override
    public <T extends State> List<T> getList(String userId, String sessionId, String stateName, Class<T> type) {
        List<T> values = delegate.getList(userId, sessionId, stateName, type);
        if (!values.isEmpty()) refresh(userId, sessionId, stateName);
        return values;
    }

    /**
     * 声明本存储支持乐观锁版本。
     *
     * <p>这是打通 CAS 的总开关：AgentScope 的 {@code ReActAgent.persistAgentStateCas} 第一步就是
     * 读 {@code supportsVersioning()}，为 false 时直接走无条件 {@code save()}，
     * {@code ConflictPolicy} 完全不生效。接口默认实现返回 false，所以装饰器必须显式委托。
     *
     * @return 底层存储是否支持版本；Redis 实现恒为 true
     */
    @Override
    public boolean supportsVersioning() {
        return delegate.supportsVersioning();
    }

    /**
     * 读取状态及其当前版本号；命中已有状态时顺带续期。
     *
     * <p>AgentScope 在 {@code loadOrCreateAgentStateForSlot} 里用它取得本轮写入所依据的
     * {@code expectedVersion}。只有命中才续期：读不到说明会话是新的或已过期，给不存在的键
     * 设置过期时间没有意义。
     *
     * @param userId    用户标识，用于隔离命名空间
     * @param sessionId 会话标识
     * @param stateName 状态键名；AgentScope 主状态固定为 {@code agent_state}
     * @param type      状态类型
     * @param <T>       状态类型参数
     * @return 状态值与版本号；状态不存在时 {@code isPresent()} 为 false、版本为 0
     */
    @Override
    public <T extends State> VersionedState<T> getVersioned(String userId, String sessionId,
            String stateName, Class<T> type) {
        VersionedState<T> value = delegate.getVersioned(userId, sessionId, stateName, type);
        // 底层实现正常返回非 null；判空只是避免把框架内部异常变成更难定位的 NPE。
        if (value != null && value.isPresent()) {
            refresh(userId, sessionId, stateName);
        }
        return value;
    }

    /**
     * 以「期望版本」为条件写入状态，仅在版本未变时生效。
     *
     * <p>底层 Redis 用一段 Lua 脚本完成「读当前版本 → 比对 → 写状态并递增版本」，整个过程在
     * Redis 单线程里原子执行，因此不存在「两个 Pod 同时读到同一版本、各自判定通过」的窗口。
     * 传入 {@link AgentStateStore#UNVERSIONED} 时底层走无条件写分支，用于首次创建状态。
     *
     * <p><b>只有 CAS 成功才续期</b>：返回 {@link AgentStateStore#UNVERSIONED} 说明有别的写入者
     * 抢先改过并已自行续期，此处再续期虽无害，但会把「发生过冲突」这个信号在 TTL 层面抹平。
     *
     * @param userId          用户标识
     * @param sessionId       会话标识
     * @param stateName       状态键名
     * @param state           待写入状态
     * @param expectedVersion 期望的当前版本；{@link AgentStateStore#UNVERSIONED} 表示无条件写
     * @return 写入后的新版本号；CAS 失败返回 {@link AgentStateStore#UNVERSIONED}
     */
    @Override
    public long saveIfVersion(String userId, String sessionId, String stateName,
            State state, long expectedVersion) {
        long newVersion = delegate.saveIfVersion(userId, sessionId, stateName, state, expectedVersion);
        if (newVersion != AgentStateStore.UNVERSIONED) {
            refresh(userId, sessionId, stateName);
        }
        return newVersion;
    }

    /** 查询底层存储中是否存在该会话的状态。 */
    @Override public boolean exists(String userId, String sessionId) {
        return delegate.exists(userId, sessionId);
    }
    /** 删除底层存储中属于该会话的全部状态键。 */
    @Override public void delete(String userId, String sessionId) {
        delegate.delete(userId, sessionId);
    }
    /** 列出底层存储中属于该用户的会话 ID。 */
    @Override public Set<String> listSessionIds(String userId) {
        return delegate.listSessionIds(userId);
    }
    /** 关闭底层 AgentScope 状态存储。 */
    @Override public void close() { delegate.close(); }

    /**
     * 原子续期状态键、乐观锁版本键和会话键索引。
     *
     * <p>三类键必须一起过期，否则 Redis 中会遗留无主索引数据，或出现「状态已过期、版本键仍在」
     * 这种会让 CAS 永久失败的组合，具体原因见 {@link #REFRESH_SCRIPT} 的说明。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @param stateName 状态键名
     */
    private void refresh(String userId, String sessionId, String stateName) {
        if (userId == null || sessionId == null || stateName == null) return;
        // 键布局与 RedisAgentStateStore 的 V0 布局保持一致：prefix + userId + "/" + sessionId + ":" + stateName。
        // 若将来切换到 V1 布局，这里的拼接规则必须同步修改，否则会续期到不存在的键上。
        String slot = userId + "/" + sessionId;
        List<String> keys = List.of(
                prefix + slot + ":" + stateName,
                prefix + slot + ":" + stateName + VERSION_SUFFIX,
                prefix + slot + KEYS_SUFFIX);
        jedis.eval(REFRESH_SCRIPT, keys, List.of(Long.toString(ttlSeconds)));
    }
}
