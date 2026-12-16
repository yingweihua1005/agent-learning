package com.ai.agentlearning.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.ai.agentlearning.memory.MemoryTools;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/** 只模拟远端 MCP 连接，工具注册、模型参数生成和调用均走真实 Toolkit。 */
class McpClientConfigTest {

    private final McpClientWrapper remote = mock(McpClientWrapper.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final Toolkit toolkit = new Toolkit();

    @BeforeEach
    void addLocalTool() {
        toolkit.registerTool(new MemoryTools());
    }

    /** 构造被测配置；createClient 被覆写为返回 mock，避免真实网络连接。 */
    private McpClientConfig config(boolean enabled) {
        var properties = new McpProperties(enabled, "test", "http://localhost/mcp",
                Duration.ofSeconds(10), Duration.ofSeconds(5), Map.of("org.a", 6L, "org.b", 7L), "test-secret");
        return new McpClientConfig(properties, registry) {
            @Override
            McpClientWrapper createClient() {
                return remote;
            }
        };
    }

    /** 关闭开关时完全不动远端，也不注册任何 MCP 工具。 */
    @Test
    void disabledDoesNotRegister() {
        config(false).register(toolkit);
        verifyNoInteractions(remote);
        assertEquals(List.of("memory_save"), List.copyOf(toolkit.getToolNames()));
        assertEquals(0, registry.get("agent.mcp.registered.tools").gauge().value());
    }

    /** 按 schema 动态识别受保护工具；模型可见 schema 剔除 callerToken，调用时按当前用户重签。 */
    @Test
    void discoversCallerTokenBySchemaAndOverridesModelInput() {
        var fields = Map.<String, Object>of("ref", Map.of("type", "string"),
                "callerToken", Map.of("type", "string"));
        var publicFields = Map.<String, Object>of("ref", Map.of("type", "string"));
        when(remote.getName()).thenReturn("test");
        when(remote.initialize()).thenReturn(Mono.empty());
        when(remote.listTools()).thenReturn(Mono.just(List.of(
                // 宽松 schema 让伪造参数到达执行层，验证签名始终由客户端决定。
                McpSchema.Tool.builder().name("new_lookup").description("test")
                        .inputSchema(new McpSchema.JsonSchema("object", fields, List.of("ref"), true, null, null)).build(),
                tool("new_required", fields, List.of("ref", "callerToken")),
                tool("get_order", publicFields, List.of("ref")))));
        var ok = Mono.just(McpSchema.CallToolResult.builder().addTextContent("ok").build());
        when(remote.callTool(any(), any(), any())).thenReturn(ok);
        when(remote.callTool(any(), any())).thenReturn(ok);

        var config = config(true);
        config.register(toolkit);
        verify(remote).listTools();
        assertEquals(4, toolkit.getToolNames().size());
        assertEquals(3, registry.get("agent.mcp.registered.tools").gauge().value());
        for (var schema : toolkit.getToolSchemas()) {
            if ("memory_save".equals(schema.getName())) continue;
            assertEquals(publicFields, schema.getParameters().get("properties"));
            assertEquals(List.of("ref"), schema.getParameters().get("required"));
        }

        Map<String, Object> expected = Map.of("ref", "a", "callerToken", McpCallerToken.sign(6, "test-secret"));
        invoke(toolkit, "ltm-org.a", "new_lookup", Map.of("ref", "a", "callerToken", "forged"));
        invoke(toolkit, "ltm-org.a", "new_required", Map.of("ref", "a"));
        invoke(toolkit, "agent-learning-user", "get_order", Map.of("ref", "a"));
        verify(remote).callTool("new_lookup", expected);
        verify(remote).callTool("new_required", expected);
        verify(remote).callTool(eq("get_order"), eq(Map.of("ref", "a")), any());
        config.destroy();
        verify(remote).close();
    }

    /** 同一工具被不同用户并发调用时，各自签出自己的 token，互不串号。 */
    @Test
    void sharedToolSignsEachConcurrentCallForItsOwnSubject() throws Exception {
        var fields = Map.<String, Object>of("callerToken", Map.of("type", "string"),
                "ref", Map.of("type", "string"));
        when(remote.getName()).thenReturn("test");
        when(remote.initialize()).thenReturn(Mono.empty());
        when(remote.listTools()).thenReturn(Mono.just(List.of(tool("private_lookup", fields, List.of()))));
        when(remote.callTool(any(), any())).thenReturn(
                Mono.just(McpSchema.CallToolResult.builder().addTextContent("ok").build()));
        config(true).register(toolkit);

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(() -> invoke(toolkit, "ltm-org.a", "private_lookup", Map.of("ref", "a")));
            var b = pool.submit(() -> invoke(toolkit, "ltm-org.b", "private_lookup", Map.of("ref", "b")));
            a.get();
            b.get();
        }
        verify(remote).callTool("private_lookup", Map.of("ref", "a", "callerToken", McpCallerToken.sign(6, "test-secret")));
        verify(remote).callTool("private_lookup", Map.of("ref", "b", "callerToken", McpCallerToken.sign(7, "test-secret")));
    }

    /** 未绑定映射、匿名或非 ltm 前缀的用户即便自填 token 也不能调用受保护工具。 */
    @Test
    void unboundOrAnonymousUsersCannotSupplyTheirOwnToken() {
        var fields = Map.<String, Object>of("callerToken", Map.of("type", "string"));
        when(remote.getName()).thenReturn("test");
        when(remote.initialize()).thenReturn(Mono.empty());
        when(remote.listTools()).thenReturn(Mono.just(List.of(tool("private_lookup", fields, List.of()))));
        config(true).register(toolkit);

        for (String user : List.of("ltm-other.a", "agent-learning-user", "org.a")) {
            invoke(toolkit, user, "private_lookup", Map.of());
            invoke(toolkit, user, "private_lookup", Map.of("callerToken", "forged"));
        }
        verify(remote, never()).callTool(any(), any());
        verify(remote, never()).callTool(any(), any(), any());
    }

    /** 首次发现失败后定时重试可恢复；重复调用不重复注册，停机后不再重连。 */
    @Test
    void retryRecoversWithoutRegisteringTwiceOrRestartingAfterShutdown() {
        when(remote.getName()).thenReturn("test");
        when(remote.initialize()).thenReturn(Mono.empty());
        when(remote.listTools()).thenReturn(Mono.error(new IllegalStateException("offline")))
                .thenReturn(Mono.just(List.of(tool("available", Map.of(), List.of()))));
        var config = config(true);
        config.register(toolkit);
        assertEquals(1, toolkit.getToolNames().size());
        config.connect();
        config.connect();
        assertEquals(2, toolkit.getToolNames().size());
        assertEquals(1, registry.get("agent.mcp.registered.tools").gauge().value());
        config.destroy();
        config.connect();
        verify(remote, times(2)).initialize();
        verify(remote, times(2)).close();
    }

    /** 远端工具与本地工具同名时整批回滚，不覆盖本地工具也不注册半成品。 */
    @Test
    void nameConflictDoesNotReplaceLocalToolsOrRegisterAPartialBatch() {
        var local = toolkit.getTool("memory_save");
        when(remote.getName()).thenReturn("test");
        when(remote.initialize()).thenReturn(Mono.empty());
        when(remote.listTools()).thenReturn(Mono.just(List.of(
                tool("new_lookup", Map.of(), List.of()),
                tool("memory_save", Map.of(), List.of()))));
        config(true).register(toolkit);

        assertEquals(List.of("memory_save"), List.copyOf(toolkit.getToolNames()));
        assertSame(local, toolkit.getTool("memory_save"));
        verify(remote).close();
    }

    /** 发现失败时关闭连接、记失败指标、保留本地工具，供下次重试。 */
    @Test
    void failedDiscoveryClosesConnectionAndKeepsLocalTools() {
        when(remote.getName()).thenReturn("test");
        when(remote.initialize()).thenReturn(Mono.empty());
        when(remote.listTools()).thenReturn(Mono.error(new IllegalStateException("offline")));
        var config = config(true);
        config.register(toolkit);
        verify(remote).close();
        assertEquals(1, registry.get("agent.mcp.connect.failure").counter().count());
        assertEquals(0, registry.get("agent.mcp.registered.tools").gauge().value());
        assertEquals(List.of("memory_save"), List.copyOf(toolkit.getToolNames()));
        config.destroy();
        verify(remote).close();
    }

    /** 构造一个带指定字段与必填项的 MCP 工具定义。 */
    private static McpSchema.Tool tool(String name, Map<String, Object> fields, List<String> required) {
        return McpSchema.Tool.builder().name(name).description("test")
                .inputSchema(new McpSchema.JsonSchema("object", fields, required, false, null, null)).build();
    }

    /** 通过真实 Toolkit 触发一次工具调用，模拟指定用户发起。 */
    private static void invoke(Toolkit toolkit, String user, String name, Map<String, Object> input) {
        var call = ToolUseBlock.builder().name(name).id("call-" + name).input(input).build();
        var context = RuntimeContext.builder().userId(user).build();
        toolkit.callTool(ToolCallParam.builder().runtimeContext(context).toolUseBlock(call).build())
                .block(Duration.ofSeconds(5));
    }
}
