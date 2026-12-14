package com.ai.agentlearning.exception;

/**
 * 输入 token 超出预算时抛出，表示本轮在调用模型前被 fail-closed 拒绝。
 *
 * <p>由 {@code InputTokenBudgetMiddleware} 在 {@code onReasoning} 中沿 Reactor 流发出。
 * 这是主动保护而非系统故障：会话历史加本轮问题已经超过模型可安全承载的输入上限，
 * 继续调用只会得到模型侧的 context-length 错误或被静默截断。因此明确拒绝，
 * 并告诉调用方是「输入太长」而非「服务不可用」。
 *
 * <p>异常里带实际值与上限，便于日志诊断，也便于前端据此引导用户精简提问或开新会话。
 */
public class InputTokenBudgetExceededException extends RuntimeException {

    /** 本轮组装后的实际输入 token 数。 */
    private final int actual;

    /** 配置允许的输入 token 上限。 */
    private final int limit;

    /**
     * 构造超限异常。
     *
     * @param actual 本轮组装后的实际输入 token 数
     * @param limit  配置允许的输入 token 上限
     */
    public InputTokenBudgetExceededException(int actual, int limit) {
        super("输入内容过长：约 " + actual + " token，超过上限 " + limit + "，请精简提问或开启新会话");
        this.actual = actual;
        this.limit = limit;
    }

    /**
     * @return 实际输入 token 数
     */
    public int getActual() {
        return actual;
    }

    /**
     * @return 允许的输入 token 上限
     */
    public int getLimit() {
        return limit;
    }
}
