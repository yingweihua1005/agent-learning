package com.ai.agentlearning.config;

import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** userIds 按完整的 tenant.account 映射业务用户，未配置时只允许调用公共工具。 */
@ConfigurationProperties("agent.mcp")
public record McpProperties(
        boolean enabled,
        String name,
        String url,
        Duration timeout,
        Duration initTimeout,
        Map<String, Long> userIds,
        String callerSecret) {

    public McpProperties {
        userIds = userIds == null ? Map.of() : Map.copyOf(userIds);
    }
}