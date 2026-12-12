package com.ai.agentlearning.token;

import com.ai.agentlearning.config.TokenBudgetProperties;
import com.ai.agentlearning.exception.TokenBudgetExceededException;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import jakarta.annotation.Resource;
import java.util.function.Function;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/**
 * 输入 token 预算的调用前准入中间件，是短期记忆防线的最后一道闸。
 *
 * <p><b>为什么挂在 onReasoning</b>：这是 AgentScope 唯一在调用模型<b>之前</b>、且已经把
 * system prompt、会话历史、本轮问题和工具定义全部组装好（即 {@link ReasoningInput}）的拦截点。
 * 只有在这里计数，口径才与模型实际收到的输入一致；应用层的 {@code compactHistory} 只能
 * 控制历史那一段，覆盖不到 system / 本轮问题 / 工具定义。
 *
 * <p><b>fail-closed</b>：超过 {@code maxInputTokens} 时直接返回错误流，<b>不调用 {@code next}</b>，
 * 因此不会把超限输入发给模型。这与"让模型侧报 context-length 错误"有本质区别——后者已经
 * 产生了费用且失败不可控，前者在源头拦住。
 *
 * <p><b>多实例一致性</b>：计数是纯本地计算，同一份编码 + 同一份输入在任意 Pod 得到相同结果，
 * 无需共享状态或分布式锁。配置由启动期注入，不随请求变化。
 *
 * <p>关闭预算（{@code enabled=false}）时完全透传，便于灰度对照与故障排查。
 */
@Component
public class TokenBudgetMiddleware implements MiddlewareBase {

    /** token 计量器（tiktoken 精确计数）。 */
    @Resource
    private TokenCounter tokenCounter;

    /** 预算配置（上限、开关）。 */
    @Resource
    private TokenBudgetProperties properties;

    /**
     * 在模型推理前对完整输入做 token 准入；超限则 fail-closed 返回错误流。
     *
     * <p>计数范围 = {@code ReasoningInput.messages()}（system + 历史 + 本轮问题）
     * + {@code tools()}（当前工程为空）。输出预留不在这里扣：输出上限由
     * {@code maxCompletionTokens} 独立控制，输入上限按"输入侧"口径核算即可，
     * 两者在配置时应由 {@code maxInputTokens} 一并留出余量。
     *
     * @param agent   AgentScope Agent 实例，本中间件不修改它
     * @param context 本轮运行时上下文（含 userId/sessionId），本中间件不消费
     * @param input   已组装好的完整推理输入
     * @param next    调用链上的下一个处理器；仅在未超限时调用
     * @return 未超限为 {@code next} 的结果流；超限为携带 {@link TokenBudgetExceededException} 的错误流
     */
    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext context, ReasoningInput input,
            Function<ReasoningInput, Flux<AgentEvent>> next) {
        if (!properties.enabled()) {
            return next.apply(input);
        }
        int total = tokenCounter.countMessages(input.messages()) + tokenCounter.countTools(input.tools());
        if (total > properties.maxInputTokens()) {
            // 返回错误流而不是抛同步异常：Reactive 链里同步抛可能被包装成 onErrorDropped，
            // Flux.error 能保证错误沿流传播到 ConversationServiceImpl 的 onErrorResume。
            return Flux.error(new TokenBudgetExceededException(total, properties.maxInputTokens()));
        }
        return next.apply(input);
    }
}
