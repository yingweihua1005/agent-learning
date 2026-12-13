package com.example.agentlearning.memory;

/**
 * 输入 token 超预算异常：由 {@link InputTokenBudgetMiddleware} 在 fail-closed 时沿 Reactor 流发出。
 */
public class InputTokenBudgetExceededException extends RuntimeException {

    /** 实际输入 token 数。 */
    private final int actual;
    /** 配置的上限。 */
    private final int limit;

    public InputTokenBudgetExceededException(int actual, int limit) {
        super("输入 token 超预算：" + actual + " > " + limit);
        this.actual = actual;
        this.limit = limit;
    }

    public int getActual() {
        return actual;
    }

    public int getLimit() {
        return limit;
    }
}
