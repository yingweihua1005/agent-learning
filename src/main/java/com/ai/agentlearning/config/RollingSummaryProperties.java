package com.ai.agentlearning.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 滚动摘要调用及失败降级的可配置边界。 */
@ConfigurationProperties("agent.memory.summary")
public record RollingSummaryProperties(boolean enabled, int maxTokens, int batchTurns,
        Duration timeout, int failureLimit, Duration cooldown) {

    public RollingSummaryProperties {
        if (maxTokens <= 0 || batchTurns <= 0 || batchTurns > 100 || failureLimit <= 0
                || timeout == null || timeout.isZero() || timeout.isNegative()
                || cooldown == null || cooldown.isZero() || cooldown.isNegative()) {
            throw new IllegalArgumentException("滚动摘要配置无效");
        }
    }
}
