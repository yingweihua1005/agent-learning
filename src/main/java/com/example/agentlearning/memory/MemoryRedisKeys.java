package com.example.agentlearning.memory;

/**
 * 短期记忆的 Redis 键空间集中定义。
 *
 * <p>会话状态键由 AgentScope 的 {@code RedisAgentStateStore} 按
 * {@code 前缀 + userId + "/" + sessionId + ":agent_state"} 拼出，摘要消息和最近几轮原文
 * 都在这同一个 key 的 {@code context} 数组里——这正是本分支要讲解的核心落点。
 * 其余键（失败计数）单独分片，TTL 兜底自愈。
 */
public final class MemoryRedisKeys {

    /** 会话内压缩的连续失败计数前缀，后接 sessionId。 */
    public static final String COMPACTION_FAILURES = "agent-learning:short-term:compaction:failures:";

    private MemoryRedisKeys() {
    }

    /** 压缩失败计数键：每个会话一个，TTL 到期自动清零。 */
    public static String compactionFailures(String sessionId) {
        return COMPACTION_FAILURES + sessionId;
    }
}
