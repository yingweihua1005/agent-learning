package com.ai.agentlearning.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 短期会话记忆使用的 Redis 连接配置和运行限制。 */
@ConfigurationProperties("agent.memory")
public record MemoryProperties(
        /** AgentScope 状态存储使用的 Redis 连接地址。 */
        String redisUrl,
        /** 会话空闲达到该时长后，从 Redis 中删除对应状态。 */
        Duration stateTtl,
        /** 每轮对话完成后，AgentState 上下文最多保留的消息数。 */
        int maxHistoryMessages) {

    /** 启动时校验记忆配置，避免无效参数导致清理机制失效。 */
    public MemoryProperties {
        if (redisUrl == null || redisUrl.isBlank()) {
            throw new IllegalArgumentException("agent.memory.redis-url must be configured");
        }
        if (stateTtl == null || stateTtl.isZero() || stateTtl.isNegative()) {
            throw new IllegalArgumentException("agent.memory.state-ttl must be positive");
        }
        if (maxHistoryMessages < 2 || maxHistoryMessages % 2 != 0) {
            throw new IllegalArgumentException("agent.memory.max-history-messages must be an even number of at least 2");
        }
    }
}
