package com.ai.agentlearning.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.net.ConnectException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/** 只模拟远端 MCP 连接，工具注册、模型参数生成和调用均走真实 Toolkit。 */
class McpToolkitConfigTest {

    private final McpClientWrapper remote = mock(McpClientWrapper.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final Toolkit toolkit = new Toolkit();

    @BeforeEach
    void addLocalTool() {
        toolkit.registerTool(new MemoryTools());
    }

    private McpClientRegistry discover(boolean enabled) {
        var properties = new McpProperties(enabled, "test", "http://localhost/mcp",
                Duration.ofSeconds(10), Duration.ofSeconds(5), Map.of("org.a", 6L, "org.b", 7L),
                "test-secret", List.of(), 2, 10, List.of());
        return new McpToolkitConfig() {
            @Override
            McpClientWrapper createClient(McpProperties.Client client, McpProperties settings) {
                return remote;
            }
        }.mcpClientRegistry(properties, registry);
    }

    private McpClientRegistry register(boolean enabled) {
        var sources = discover(enabled);
        new McpToolRegistrar(sources, registry).register(toolkit, List.of());
        return sources;
    }

    /** 关闭开关时完全不动远端，也不注册任何 MCP 工具。 */
    @Test
    void disabledDoesNotRegister() {
        register(false);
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

        var config = register(true);
        verify(remote).listTools();
        assertEquals(4, toolkit.getToolNames().size());
        assertEquals(3, registry.get("agent.mcp.registered.tools").gauge().value());
        for (var schema : toolkit.getToolSchemas()) {
            if ("memory_save".equals(schema.getName())) continue;
            assertEquals(publicFields, schema.getParameters().get("properties"));
            assertEquals(List.of("ref"), schema.getParameters().get("required"));
        }

        Map<String, Object> expected = Map.of("ref", "a", "callerToken", McpCallerToken.sign(6, "test-secret"));
        invoke(toolkit, "ltm-org.a", "test__new_lookup", Map.of("ref", "a", "callerToken", "forged"));
        invoke(toolkit, "ltm-org.a", "test__new_required", Map.of("ref", "a"));
        invoke(toolkit, "agent-learning-user", "test__get_order", Map.of("ref", "a"));
        verify(remote).callTool(eq("new_lookup"), eq(expected), any());
        verify(remote).callTool(eq("new_required"), eq(expected), any());
        verify(remote).callTool(eq("get_order"), eq(Map.of("ref", "a")), any());
        config.close();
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
        when(remote.callTool(any(), any(), any())).thenReturn(
                Mono.just(McpSchema.CallToolResult.builder().addTextContent("ok").build()));
        register(true);

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(() -> invoke(toolkit, "ltm-org.a", "test__private_lookup", Map.of("ref", "a")));
            var b = pool.submit(() -> invoke(toolkit, "ltm-org.b", "test__private_lookup", Map.of("ref", "b")));
            a.get();
            b.get();
        }
        verify(remote).callTool(eq("private_lookup"), eq(Map.of("ref", "a", "callerToken", McpCallerToken.sign(6, "test-secret"))), any());
        verify(remote).callTool(eq("private_lookup"), eq(Map.of("ref", "b", "callerToken", McpCallerToken.sign(7, "test-secret"))), any());
    }

    /** 未绑定映射、匿名或非 ltm 前缀的用户即便自填 token 也不能调用受保护工具。 */
    @Test
    void unboundOrAnonymousUsersCannotSupplyTheirOwnToken() {
        var fields = Map.<String, Object>of("callerToken", Map.of("type", "string"));
        when(remote.getName()).thenReturn("test");
        when(remote.initialize()).thenReturn(Mono.empty());
        when(remote.listTools()).thenReturn(Mono.just(List.of(tool("private_lookup", fields, List.of()))));
        register(true);

        for (String user : List.of("ltm-other.a", "agent-learning-user", "org.a")) {
            invoke(toolkit, user, "test__private_lookup", Map.of());
            invoke(toolkit, user, "test__private_lookup", Map.of("callerToken", "forged"));
        }
        verify(remote, never()).callTool(any(), any());
        verify(remote, never()).callTool(any(), any(), any());
    }

    @Test
    void retriesOnlyNetworkFailuresAndClosesBothAttempts() {
        when(remote.getName()).thenReturn("test");
        when(remote.initialize()).thenReturn(Mono.empty());
        when(remote.listTools()).thenReturn(Mono.error(new ConnectException("offline")))
                .thenReturn(Mono.just(List.of(tool("available", Map.of(), List.of()))));
        try (var sources = register(true)) {
            assertEquals(2, toolkit.getToolNames().size());
            assertEquals(1, registry.get("agent.mcp.registered.tools").gauge().value());
            verify(remote, times(2)).initialize();
        }
        verify(remote, times(2)).close();
    }

    @Test
    void duplicateOrInvalidNamesFailBeforePublishingAndAreNotRetried() {
        when(remote.getName()).thenReturn("test");
        when(remote.initialize()).thenReturn(Mono.empty());
        var item = tool("lookup", Map.of(), List.of());
        when(remote.listTools()).thenReturn(Mono.just(List.of(item, item)));
        assertThrows(IllegalStateException.class, () -> register(true));
        assertEquals(List.of("memory_save"), List.copyOf(toolkit.getToolNames()));
        verify(remote).close();
        assertEquals(1, registry.get("agent.mcp.connect.failure").counter().count());
        ValidatingMcpClient.validateNames("test__", List.of(tool("x".repeat(58), Map.of(), List.of())));
        for (String bad : List.of("x".repeat(59), "bad.name", " ")) {
            assertThrows(IllegalStateException.class, () -> ValidatingMcpClient.validateNames(
                    "test__", List.of(new McpSchema.Tool(bad, null, null, null, null, null, null))));
        }
    }

    @Test
    void finalCollisionKeepsLocalToolAndDoesNotPublishOtherTools() {
        when(remote.getName()).thenReturn("test");
        when(remote.initialize()).thenReturn(Mono.empty());
        when(remote.listTools()).thenReturn(Mono.just(List.of(
                tool("new_lookup", Map.of(), List.of()), tool("memory_save", Map.of(), List.of()))));
        try (var sources = discover(true)) {
            var local = sources.all().get("test").toolkit().getTool("test__memory_save");
            toolkit.registerAgentTool(local);
            var registrar = new McpToolRegistrar(sources, registry);
            assertThrows(IllegalStateException.class, () -> registrar.register(toolkit, List.of()));
            assertSame(local, toolkit.getTool("test__memory_save"));
            assertEquals(2, toolkit.getToolNames().size());
            assertFalse(toolkit.getToolNames().contains("test__new_lookup"));
        }
    }

    @Test
    void sustainedOutageStopsStartupAfterConfiguredLimit() {
        when(remote.getName()).thenReturn("test");
        when(remote.initialize()).thenReturn(Mono.error(new ConnectException()));
        assertThrows(IllegalStateException.class, () -> register(true));
        verify(remote, times(2)).close();
        assertEquals(1, toolkit.getToolNames().size());
    }

    @Test
    void invalidClientOrDuplicateIdFailsBeforeDiscovery() {
        var valid = new McpProperties.Client("first", "http://localhost/mcp", Map.of(), "not-logged");
        for (var invalid : List.of(valid, new McpProperties.Client("bad.id", valid.url(), null, null),
                new McpProperties.Client("second", "file:///tmp", null, null))) {
            var settings = new McpProperties(true, null, null, Duration.ofSeconds(1), Duration.ofSeconds(1),
                    null, "not-logged", List.of(valid, invalid), 1, 10, List.of());
            assertThrows(IllegalArgumentException.class, settings::configuredClients);
            assertFalse(valid.toString().contains("not-logged"));
            assertFalse(settings.toString().contains("not-logged"));
        }
    }

    @Test
    void publicToolDropsForgedIdentityAndUsesCurrentTurnOnlyOnce() {
        when(remote.getName()).thenReturn("test");
        when(remote.initialize()).thenReturn(Mono.empty());
        when(remote.listTools()).thenReturn(Mono.just(List.of(
                tool("public", Map.of("traceId", Map.of("type", "string")), List.of()))));
        when(remote.callTool(any(), any(), any())).thenReturn(Mono.error(new ConnectException()));
        try (var sources = register(true)) {
            var context = RuntimeContext.builder().userId("ltm-org.a").build();
            context.put("turnId", "real-turn");
            Map<String, Object> input = Map.of("traceId", "wrong", "callerToken", "forged");
            toolkit.getTool("test__public").callAsync(ToolCallParam.builder().runtimeContext(context)
                    .input(input).build()).block(Duration.ofSeconds(5));
            verify(remote).callTool(eq("public"), eq(Map.of("traceId", "real-turn")), any());
            assertEquals("wrong", input.get("traceId"));
        }
    }

    @Test
    void laterClientFailureAlsoClosesEarlierSuccessfulConnection() {
        var first = new McpProperties.Client("first", "http://localhost/mcp", null, null);
        var second = new McpProperties.Client("second", "http://localhost/mcp", null, null);
        var settings = new McpProperties(true, null, null, Duration.ofSeconds(1), Duration.ofSeconds(1),
                null, null, List.of(first, second), 1, 10, List.of());
        when(remote.getName()).thenReturn("first", "second");
        when(remote.initialize()).thenReturn(Mono.empty(), Mono.error(new ConnectException()));
        when(remote.listTools()).thenReturn(Mono.just(List.of(tool("lookup", Map.of(), List.of()))));
        var config = new McpToolkitConfig() {
            @Override
            McpClientWrapper createClient(McpProperties.Client client, McpProperties properties) {
                return remote;
            }
        };
        assertThrows(IllegalStateException.class, () -> config.mcpClientRegistry(settings, registry));
        verify(remote, times(2)).close();
    }

    /** 构造一个带指定字段与必填项的 MCP 工具定义。 */
    private static McpSchema.Tool tool(String name, Map<String, Object> fields, List<String> required) {
        return McpSchema.Tool.builder().name(name).description("test")
                .inputSchema(new McpSchema.JsonSchema("object", fields, required, false, null, null)).build();
    }

    /** 通过真实 Toolkit 触发一次工具调用，模拟指定用户发起。 */
    @Test void traceCountsOnlyRealRemoteRequestsAndDoesNotCollectArguments() {
        when(remote.getName()).thenReturn("test");
        when(remote.callTool(any(),any(),any())).thenReturn(Mono.just(
                McpSchema.CallToolResult.builder().addTextContent("private-response").build()));
        var trace = new com.ai.agentlearning.observability.TurnTrace(50);
        new ValidatingMcpClient(remote,"test__").callTool("orders", Map.of("orderNo","private-id"))
                .contextWrite(c -> c.put(com.ai.agentlearning.observability.TurnTrace.Node.class,trace.root)).block();
        var snapshot = trace.finish("u",new com.ai.agentlearning.entity.TurnExecution("s","t",1),"SUCCEEDED",null);
        assertEquals(1,snapshot.count("MCP"));
        org.junit.jupiter.api.Assertions.assertFalse(snapshot.nodes().toString().contains("private-"));
    }

    private static void invoke(Toolkit toolkit, String user, String name, Map<String, Object> input) {
        var call = ToolUseBlock.builder().name(name).id("call-" + name).input(input).build();
        var context = RuntimeContext.builder().userId(user).build();
        toolkit.callTool(ToolCallParam.builder().runtimeContext(context).toolUseBlock(call).build())
                .block(Duration.ofSeconds(5));
    }
}
