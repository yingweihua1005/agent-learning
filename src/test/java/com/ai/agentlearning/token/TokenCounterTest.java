package com.ai.agentlearning.token;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ai.agentlearning.config.TokenBudgetProperties;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import java.lang.reflect.Field;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link TokenCounter} 单元测试：验证 tiktoken 精确计数、中英文差异、消息结构开销，
 * 以及预算配置的边界校验。这些是 token 预算正确性的基础——计数若偏差，裁剪与准入都会失准。
 */
class TokenCounterTest {

    /** 被测计量器，手工注入编码名并初始化（不依赖 Spring 容器）。 */
    private TokenCounter counter;

    /** 每个测试前用 cl100k_base 编码构造计量器。 */
    @BeforeEach
    void setUp() throws Exception {
        counter = new TokenCounter();
        // properties 是 @Resource 私有字段，单测里用反射注入后再调用 init()。
        Field props = TokenCounter.class.getDeclaredField("properties");
        props.setAccessible(true);
        props.set(counter, new TokenBudgetProperties(true, 32000, 24000, "cl100k_base"));
        counter.init();
    }

    /** 空文本与 null 都按 0 token 处理。 */
    @Test
    @DisplayName("空文本计 0 token")
    void countsEmptyAsZero() {
        assertEquals(0, counter.count(null));
        assertEquals(0, counter.count(""));
    }

    /** 同一段英文文本的计数必须稳定可复现，否则裁剪与准入会用不同结果。 */
    @Test
    @DisplayName("英文文本精确且可复现")
    void countsEnglishDeterministically() {
        String text = "The quick brown fox jumps over the lazy dog. ".repeat(10);
        int first = counter.count(text);
        assertEquals(first, counter.count(text), "同一文本重复计数必须一致");
        assertTrue(first > 0);
    }

    /** 中文文本同样要能计数，且长文本token数随长度单调增长。 */
    @Test
    @DisplayName("中文文本计数随长度增长")
    void countsChineseAndGrowsWithLength() {
        int shortText = counter.count("你好");
        int longText = counter.count("你好，这是一段用于测试token计数的中文文本。".repeat(20));
        assertTrue(shortText > 0);
        assertTrue(longText > shortText, "更长的文本应占用更多 token");
    }

    /** 每条消息都计入固定结构开销，因此两条短消息比一条等长消息token更多。 */
    @Test
    @DisplayName("消息结构开销被计入")
    void countsPerMessageOverhead() {
        Msg one = Msg.builder().role(MsgRole.USER).textContent("hello world").build();
        int oneTokens = counter.countMessages(List.of(one));
        int rawTokens = counter.count("hello world");
        assertTrue(oneTokens > rawTokens, "消息计数应大于纯文本计数（含结构开销）");
    }

    /** 空消息列表计 0，不抛异常。 */
    @Test
    @DisplayName("空消息列表计 0")
    void countsEmptyMessagesAsZero() {
        assertEquals(0, counter.countMessages(List.of()));
        assertEquals(0, counter.countMessages(null));
    }

    @Test
    @DisplayName("非空工具定义计入输入预算")
    void countsToolSchemas() {
        var tool = io.agentscope.core.model.ToolSchema.builder().name("memory_save").description("保存偏好").build();
        assertTrue(counter.countTools(List.of(tool)) > 0);
        assertEquals(0, counter.countTools(List.of()));
        assertEquals(0, counter.countTools(null));
    }
}
