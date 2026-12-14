package com.ai.agentlearning.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.ai.agentlearning.config.MemoryProperties;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import java.lang.reflect.Field;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 压缩守卫三道判定的单元测试：验证「摘要无效/无收益不提交」的商用级失败语义。
 *
 * <p>guard() 是纯判定方法（不触碰 Spring 上下文与 Redis），可直接喂入构造的消息列表，
 * 覆盖 G1 摘要缺失/空串/占位串、G2 压缩无收益、以及全部通过的场景。
 */
class GuardedCompactionMiddlewareTest {

    private GuardedCompactionMiddleware middleware;
    private MemoryProperties properties;

    /** 每个用例前构造中间件并注入配置字段（绕过 Spring 容器，纯逻辑测试）。 */
    @BeforeEach
    void setUp() throws Exception {
        middleware = new GuardedCompactionMiddleware();
        properties = new MemoryProperties();
        setField("properties", properties);
    }

    /** G1：压缩结果里没有摘要消息，必须拒绝提交。 */
    @Test
    void rejectsWhenSummaryMessageMissing() {
        List<Msg> compacted = List.of(
                Msg.builder().role(MsgRole.USER).textContent("问题").build());
        assertEquals("no_summary_message", middleware.guard(1000, compacted));
    }

    /** G1：摘要消息正文为空，必须拒绝。 */
    @Test
    void rejectsWhenSummaryEmpty() {
        List<Msg> compacted = List.of(summary("   "));
        assertEquals("empty_summary", middleware.guard(1000, compacted));
    }

    /** G1：SDK 的占位串摘要（失败时照常提交的那种），必须拒绝——这是守卫存在的核心意义。 */
    @Test
    void rejectsSdkPlaceholderSummary() {
        assertEquals("placeholder_summary",
                middleware.guard(1000, List.of(summary("(Summary unavailable)"))));
        assertEquals("placeholder_summary",
                middleware.guard(1000, List.of(summary("(Summarization failed: timeout)"))));
    }

    /** G2：压缩后没有实质收缩（token 仍接近原文），必须拒绝。 */
    @Test
    void rejectsWhenNoShrink() {
        // 原文 100 token，minShrink=0.30 要求压后 <70；这里摘要+原文接近 100，拒绝。
        List<Msg> compacted = List.of(summary("一段足够长的摘要正文".repeat(30)));
        String reason = middleware.guard(100, compacted);
        assertEquals("no_shrink", reason);
    }

    /** 全部守卫通过：摘要有效且显著收缩，返回 null 表示可以提交。 */
    @Test
    void acceptsWhenSummaryValidAndShrunk() {
        // 原文很大（10000 token），摘要很短（远低于 70%），应通过。
        List<Msg> compacted = List.of(summary("用户叫张伟，偏好 MySQL 8。"));
        assertNull(middleware.guard(10000, compacted));
    }

    /** 构造一条摘要消息（name 为 SDK 约定的 __compaction_summary__）。 */
    private static Msg summary(String text) {
        return Msg.builder()
                .role(MsgRole.ASSISTANT)
                .name(ConversationCompactor.SUMMARY_MSG_NAME)
                .textContent(text)
                .build();
    }

    /** 通过反射注入私有字段，保持测试与 Spring 解耦。 */
    private void setField(String name, Object value) throws Exception {
        Field field = GuardedCompactionMiddleware.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(middleware, value);
    }
}
