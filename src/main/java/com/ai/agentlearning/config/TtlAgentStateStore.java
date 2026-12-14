package com.ai.agentlearning.config;

import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.state.VersionedState;
import io.agentscope.extensions.redis.state.RedisAgentStateStore;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.UnifiedJedis;

/**
 * 为 AgentScope 的 Redis 会话状态键增加<b>滑动空闲过期时间</b>（装饰器）。
 *
 * <p><b>解决的问题</b>：{@link RedisAgentStateStore} 写状态时只 SET/HSET，从不设置过期时间。
 * 实测写入后三类键的 TTL 恒为 {@code -1}（永不过期），意味着「热状态」会无限期占用 Redis，
 * 而 {@code agent.memory.state-idle-ttl-hours} 这个配置项此前没有任何消费方。
 * 结果是冷启动恢复（{@code ContextRecoveryMiddleware}）在真实运行中几乎不会触发——
 * 状态不会因空闲而过期，只有 Redis 内存压力驱逐或人工删除才会丢。本类补上这一环：
 * 每当会话被读取或写入，就把它的键续期到「空闲 TTL」，真正空闲超过 TTL 的会话自动消失。
 *
 * <p><b>装饰器必须透传乐观锁能力</b>：{@link AgentStateStore} 对 {@code supportsVersioning} /
 * {@code getVersioned} / {@code saveIfVersion} 都提供了默认实现（分别是「不支持版本」「版本恒为 -1」
 * 「无条件覆盖并返回 -1」）。如果只覆盖读写方法而不覆盖这三个，AgentScope 的 CAS 通道会被<b>静默关掉</b>，
 * 上层的冲突策略形同虚设——这是装饰器最容易踩的坑。
 *
 * <p><b>键布局</b>：本类按 {@code KeyLayoutVersion.V0}（SDK 默认布局）拼键，规则经实测确认：
 * <pre>
 *   slot      = normalizeUser(userId) + "/" + sessionId      // userId 为 null/空白时归一化为 __anon__
 *   状态键     = 前缀 + slot + ":" + stateName
 *   版本键     = 状态键 + ":ver"
 *   索引键     = 前缀 + slot + ":_keys"
 *   列表键     = 状态键 + ":list"
 *   列表摘要键  = 列表键 + ":_hash"
 * </pre>
 * 若将来在 {@code MemoryConfiguration} 里切换到 V1 布局，这里的拼接规则必须同步修改，
 * 否则会续期到不存在的键上——而 {@code EXPIRE} 对不存在的键是空操作，不会报错，
 * 问题会以「TTL 仍然恒为 -1」的形式静默存在。
 */
final class TtlAgentStateStore implements AgentStateStore {

    private static final Logger LOGGER = LoggerFactory.getLogger(TtlAgentStateStore.class);

    /** 乐观锁版本键相对状态键的后缀；与 SDK 的 {@code RedisStateVersionSupport.VERSION_SUFFIX} 一致。 */
    private static final String VERSION_SUFFIX = ":ver";
    /** 会话键索引（记录该会话有哪些状态键）的后缀；与 SDK 的 {@code KEYS_SUFFIX} 一致。 */
    private static final String KEYS_SUFFIX = ":_keys";
    /** 列表状态键相对状态键的后缀；与 SDK 的 {@code LIST_SUFFIX} 一致。 */
    private static final String LIST_SUFFIX = ":list";
    /** 列表增量写入的摘要键后缀；SDK 用它判断列表是否需要整体重写。 */
    private static final String LIST_HASH_SUFFIX = ":_hash";
    /** userId 为 null 或空白时 SDK 使用的匿名用户段；续期必须用同一个值，否则续期到不存在的键。 */
    private static final String ANON_USER = "__anon__";

    /**
     * 原子续期脚本：给传入的全部键设置同一个空闲过期时间。
     *
     * <p>必须放在一次 EVAL 里执行，而不是逐个调用 EXPIRE，原因有两个：
     * <ol>
     *   <li><b>防止版本键比状态键活得久</b>。状态键、版本键、索引键是三个独立的 Redis 键，
     *       如果分三次 EXPIRE，进程恰好在中间被杀，就会留下「状态键已过期、版本键还在」的组合。
     *       此时 AgentScope 读到状态不存在、期望版本为 0，而 Redis 里残留的版本号仍是旧值，
     *       CAS 必然失败；配合 {@code ConflictPolicy.FAIL} 会让这个会话此后每一轮都冲突，
     *       永久写不进去。</li>
     *   <li><b>多次往返压成一次</b>。一轮问答至少触发两次续期（读状态、写状态），
     *       合并后每轮省掉 4 次网络往返。</li>
     * </ol>
     * Redis 单线程执行整个脚本，脚本内的时间取自脚本开始时的缓存值，因此各键拿到的
     * 过期时刻一致，不存在先后偏差。
     */
    private static final String REFRESH_SCRIPT = """
            for i = 1, #KEYS do
              redis.call('EXPIRE', KEYS[i], ARGV[1])
            end
            return 1
            """;

    /** AgentScope 提供的 Redis 状态读写实现；本类只在其读写前后追加续期。 */
    private final RedisAgentStateStore delegate;
    /** 用于执行续期脚本。 */
    private final UnifiedJedis jedis;
    /** AgentScope 状态键所使用的应用隔离前缀。 */
    private final String prefix;
    /** Redis 短期状态的滑动空闲过期秒数。 */
    private final long ttlSeconds;
    /** 续期失败计数；续期是尽力而为的旁路操作，失败不应阻断对话，但必须可观测。 */
    private final Counter refreshFailureCounter;

    /**
     * 创建状态存储装饰器。
     *
     * @param delegate     底层 Redis 状态存储
     * @param jedis        续期用的 Redis 客户端
     * @param prefix       状态键前缀；必须与构建 delegate 时传入的 keyPrefix 完全一致
     * @param ttlSeconds   滑动空闲过期秒数；必须大于零
     * @param meterRegistry 指标注册中心，用于记录续期失败次数
     * @throws IllegalArgumentException ttlSeconds 非正——拒绝「状态永不过期」的无效配置，
     *         避免配置写错时静默退化成无过期、Redis 持续增长
     */
    TtlAgentStateStore(RedisAgentStateStore delegate, UnifiedJedis jedis, String prefix,
            long ttlSeconds, MeterRegistry meterRegistry) {
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("状态空闲过期时长必须大于零");
        }
        this.delegate = delegate;
        this.jedis = jedis;
        this.prefix = prefix;
        this.ttlSeconds = ttlSeconds;
        this.refreshFailureCounter = Counter.builder("agent.memory.state.ttl.refresh.failures")
                .description("会话状态键续期失败次数")
                .register(meterRegistry);
    }

    /**
     * 保存单个状态，随后为该状态的三个键（状态键、版本键、索引键）设置空闲过期时间。
     *
     * <p>由 AgentScope 在一轮推理结束写回状态时调用。续期失败只记指标与告警：
     * 状态此时已经成功写入，若因为续期失败而向上抛异常，会让本轮对话在「状态已落盘」
     * 的情况下被判定为失败，重试反而造成重复写入。
     *
     * @param userId    用户标识；为 null 或空白时 SDK 归一化为 {@code __anon__}
     * @param sessionId 会话标识
     * @param stateName 状态键名；AgentScope 主状态固定为 {@code agent_state}
     * @param state     待写入状态
     */
    @Override
    public void save(String userId, String sessionId, String stateName, State state) {
        delegate.save(userId, sessionId, stateName, state);
        expire(stateKeys(userId, sessionId, stateName));
    }

    /**
     * 保存状态列表，随后为列表键、列表摘要键和索引键设置空闲过期时间。
     *
     * <p>列表状态不产生版本键（实测确认），因此续期集合与单状态不同；
     * 列表摘要键必须一起续期——它缺失时 SDK 会判定列表需要整体重写，
     * 造成不必要的全量重写与潜在的数据丢失风险。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @param stateName 状态键名
     * @param states    待写入状态列表
     */
    @Override
    public void save(String userId, String sessionId, String stateName, List<? extends State> states) {
        delegate.save(userId, sessionId, stateName, states);
        expire(listKeys(userId, sessionId, stateName));
    }

    /**
     * 读取单个状态；仅当状态存在时续期。
     *
     * <p>读不到说明会话是新的或已过期，给不存在的键设置过期时间没有意义，
     * 反而会让索引键凭空虚增一条记录。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @param stateName 状态键名
     * @param type      状态类型
     * @param <T>       状态类型参数
     * @return 状态值；不存在时为空
     */
    @Override
    public <T extends State> Optional<T> get(String userId, String sessionId, String stateName, Class<T> type) {
        Optional<T> value = delegate.get(userId, sessionId, stateName, type);
        if (value.isPresent()) {
            expire(stateKeys(userId, sessionId, stateName));
        }
        return value;
    }

    /**
     * 读取状态列表；仅当列表非空时续期。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @param stateName 状态键名
     * @param type      状态类型
     * @param <T>       状态类型参数
     * @return 状态列表；不存在时为空列表
     */
    @Override
    public <T extends State> List<T> getList(String userId, String sessionId, String stateName, Class<T> type) {
        List<T> values = delegate.getList(userId, sessionId, stateName, type);
        if (!values.isEmpty()) {
            expire(listKeys(userId, sessionId, stateName));
        }
        return values;
    }

    /**
     * 声明本存储支持乐观锁版本。
     *
     * <p>这是打通 CAS 的总开关：AgentScope 写状态前会先读本方法，为 false 时直接走无条件
     * {@code save()}，冲突策略完全不生效。接口默认实现返回 false，所以装饰器必须显式委托。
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
     * <p>AgentScope 用它取得本轮写入所依据的期望版本号。只有命中才续期，
     * 理由与 {@link #get} 一致。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @param stateName 状态键名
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
            expire(stateKeys(userId, sessionId, stateName));
        }
        return value;
    }

    /**
     * 以「期望版本」为条件写入状态，仅在版本未变时生效；成功后为相关键续期。
     *
     * <p>底层 Redis 用一段 Lua 脚本完成「读当前版本 → 比对 → 写状态并递增版本」，
     * 整个过程在 Redis 单线程里原子执行，不存在「两个实例同时读到同一版本、各自判定通过」的窗口。
     * 传入 {@link AgentStateStore#UNVERSIONED} 时底层走无条件写分支，用于首次创建状态。
     *
     * <p><b>只有 CAS 成功才续期</b>：返回 {@link AgentStateStore#UNVERSIONED} 说明有别的写入者
     * 抢先改过并已自行续期，此处再续期虽无害，但会把「发生过冲突」这个信号在 TTL 层面抹平。
     *
     * <p><b>续期失败不能上抛</b>：CAS 一旦成功，状态与版本号都已变更。此时若续期抛异常，
     * 调用方会认为本次写入失败并重试，而重试拿到的仍是旧期望版本，CAS 必然失败——
     * 一个已经成功的写入会被误判为冲突。因此续期异常只记指标与告警。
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
            expire(stateKeys(userId, sessionId, stateName));
        }
        return newVersion;
    }

    /**
     * 查询底层存储中是否存在该会话的状态。
     *
     * <p>只读判定，不续期：存在性探测不代表会话有活跃访问，不应延长其存活时间。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @return 是否存在
     */
    @Override
    public boolean exists(String userId, String sessionId) {
        return delegate.exists(userId, sessionId);
    }

    /**
     * 删除底层存储中属于该会话的全部状态键。
     *
     * <p>不续期：键即将消失，续期反而可能让残留的索引键多活一个 TTL 周期。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     */
    @Override
    public void delete(String userId, String sessionId) {
        delegate.delete(userId, sessionId);
    }

    /**
     * 列出底层存储中属于该用户的会话 ID。
     *
     * @param userId 用户标识
     * @return 会话 ID 集合
     */
    @Override
    public Set<String> listSessionIds(String userId) {
        return delegate.listSessionIds(userId);
    }

    /**
     * 关闭底层 AgentScope 状态存储。
     *
     * <p>Redis 客户端的生命周期由 Spring 容器管理（{@code MemoryConfiguration.agentJedis}
     * 声明了 {@code destroyMethod = "close"}），本方法只负责透传底层存储自身的释放逻辑。
     */
    @Override
    public void close() {
        delegate.close();
    }

    /**
     * 拼出单状态写入/读取涉及的全部 Redis 键。
     *
     * <p>三类键必须一起过期，否则会遗留无主索引数据，或出现「状态已过期、版本键仍在」
     * 这种会让 CAS 永久失败的组合，具体原因见 {@link #REFRESH_SCRIPT} 的说明。
     *
     * @param userId    用户标识；为 null 或空白时归一化为 {@code __anon__}
     * @param sessionId 会话标识
     * @param stateName 状态键名
     * @return 需要续期的键列表；参数缺失时返回空列表
     */
    private List<String> stateKeys(String userId, String sessionId, String stateName) {
        String slot = slot(userId, sessionId, stateName);
        if (slot == null) {
            return List.of();
        }
        String stateKey = prefix + slot + ":" + stateName;
        return List.of(stateKey, stateKey + VERSION_SUFFIX, prefix + slot + KEYS_SUFFIX);
    }

    /**
     * 拼出列表状态写入/读取涉及的全部 Redis 键。
     *
     * <p>列表状态不写版本键（实测确认），但会额外产生列表键与列表摘要键。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @param stateName 状态键名
     * @return 需要续期的键列表；参数缺失时返回空列表
     */
    private List<String> listKeys(String userId, String sessionId, String stateName) {
        String slot = slot(userId, sessionId, stateName);
        if (slot == null) {
            return List.of();
        }
        String listKey = prefix + slot + ":" + stateName + LIST_SUFFIX;
        return List.of(listKey, listKey + LIST_HASH_SUFFIX, prefix + slot + KEYS_SUFFIX);
    }

    /**
     * 拼出 V0 布局的键空间槽位段：{@code 归一化userId + "/" + sessionId}。
     *
     * <p>userId 的归一化规则必须与 SDK 完全一致，否则续期会落到不存在的键上，
     * 而 {@code EXPIRE} 对不存在的键是空操作，不会报错——问题会以「TTL 仍然恒为 -1」
     * 的形式静默存在。
     *
     * <p>userId 允许为 null 或空白——SDK 的 {@code normalizeUser} 会把两者都归一化为
     * {@code __anon__}（实测确认），此处必须用同一规则，否则匿名会话的续期会落到不存在的键上。
     * sessionId 为空白时 SDK 自身会抛 {@code IllegalArgumentException}，不会走到续期。
     *
     * @param userId    用户标识；null 或空白时归一化为 {@code __anon__}
     * @param sessionId 会话标识
     * @param stateName 状态键名
     * @return 槽位段；sessionId 或 stateName 缺失时返回 null
     */
    private static String slot(String userId, String sessionId, String stateName) {
        if (sessionId == null || sessionId.isBlank()
                || stateName == null || stateName.isBlank()) {
            return null;
        }
        String normalizedUser = (userId == null || userId.isBlank()) ? ANON_USER : userId;
        return normalizedUser + "/" + sessionId;
    }

    /**
     * 在一次 EVAL 里为全部键设置相同的空闲过期时间。
     *
     * <p><b>失败不上抛</b>：续期是尽力而为的旁路操作。此时状态读写已经成功，
     * 若因为续期失败而向上抛异常，调用方会把一次已经成功的写入判为失败并重试，
     * 而重试拿到的仍是旧期望版本，CAS 必然失败——把「续期抖动」放大成「写入冲突」。
     * 代价只是该会话可能提前过期并触发一次冷启动恢复，属于可接受的降级。
     *
     * @param keys 需要续期的键；空列表时不做任何操作
     */
    private void expire(List<String> keys) {
        if (keys.isEmpty()) {
            return;
        }
        try {
            jedis.eval(REFRESH_SCRIPT, keys, List.of(Long.toString(ttlSeconds)));
        } catch (RuntimeException error) {
            // 只记录不抛出：状态已落盘，续期失败最多导致该会话提前过期并触发冷恢复。
            refreshFailureCounter.increment();
            LOGGER.warn("会话状态键续期失败，该会话可能提前过期：keys={} err={}",
                    keys, error.getClass().getSimpleName());
        }
    }
}
