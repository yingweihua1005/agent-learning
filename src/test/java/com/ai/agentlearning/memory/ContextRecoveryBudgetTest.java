package com.ai.agentlearning.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 冷恢复 token 预算裁剪的单元测试：验证「从最新轮往旧累加、超预算整轮丢弃、问答对不拆开」。
 */
class ContextRecoveryBudgetTest {

    /** 被测中间件；裁剪逻辑是纯计算，不依赖 Spring 容器。 */
    private ContextRecoveryMiddleware middleware;
    /** 私有裁剪方法，用反射取出来直接验证边界行为。 */
    private Method applyTokenBudget;

    /**
     * 每个用例前构造中间件并取出私有方法。
     *
     * @throws Exception 反射取方法失败
     */
    @BeforeEach
    void setUp() throws Exception {
        middleware = new ContextRecoveryMiddleware();
        applyTokenBudget = ContextRecoveryMiddleware.class.getDeclaredMethod(
                "applyTokenBudget", List.class, int.class);
        applyTokenBudget.setAccessible(true);
    }

    /** 预算充足：所有轮次都保留，时间正序。 */
    @Test
    void keepsAllWhenBudgetSufficient() throws Exception {
        List<List<Msg>> turns = List.of(turn("q1", "a1"), turn("q2", "a2"), turn("q3", "a3"));
        List<?> result = invoke(turns, 100000);
        assertEquals(6, result.size());
    }

    /** 预算只够最新一轮：更旧的整轮丢弃，保留的是最新轮的问答对（不是半对）。 */
    @Test
    void dropsOldTurnsKeepingNewestPair() throws Exception {
        List<List<Msg>> turns = List.of(
                turn("很长的旧问题".repeat(200), "很长的旧回答".repeat(200)),
                turn("新问题", "新回答"));
        // 预算给一个只够装下最新一轮、装不下旧轮的值。
        List<?> result = invoke(turns, 200);
        assertEquals(2, result.size(), "只保留最新一轮的一问一答");
    }

    /** 连最新一轮都超预算：完全不注入，宁可无历史也不撑爆窗口。 */
    @Test
    void injectsNothingWhenNewestTurnExceedsBudget() throws Exception {
        List<List<Msg>> turns = List.of(turn("超长问题".repeat(500), "超长回答".repeat(500)));
        List<?> result = invoke(turns, 1);
        assertTrue(result.isEmpty());
    }

    /** 预算 <=0 视为不限制：全量保留（调试用）。 */
    @Test
    void unlimitedWhenBudgetNonPositive() throws Exception {
        List<List<Msg>> turns = List.of(turn("q1", "a1"), turn("q2", "a2"));
        assertEquals(4, invoke(turns, 0).size());
    }

    /**
     * 构造一轮的 USER/ASSISTANT 消息对。
     *
     * @param question 用户提问
     * @param answer   模型回答
     * @return 该轮的消息对
     */
    private static List<Msg> turn(String question, String answer) {
        return List.of(
                Msg.builder().role(MsgRole.USER).textContent(question).build(),
                Msg.builder().role(MsgRole.ASSISTANT).textContent(answer).build());
    }

    /**
     * 反射调用私有裁剪方法。
     *
     * @param turns  按轮分组的历史
     * @param budget token 预算
     * @return 裁剪后的扁平消息列表
     * @throws Exception 反射调用失败
     */
    @SuppressWarnings("unchecked")
    private List<?> invoke(List<List<Msg>> turns, int budget) throws Exception {
        return (List<?>) applyTokenBudget.invoke(middleware, turns, budget);
    }
}
