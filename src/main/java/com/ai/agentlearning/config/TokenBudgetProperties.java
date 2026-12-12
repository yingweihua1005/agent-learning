package com.ai.agentlearning.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 短期记忆的输入 token 预算配置。
 *
 * <p>这套预算控制的是「调用模型前，整包输入的 token 总量」，而不是单条用户提问的长度。
 * 整包输入包括 system prompt、会话历史、本轮用户问题和工具定义（见 AgentRuntime 的装配）。
 * 它由两道机制共同落实：
 * <ol>
 *   <li><b>主动裁剪</b>：每轮成功后把 Redis 中的会话历史压到 {@code maxHistoryTokens} 以内，
 *       让正常路径上历史的体积可控；</li>
 *   <li><b>调用前准入</b>：{@code onReasoning} 中间件对框架组装后的完整输入计数，
 *       超过 {@code maxInputTokens} 时 fail-closed 拒绝调用，避免带着超限输入发给模型。</li>
 * </ol>
 *
 * <p>{@code maxHistoryTokens} 必须小于 {@code maxInputTokens}：前者给历史留的体积，
 * 后者是整个输入的硬上限，两者之间要留出 system prompt、工具定义、本轮问题和输出预留的空间。
 * 启动时校验这个不等式，避免配出「裁剪永远追不上准入」的无效配置。
 *
 * @param enabled          是否启用 token 预算；关闭后计数与准入均不生效，便于对照实验
 * @param maxInputTokens   整包输入的 token 硬上限，超过则拒绝本轮模型调用
 * @param maxHistoryTokens 裁剪后会话历史允许占用的 token 上限，必须小于 maxInputTokens
 * @param encoding         tiktoken 编码名（如 cl100k_base / o200k_base）；须与所用模型匹配
 */
@ConfigurationProperties("agent.token-budget")
public record TokenBudgetProperties(
        boolean enabled,
        int maxInputTokens,
        int maxHistoryTokens,
        String encoding) {

    /** 启动时校验预算参数，避免无效配置导致准入失效或裁剪永远追不上上限。 */
    public TokenBudgetProperties {
        if (maxInputTokens <= 0) {
            throw new IllegalArgumentException("agent.token-budget.max-input-tokens must be positive");
        }
        if (maxHistoryTokens <= 0) {
            throw new IllegalArgumentException("agent.token-budget.max-history-tokens must be positive");
        }
        if (maxHistoryTokens >= maxInputTokens) {
            // 历史预算不小于整包上限时，裁剪完历史仍可能立刻触发准入拒绝，预算失去意义。
            throw new IllegalArgumentException(
                    "agent.token-budget.max-history-tokens must be less than max-input-tokens");
        }
        if (encoding == null || encoding.isBlank()) {
            throw new IllegalArgumentException("agent.token-budget.encoding must be configured");
        }
    }
}
