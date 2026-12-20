package com.ai.agentlearning.agent.main;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.ai.agentlearning.agent.sub.order.OrderAgent;
import com.ai.agentlearning.config.McpProperties;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Toolkit;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 来源的选择发生在装配时。将两个同名服务合并到领域，可能造成同名工具误用另一套业务身份。 */
class MainAgentConfigurationTest {
    private McpProperties settings(boolean enabled) {
        return new McpProperties(enabled, "local", "http://localhost", Duration.ofSeconds(1),
                Duration.ofSeconds(1), Map.of(), null, List.of(
                        new McpProperties.Client("first", "http://localhost", Map.of(), null),
                        new McpProperties.Client("second", "http://localhost", Map.of(), null)), 1, 1, List.of());
    }

    @Test void multipleSourcesRequireAnExplicitExistingId() {
        var catalog = new Toolkit();
        assertThrows(IllegalArgumentException.class, () ->
                MainAgentConfiguration.select(catalog, settings(true), OrderAgent.DOMAIN, ""));
        assertThrows(IllegalArgumentException.class, () ->
                MainAgentConfiguration.select(catalog, settings(true), OrderAgent.DOMAIN, "unknown"));
        assertTrue(MainAgentConfiguration.select(catalog, settings(false), OrderAgent.DOMAIN, "").isEmpty());
    }

    @Test void unguardedToolWithRightNameCannotReceiveOrders() {
        var catalog = new Toolkit();
        var unsigned = mock(AgentTool.class);
        when(unsigned.getName()).thenReturn("second__list_orders");
        catalog.registerAgentTool(unsigned);
        assertTrue(MainAgentConfiguration.select(catalog, settings(true), OrderAgent.DOMAIN, "first").isEmpty());
        assertThrows(IllegalStateException.class, () ->
                MainAgentConfiguration.select(catalog, settings(true), OrderAgent.DOMAIN, "second"));
    }
}
