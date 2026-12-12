package com.ai.agentlearning.exception;

/**
 * 输入 token 超出预算时抛出，表示本轮在调用模型前被 fail-closed 拒绝。
 *
 * <p>这是主动保护而非系统故障：会话历史加本轮问题已经超过模型可安全承载的输入上限，
 * 继续调用只会得到模型侧的 context-length 错误或被静默截断。因此明确拒绝，
 * 并告诉调用方是"输入太长"而非"服务不可用"，客户端可以据此引导用户开新会话或精简提问。
 *
 * <p>异常里带实际值与上限，便于日志诊断和 API 返回可操作的提示。
 */
public class TokenBudgetExceededException extends RuntimeException {

    /** 本轮组装后的实际输入 token 数。 */
    private final int actualTokens;

    /** 配置允许的输入 token 上限。 */
    private final int limitTokens;

    /**
     * 构造超限异常。
     *
     * <p>文案明确区分于"历史挤占"：能走到准入拒绝，说明历史已被裁到只剩系统提示与本轮提问
     * 仍超限，因此根因是<b>本轮提问本身过长</b>，不是历史太多。调用方据此引导用户精简提问，
     * 而不是反复重试或清空会话。
     *
     * @param actualTokens 实际输入 token 数
     * @param limitTokens  允许的上限
     */
    public TokenBudgetExceededException(int actualTokens, int limitTokens) {
        super("本轮提问过长：约 " + actualTokens + " token，超过上限 " + limitTokens
                + "（历史已裁到最少），请精简本轮提问后重试");
        this.actualTokens = actualTokens;
        this.limitTokens = limitTokens;
    }

    /** @return 实际输入 token 数 */
    public int actualTokens() {
        return actualTokens;
    }

    /** @return 允许的输入 token 上限 */
    public int limitTokens() {
        return limitTokens;
    }
}
