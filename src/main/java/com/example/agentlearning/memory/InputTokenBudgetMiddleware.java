package com.example.agentlearning.memory;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.harness.agent.memory.compaction.TokenCounterUtil;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import java.util.List;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/**
 * 调用前输入 token 准入——短期记忆防线的最后一道闸（order=0）。
 *
 * <p><b>为什么挂在 onReasoning</b>：这是 SDK 唯一在调用模型之前、且已把 system、会话历史、
 * 本轮问题、工具定义全部组装好（即 {@link ReasoningInput}）的拦截点。只有在这里计数，
 * 口径才与模型实际收到的输入一致——压缩/恢复的预算只管「历史那一段」，覆盖不到 system 和工具。
 *
 * <p><b>order=0</b>：比 SDK 应急兜底 hook(1) 更内层、全链最后执行——看到的是
 * 恢复(5) → 压缩(4) 全部处理完毕后的最终输入，不会漏算任何一段。
 *
 * <p><b>fail-closed</b>：整包输入超过 maxInputTokens 时返回错误流、不调用 next，
 * 绝不把超限输入发给模型（避免产生 context-length 错误与实际费用）。未配置上限时完全透传，便于灰度。
 */
@Component
public class InputTokenBudgetMiddleware implements MiddlewareBase {

    private static final Logger LOGGER = LoggerFactory.getLogger(InputTokenBudgetMiddleware.class);

    /** 工具定义估算：每个字符按 1 token 上界计，宁可高估不低估。 */
    private static final int TOOL_CHAR_TOKEN_UPPER_BOUND = 1;

    /** 短期记忆配置：读取 maxInputTokens。 */
    @Resource
    private MemoryProperties properties;
    /** 指标注册中心。 */
    @Resource
    private MeterRegistry meterRegistry;

    /** 超限拒绝计数。 */
    private Counter rejectedCounter;

    /** 依赖注入完成后注册计数器。 */
    @jakarta.annotation.PostConstruct
    public void init() {
        this.rejectedCounter = meterRegistry.counter("agent.memory.token.input.rejected");
    }

    /** order=0：全链最内层、最后执行，看到所有处理完毕后的最终输入。 */
    @Override
    public int order() {
        return 0;
    }

    /**
     * 在模型推理前对完整输入做 token 准入；超限则 fail-closed 返回错误流。
     *
     * <p>计数 = messages（system + 历史 + 本轮，用 harness 同款 TokenCounterUtil）+ tools 定义估算。
     *
     * @return 未超限为 next 的结果流；超限为携带 InputTokenBudgetExceededException 的错误流
     */
    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext context, ReasoningInput input,
            Function<ReasoningInput, Flux<AgentEvent>> next) {
        Integer max = properties.getToken().getMaxInputTokens();
        if (max == null || max <= 0) {
            // 未配置：透传，保持灰度前行为不变。
            return next.apply(input);
        }
        int messageTokens = TokenCounterUtil.calculateToken(input.messages());
        int toolTokens = estimateToolTokens(input.tools());
        int total = messageTokens + toolTokens;
        if (total > max) {
            String sessionId = context != null ? context.getSessionId() : "default";
            rejectedCounter.increment();
            LOGGER.warn("输入 token 超预算，fail-closed 拒绝本轮模型调用：session={} actual={} "
                            + "(messages={} tools={}) limit={}",
                    sessionId, total, messageTokens, toolTokens, max);
            // Flux.error 而非同步抛：Reactive 链里同步异常可能被包装成 onErrorDropped，
            // Flux.error 保证错误沿流传播到调用方收口。
            return Flux.error(new InputTokenBudgetExceededException(total, max));
        }
        return next.apply(input);
    }

    /** 估算工具定义占用的 token（保守上界）。 */
    private int estimateToolTokens(List<ToolSchema> tools) {
        if (tools == null || tools.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (ToolSchema tool : tools) {
            int chars = 0;
            chars += nullToEmpty(tool.getName()).length();
            chars += nullToEmpty(tool.getDescription()).length();
            chars += String.valueOf(tool.getParameters()).length();
            if (tool.getOutputSchema() != null) {
                chars += String.valueOf(tool.getOutputSchema()).length();
            }
            total += chars * TOOL_CHAR_TOKEN_UPPER_BOUND;
        }
        return total;
    }

    /** null 安全转空串。 */
    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
