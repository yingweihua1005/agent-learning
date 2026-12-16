package com.ai.agentlearning.config;

import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;

/**
 * 把本工程作为 MCP 客户端接入远端 Server（本阶段为 Streamable HTTP 传输）。
 *
 * <p>职责：启动时按配置建立连接、把 Server 的工具注册进全局 {@link Toolkit}，
 * 通过 {@code presetParameters} 服务端注入 {@code callerToken}（模型不可伪造），
 * 应用关闭时释放连接。该类只影响工具注册表，不改问答链路与记忆逻辑。
 *
 * <p>商用级取舍：MCP Server 是外部依赖，建连失败或超时不能拖垮主问答服务，
 * 因此初始化包在 try/catch 里——失败仅记指标与 warn 日志，应用照常启动（无 MCP 工具可用）。
 * 这是"降级到无该外部工具"语义，与长期记忆 ES 挂掉降级到 MySQL 检索是同一类思路。
 */
@Configuration
public class McpClientConfig {

    private static final Logger LOGGER = LoggerFactory.getLogger(McpClientConfig.class);

    private final McpProperties properties;
    private final Toolkit toolkit;
    private final MeterRegistry meterRegistry;

    /** 成功注册的客户端引用，供关闭时精确释放；null 表示未启用或建连失败。 */
    private McpClientWrapper client;

    /** 注册成功的工具数，用 AtomicInteger 便于 Micrometer 直接读取当前值。 */
    private final AtomicInteger registeredTools = new AtomicInteger(0);

    /** 建连失败计数：区分"未启用"与"启用但失败"，便于监控告警。 */
    private Counter connectFailureCounter;

    public McpClientConfig(McpProperties properties, Toolkit toolkit, MeterRegistry meterRegistry) {
        this.properties = properties;
        this.toolkit = toolkit;
        this.meterRegistry = meterRegistry;
    }

    /**
     * 初始化并注册指标，再按需建连。
     *
     * <p>放在 {@code @PostConstruct}：依赖注入完成后、ReActAgent 首次被使用前执行，
     * 保证工具在第一次问答前已进入 Toolkit。Counter 在此注册，因为 meterRegistry 刚注入进来。
     * 注册顺序上，Spring 不保证本类与 Agent 装配的先后，但两者共享同一个 Toolkit Bean，
     * 无论谁先构造，最终工具表是一致的。
     */
    @PostConstruct
    public void init() {
        // 无论是否启用都注册指标，避免监控面板在开关切换时出现指标断点。
        this.connectFailureCounter = Counter.builder("agent.mcp.connect.failure")
                .register(meterRegistry);
        if (!properties.enabled()) {
            LOGGER.info("MCP 接入未启用（agent.mcp.enabled=false），跳过建连");
            return;
        }
        try {
            registerStreamableClient();
        } catch (Exception e) {
            // 建连失败降级：主问答链路不依赖 MCP 工具，因此只记录不抛出。
            connectFailureCounter.increment();
            LOGGER.warn("MCP Server 建连失败，本应用将以无 MCP 工具状态继续运行: url={}, error={}",
                    properties.url(), e.getClass().getSimpleName());
        }
    }

    /**
     * 建立 Streamable HTTP 连接并把远端工具注册进 Toolkit。
     *
     * <p>关键在 {@code presetParameters}：mcp-test-server 的订单/工单工具要求 {@code callerToken}
     * 由服务端注入、不允许模型填写。这里按演示账号签出一个固定令牌，作为这些工具的预置参数——
     * 模型发来的同名参数会被 SDK 的预设值覆盖，从而无法伪造身份。
     *
     * <p>用 {@code buildSync()} 同步建连；{@code ToolRegistration.apply()} 内部会 block
     * 注册过程，因此工具在方法返回时已可用。超时由 Builder 的 timeout / initializationTimeout 控制。
     */
    private void registerStreamableClient() {
        McpClientBuilder builder = McpClientBuilder.create(properties.name())
                .streamableHttpTransport(properties.url())
                .timeout(properties.timeout())
                .initializationTimeout(properties.initTimeout());
        client = builder.buildSync();

        // 仅为需要鉴权的业务工具预置 callerToken；sum_amounts 等公共工具不注入，保持原样。
        String token = McpCallerToken.sign(properties.demoUserId(), properties.callerSecret());
        Map<String, Map<String, Object>> preset = Map.of(
                "get_order", Map.of("callerToken", token),
                "list_orders", Map.of("callerToken", token),
                "get_ticket", Map.of("callerToken", token),
                "list_tickets", Map.of("callerToken", token));

        // registration().apply() 是官方流式注册入口：mcpClient + group + preset 一次生效。
        // 不指定 group：MCP 工具进入默认的 ungrouped 组，与 memory_save 一样始终下发。
        // 实测自定义组（即便 active=true）的激活态由会话 AgentState 维护，新建会话不会带入，
        // 导致工具注册成功却不出现在模型请求里。ungrouped 是默认下发的组，最稳妥。
        toolkit.registration()
                .mcpClient(client)
                .presetParameters(preset)
                .apply();

        registeredTools.set(toolkit.getToolNames().size());
        // 持有 AtomicInteger 引用注册 gauge，Micrometer 每次抓取都读它的当前值。
        meterRegistry.gauge("agent.mcp.registered.tools", registeredTools, AtomicInteger::get);
        LOGGER.info("MCP 接入完成: url={}, tools={}, demoUser={}",
                properties.url(), registeredTools.get(), properties.demoUserId());
    }

    /**
     * 关闭时释放 MCP 客户端，避免 stdio 子进程泄漏或 HTTP 连接池悬挂。
     *
     * <p>先单独关闭本类持有的 client（精确释放），再由 Toolkit 统一关闭兜底；
     * 关闭异常只记日志，不影响应用停机流程。
     */
    @PreDestroy
    public void destroy() {
        if (client == null) {
            return;
        }
        try {
            client.close();
            LOGGER.info("MCP 客户端已关闭: {}", properties.name());
        } catch (Exception e) {
            LOGGER.warn("关闭 MCP 客户端时发生异常: {}", e.getClass().getSimpleName());
        }
    }
}
