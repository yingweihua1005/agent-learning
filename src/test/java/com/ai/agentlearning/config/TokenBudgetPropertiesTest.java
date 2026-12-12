package com.ai.agentlearning.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link TokenBudgetProperties} 单元测试：验证启动期的配置校验能拦住无效预算，
 * 避免"裁剪永远追不上准入"这类配错后在线上才暴露的问题。
 */
class TokenBudgetPropertiesTest {

    /** 合法配置：历史预算小于整包上限，编码非空。 */
    @Test
    @DisplayName("合法配置通过校验")
    void acceptsValidConfig() {
        assertDoesNotThrow(() -> new TokenBudgetProperties(true, 32000, 24000, "cl100k_base"));
    }

    /** 整包上限必须为正。 */
    @Test
    @DisplayName("拒绝非正的整包上限")
    void rejectsNonPositiveInputLimit() {
        assertThrows(IllegalArgumentException.class,
                () -> new TokenBudgetProperties(true, 0, 100, "cl100k_base"));
    }

    /** 历史预算必须小于整包上限，否则裁剪无意义。 */
    @Test
    @DisplayName("拒绝历史预算不小于整包上限")
    void rejectsHistoryNotBelowInputLimit() {
        assertThrows(IllegalArgumentException.class,
                () -> new TokenBudgetProperties(true, 32000, 32000, "cl100k_base"));
        assertThrows(IllegalArgumentException.class,
                () -> new TokenBudgetProperties(true, 32000, 40000, "cl100k_base"));
    }

    /** 编码名必须配置，否则计量器无法初始化。 */
    @Test
    @DisplayName("拒绝空编码名")
    void rejectsBlankEncoding() {
        assertThrows(IllegalArgumentException.class,
                () -> new TokenBudgetProperties(true, 32000, 24000, "  "));
    }
}
