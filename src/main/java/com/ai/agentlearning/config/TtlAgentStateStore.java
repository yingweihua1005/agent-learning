package com.ai.agentlearning.config;

import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.extensions.redis.state.RedisAgentStateStore;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import redis.clients.jedis.UnifiedJedis;

/** 为 AgentScope 的 Redis 会话状态键和索引键增加滑动空闲过期时间。 */
final class TtlAgentStateStore implements AgentStateStore {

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
     * 同时续期状态键、乐观锁版本键和会话键索引。
     * 三类键需要一起过期，避免 Redis 中遗留无主索引数据。
     */
    private void refresh(String userId, String sessionId, String stateName) {
        if (userId == null || sessionId == null || stateName == null) return;
        String slot = userId + "/" + sessionId;
        for (String key : List.of(prefix + slot + ":" + stateName,
                prefix + slot + ":" + stateName + ":ver", prefix + slot + ":_keys")) {
            jedis.expire(key, ttlSeconds);
        }
    }
}
