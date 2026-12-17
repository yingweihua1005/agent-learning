package com.ai.agentlearning.config;

import static org.junit.jupiter.api.Assertions.*;

import com.ai.agentlearning.memory.MemoryTools;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** 通过 scripts/demo_mcp.py 启动两个真实 MCP 服务。直接调用工具，不依赖模型选中指定函数。 */
class McpRegistrationIT {

    @Test
    void sameNamesUseTheirOwnConnectionsAndSecrets() {
        var config = new MapConfigurationPropertySource();
        config.put("agent.mcp.enabled", "true");
        for (int i = 0; i < 2; i++) {
            String id = i == 0 ? "first" : "second";
            String key = "agent.mcp.clients[" + i + "].";
            String env = "AGENT_IT_" + id.toUpperCase(java.util.Locale.ROOT);
            config.put(key + "id", id);
            config.put(key + "url", System.getenv(env + "_URL"));
            config.put(key + "caller-secret", System.getenv(env + "_SECRET"));
            config.put(key + "user-ids[demo.mcp]", "6");
        }
        var settings = new Binder(config).bind("agent.mcp", McpProperties.class).get();
        var metrics = new SimpleMeterRegistry();
        try (var sources = new McpToolkitConfig().mcpClientRegistry(settings, metrics)) {
            var registrar = new McpToolRegistrar(sources, metrics);
            var main = new Toolkit();
            main.registerTool(new MemoryTools());
            registrar.register(main, settings.excludeTools());
            assertNotNull(main.getTool("memory_save"));
            assertNull(main.getTool("list_orders"));
            int total = sources.all().values().stream().mapToInt(s -> s.toolkit().getToolNames().size()).sum();
            assertEquals(total + 1, main.getToolNames().size());
            for (String id : List.of("first", "second")) {
                String name = id + "__list_orders";
                var original = sources.all().get(id).toolkit().getTool(name);
                assertTrue(original.getParameters().toString().contains("callerToken"));
                var visible = main.getTool(name).getParameters();
                assertFalse(visible.toString().contains("callerToken"));
                assertFalse(visible.toString().contains("traceId"));
                assertSignedQuery(main, name, id);
            }

            var selected = new Toolkit();
            registrar.register(selected, List.of("first", "second"), List.of("first__list_orders"));
            assertNull(selected.getTool("first__list_orders"));
            assertNotNull(selected.getTool("second__list_orders"));
            var filtered = new Toolkit();
            registrar.register(filtered, List.of("first", "second"), List.of("list_orders"));
            assertEquals(total - 2, filtered.getToolNames().size());
            var firstOnly = new Toolkit();
            registrar.register(firstOnly, List.of("first"), List.of());
            assertNull(firstOnly.getTool("second__list_orders"));
            assertNotNull(main.getTool("first__list_orders"));
        }
    }

    private static void assertSignedQuery(Toolkit main, String name, String id) {
        var context = RuntimeContext.builder().userId("ltm-demo.mcp").sessionId("demo").build();
        context.put("turnId", "demo-" + id);
        var call = ToolUseBlock.builder().id("call-" + id).name(name).input(Map.of()).build();
        var result = main.callTool(ToolCallParam.builder().runtimeContext(context).toolUseBlock(call).build())
                .block(Duration.ofSeconds(12));
        assertNotNull(result);
        String content = result.getOutput().stream().filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast).map(TextBlock::getText).collect(java.util.stream.Collectors.joining());
        assertTrue(content.contains("ORD-"), "未收到演示订单，请检查账号、签名和只读测试库");
        assertTrue(content.contains("traceId=demo-" + id + " tool=list_orders"), "请使用支持 traceId 的测试服务");
        System.out.println("PASS " + name + " → " + id + " / list_orders，验签通过，轮次已关联");
    }
}
