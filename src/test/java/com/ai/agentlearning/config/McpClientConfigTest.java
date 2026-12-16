package com.ai.agentlearning.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import io.agentscope.core.tool.Toolkit;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link McpClientConfig} 单元测试：验证开关关闭这一降级路径不触碰工具注册表。
 *
 * <p>不覆盖真实建连——那需要运行的 MCP Server，交由 E2E 脚本验证；这里只锁定
 * "关掉开关就完全不接入" 的契约，避免灰度对照时仍有工具被偷偷注册。
 */
class McpClientConfigTest {

    /** 开关关闭时不得向 Toolkit 注册任何工具，也不得触发连接。 */
    @Test
    @DisplayName("开关关闭时不建连不注册")
    void disabledDoesNotRegister() {
        Toolkit toolkit = mock(Toolkit.class);
        MeterRegistry registry = mock(MeterRegistry.class);
        // 只 mock 指标注册所需的最小返回，避免 NPE。
        org.mockito.Mockito.when(registry.counter(org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(mock(Counter.class));
        McpProperties disabled = new McpProperties(false, "mcp-test-server",
                "http://127.0.0.1:8081/mcp", java.time.Duration.ofSeconds(10),
                java.time.Duration.ofSeconds(5), 6L, "dev-shared-secret-change-me");

        McpClientConfig config = new McpClientConfig(disabled, toolkit, registry);
        assertDoesNotThrow(config::init);
        verifyNoInteractions(toolkit);
    }
}
