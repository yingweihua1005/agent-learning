package com.ai.agentlearning.agent.sub;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.ai.agentlearning.agent.sub.order.OrderAgent;
import com.ai.agentlearning.agent.sub.ticket.TicketAgent;
import com.ai.agentlearning.config.McpProperties;
import com.ai.agentlearning.config.McpToolRegistrar;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Toolkit;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

/** 来源的选择发生在装配时。将两个同名服务合并到领域，可能造成同名工具误用另一套业务身份。 */
class SubAgentConfigurationTest {
    private McpProperties settings(boolean enabled) {
        return new McpProperties(enabled, "local", "http://localhost", Duration.ofSeconds(1),
                Duration.ofSeconds(1), Map.of(), null, List.of(
                        new McpProperties.Client("first", "http://localhost", Map.of(), null),
                        new McpProperties.Client("second", "http://localhost", Map.of(), null)), 1, 1, List.of());
    }

    @Test void bindsClientIdsUnderTheirOwnRoles() {
        var env = new MockEnvironment()
                .withProperty("agent.sub-agents.order.mcp-client", "first")
                .withProperty("agent.sub-agents.ticket.mcp-client", "second");
        var agents = Binder.get(env).bind("agent.sub-agents", SubAgentProperties.class).get();
        assertEquals("first", agents.order().mcpClient());
        assertEquals("second", agents.ticket().mcpClient());
    }

    @Test void omittedRoleCanUseTheOnlyServer() {
        var env = new MockEnvironment().withProperty("agent.sub-agents.order.mcp-client", "local");
        var agents = Binder.get(env).bind("agent.sub-agents", SubAgentProperties.class).get();
        assertNotNull(agents.ticket());
        var single = new McpProperties(true, "local", "http://localhost", Duration.ofSeconds(1),
                Duration.ofSeconds(1), Map.of(), null, List.of(), 1, 1, List.of());
        assertDoesNotThrow(() -> SubAgentConfiguration.select(new Toolkit(), single,
                TicketAgent.DOMAIN, agents.ticket().mcpClient()));
    }

    @Test void multipleSourcesRequireAnExplicitExistingId() {
        var catalog = new Toolkit();
        assertThrows(IllegalArgumentException.class, () ->
                SubAgentConfiguration.select(catalog, settings(true), OrderAgent.DOMAIN, ""));
        assertThrows(IllegalArgumentException.class, () ->
                SubAgentConfiguration.select(catalog, settings(true), OrderAgent.DOMAIN, "unknown"));
        assertTrue(SubAgentConfiguration.select(catalog, settings(false), OrderAgent.DOMAIN, "").isEmpty());
    }

    /** 只指定服务。新增或改名后的查询由目录提供，Agent 的定义保持不变。 */
    @Test void agentsSeeOnlyDiscoveredQueriesOnTheirOwnServer() {
        var catalog = new Toolkit();
        var first = discovered(catalog, "first__renamed_lookup", true);
        var extra = discovered(catalog, "first__new_search", true);
        var second = discovered(catalog, "second__recent_cases", true);
        discovered(catalog, "second__write", false);
        try (var registrar = mockStatic(McpToolRegistrar.class)) {
            registrar.when(() -> McpToolRegistrar.requiresIdentity(any())).thenReturn(true);
            var orders = SubAgentConfiguration.select(catalog, settings(true), OrderAgent.DOMAIN, "first");
            var tickets = SubAgentConfiguration.select(catalog, settings(true), TicketAgent.DOMAIN, "second");
            assertEquals(Set.of(first, extra), Set.copyOf(orders));
            assertEquals(List.of(second), tickets);
            // 改用同一个服务时，目录也应相同，不按 Agent 的名称猜测或挑选接口。
            assertEquals(orders, SubAgentConfiguration.select(catalog, settings(true), TicketAgent.DOMAIN, "first"));
        }
    }

    private AgentTool discovered(Toolkit catalog, String name, boolean readOnly) {
        var tool = mock(AgentTool.class);
        when(tool.getName()).thenReturn(name);
        when(tool.isReadOnly()).thenReturn(readOnly);
        catalog.registerAgentTool(tool);
        return tool;
    }

    @Test void unprotectedToolsDoNotEnterPersonalQueries() {
        var catalog = new Toolkit();
        var unsigned = mock(AgentTool.class);
        when(unsigned.getName()).thenReturn("second__list_orders");
        catalog.registerAgentTool(unsigned);
        assertTrue(SubAgentConfiguration.select(catalog, settings(true), OrderAgent.DOMAIN, "first").isEmpty());
        assertTrue(SubAgentConfiguration.select(catalog, settings(true), OrderAgent.DOMAIN, "second").isEmpty());
    }
}
