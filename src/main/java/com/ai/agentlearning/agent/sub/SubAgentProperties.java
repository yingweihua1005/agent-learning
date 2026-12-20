package com.ai.agentlearning.agent.sub;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 对应 application.yml 中的 agent.sub-agents。每个角色只引用一个 MCP 客户端 ID，
 * 不复制连接地址、密钥或工具名称。角色定义仍由 Java 代码维护。
 */
@ConfigurationProperties("agent.sub-agents")
public record SubAgentProperties(@DefaultValue Role order, @DefaultValue Role ticket) {
    /** 未指定时保留空值，由装配层判断当前环境是否只有一个可选服务。 */
    public record Role(String mcpClient) {}
}
