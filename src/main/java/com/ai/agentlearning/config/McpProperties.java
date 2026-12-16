package com.ai.agentlearning.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 绑定 {@code agent.mcp.*} 配置，描述本工程作为 MCP 客户端要接入的远端 Server。
 *
 * <p>本阶段只接一个 Streamable HTTP Server（分享重点），因此用单个端点而非 server 列表；
 * 多 server 是后续演进方向，届时改为 {@code List<Server>} 并在配置类里循环注册。
 * 字段全部用 record 表达，与 {@link AgentProperties} 的配置风格保持一致。
 *
 * @param enabled      接入总开关；关闭时不建连、不注册任何 MCP 工具，便于灰度对照
 * @param name         客户端逻辑名，用于 Toolkit 内注册/移除工具的键，必须唯一
 * @param url          Streamable HTTP 端点，如 http://127.0.0.1:8081/mcp
 * @param timeout      单次工具调用超时；远端不可达时避免拖死问答链路
 * @param initTimeout  建连与初始化超时；仅启动阶段生效
 * @param demoUserId   演示用固定登录用户 ID；callerToken 按它签发（分享简化，见文档）
 * @param callerSecret 与 MCP Server 一致的共享密钥，用于 HMAC 签发 callerToken
 */
@ConfigurationProperties("agent.mcp")
public record McpProperties(
        boolean enabled,
        String name,
        String url,
        Duration timeout,
        Duration initTimeout,
        long demoUserId,
        String callerSecret) {
}
