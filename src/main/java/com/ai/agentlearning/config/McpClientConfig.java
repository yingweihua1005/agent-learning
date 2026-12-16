package com.ai.agentlearning.config;

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.tool.mcp.McpContentConverter;
import io.agentscope.core.tool.mcp.McpTool;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import jakarta.annotation.PreDestroy;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/** 管理一个受信任的 MCP 连接。连接按应用共享，身份仅用于当前工具调用。 */
@Component
public class McpClientConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger(McpClientConfig.class);
    private static final String CALLER_TOKEN = "callerToken";

    private final McpProperties properties;
    private final Counter failures;
    private final AtomicInteger registeredTools;
    private Toolkit toolkit;
    private McpClientWrapper client;

    public McpClientConfig(McpProperties properties, MeterRegistry registry) {
        this.properties = properties;
        failures = registry.counter("agent.mcp.connect.failure");
        registeredTools = registry.gauge("agent.mcp.registered.tools", new AtomicInteger());
    }

    synchronized void register(Toolkit toolkit) {
        if (!properties.enabled()) return;
        this.toolkit = toolkit;
        connect();
    }

    McpClientWrapper createClient() {
        return McpClientBuilder.create(properties.name())
                .streamableHttpTransport(properties.url())
                .timeout(properties.timeout())
                .initializationTimeout(properties.initTimeout())
                .buildSync();
    }

    /** 初次接入失败时保留本地问答。定时重试只负责建连，不重放业务调用。 */
    @Scheduled(initialDelayString = "${agent.mcp.retry-delay:PT30S}", fixedDelayString = "${agent.mcp.retry-delay:PT30S}")
    synchronized void connect() {
        if (toolkit == null || client != null) return;
        var batch = new LinkedHashMap<String, McpTool>();
        try {
            client = createClient();
            client.initialize().block();
            var tools = client.listTools().blockOptional().orElseThrow();
            for (var tool : tools) {
                if (toolkit.getTool(tool.name()) != null || batch.containsKey(tool.name())) {
                    throw new IllegalArgumentException("MCP 工具名称冲突: " + tool.name());
                }
                batch.put(tool.name(), adapt(tool, client));
            }
            batch.values().forEach(toolkit::registerAgentTool);
            registeredTools.set(batch.size());
            LOGGER.info("MCP 接入完成: client={}, tools={}", properties.name(), batch.size());
        } catch (RuntimeException e) {
            batch.forEach(toolkit::removeToolIfSame);
            closeClient();
            failures.increment();
            LOGGER.warn("MCP 接入失败，将自动重试: client={}, error={}", properties.name(), e.getClass().getSimpleName());
        }
    }

    /** 只看服务端声明的顶层字段。静态 preset 无法隔离并发会话，因此在执行时读取 RuntimeContext。 */
    private McpTool adapt(Tool tool, McpClientWrapper remote) {
        var schema = tool.inputSchema();
        boolean protectedTool = schema != null && schema.properties() != null
                && schema.properties().containsKey(CALLER_TOKEN);
        var parameters = McpTool.convertMcpSchemaToParameters(schema, Set.of(CALLER_TOKEN));
        boolean readOnly = tool.annotations() != null && Boolean.TRUE.equals(tool.annotations().readOnlyHint());
        return new McpTool(tool.name(), tool.description(), parameters, tool.outputSchema(),
                remote, null, remote.getName(), readOnly) {
            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam call) {
                if (!protectedTool && !call.getInput().containsKey(CALLER_TOKEN)) return super.callAsync(call);
                var arguments = new HashMap<>(call.getInput());
                arguments.remove(CALLER_TOKEN);
                if (protectedTool) {
                    var context = call.getRuntimeContext();
                    String token = McpCallerToken.forSubject(context == null ? null : context.getUserId(), properties);
                    if (token == null) return Mono.just(ToolResultBlock.error("当前账号未获此工具的访问授权"));
                    arguments.put(CALLER_TOKEN, token);
                }
                // 签名仅进入出站参数，避免写回模型消息或进入 McpTool 的输入调试日志。
                return remote.callTool(tool.name(), arguments)
                        .map(McpContentConverter::convertCallToolResult)
                        .onErrorReturn(ToolResultBlock.error("远端工具调用失败"));
            }
        };
    }

    @PreDestroy
    synchronized void destroy() {
        toolkit = null;
        closeClient();
    }

    private void closeClient() {
        if (client == null) return;
        try {
            client.close();
        } catch (RuntimeException e) {
            LOGGER.warn("关闭 MCP 客户端失败: {}", e.getClass().getSimpleName());
        } finally {
            client = null;
            registeredTools.set(0);
        }
    }
}