package com.ai.agentlearning.token;

import com.ai.agentlearning.config.TokenBudgetProperties;
import com.ai.agentlearning.exception.TokenBudgetExceededException;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/**
 * 在实际模型输入上分配历史预算，核心原则是<b>本轮提问优先、历史可让位</b>。
 *
 * <p>挂在 AgentScope 的 {@code onReasoning}：这是唯一在调用模型前、且 system prompt、
 * 会话历史、本轮问题、工具定义都已组装好的拦截点。中间件在这里做两件事：
 * <ol>
 *   <li>对纯文本问答结构，按 token 预算从旧到新裁剪历史，把有限预算留给本轮提问与滚动摘要；</li>
 *   <li>裁剪后仍用同一把尺子做准入计数，超限时 fail-closed 拒绝，绝不把超限输入发给模型。</li>
 * </ol>
 *
 * <p>裁剪只替换本次传给模型的 {@link ReasoningInput}，<b>不写回 AgentState</b>：
 * 短期状态仍保留完整原文，下一轮可重新裁剪，避免把裁剪结果固化进 Redis 引发一致性问题。
 *
 * <p>滚动摘要正文从 {@link RuntimeContext} 的 {@link #CONVERSATION_SUMMARY} 读取，
 * 作为一条 ASSISTANT 消息插在 system 之后、原文之前，让模型在被裁剪的历史之外仍能理解早期背景。
 */
@Component
public class TokenBudgetMiddleware implements MiddlewareBase {

    /** RuntimeContext 中承载本轮滚动摘要正文的键，由 ConversationServiceImpl 写入。 */
    public static final String CONVERSATION_SUMMARY = "agent-learning.conversation-summary";

    /** token 计量器，裁剪与准入共用同一计数口径。 */
    @Resource
    private TokenCounter tokenCounter;

    /** 预算配置（开关、整包上限、历史上限）。 */
    @Resource
    private TokenBudgetProperties properties;

    /** 指标注册表：准入的放行/裁剪/拒绝三种结果都要可观测，避免线上只靠翻日志。 */
    @Resource
    private MeterRegistry meterRegistry;

    /** 放行计数（未发生裁剪）。 */
    private Counter passedCounter;
    /** 裁剪后放行计数（历史让位生效）。 */
    private Counter trimmedCounter;
    /** 拒绝计数（本轮提问自身超限）。 */
    private Counter rejectedCounter;

    /**
     * 依赖注入完成后注册准入结果的三个 Counter。
     *
     * <p>放在 {@code @PostConstruct} 而非字段初始化处：注册依赖注入的 meterRegistry，
     * 字段注入先于本方法完成，此处可安全使用。同一指标名配 result 标签便于一次拉全。
     */
    @PostConstruct
    public void init() {
        // 三种结果用同一指标名 + result 标签，监控侧一次即可拉到全部分布。
        this.passedCounter = Counter.builder("agent.token.admission")
                .tag("result", "passed").register(meterRegistry);
        this.trimmedCounter = Counter.builder("agent.token.admission")
                .tag("result", "history_trimmed").register(meterRegistry);
        this.rejectedCounter = Counter.builder("agent.token.admission")
                .tag("result", "rejected").register(meterRegistry);
    }

    /**
     * 在模型推理前裁历史、做准入：先保证本轮提问放得下，放不下才 fail-closed 拒绝。
     *
     * <p>流程：识别 system 前缀与末尾提问 → 若是本工程的纯文本问答结构则裁历史（含注入摘要）
     * → 对裁剪后的整包计数 → 超限则错误流、否则透传。非纯文本结构（含工具消息等）不裁剪，
     * 只做准入计数，避免误伤本工程之外的消息结构。
     *
     * @param agent   AgentScope Agent 实例，本中间件不修改
     * @param context 运行时上下文，从中读取本轮滚动摘要正文
     * @param input   已组装好的完整推理输入
     * @param next    调用链下一个处理器；仅在准入通过时调用
     * @return 准入通过为 next 结果流；超限为携带 TokenBudgetExceededException 的错误流
     */
    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext context, ReasoningInput input,
            Function<ReasoningInput, Flux<AgentEvent>> next) {
        // 摘要注入不受预算开关影响：开关关闭时仍要把滚动摘要送给模型，只是不裁剪、不准入。
        String summary = context == null ? null : context.get(CONVERSATION_SUMMARY);
        List<Msg> messages = input.messages();
        int historyStart = systemPrefixSize(messages);
        int questionIndex = messages.size() - 1;
        // 只有严格 USER/ASSISTANT 交替的纯文本问答才安全裁剪，其他结构原样送准入。
        if (isPlainConversation(messages, historyStart, questionIndex)) {
            messages = fitHistory(messages, historyStart, questionIndex, input, summary);
        }
        boolean trimmed = messages != input.messages();

        // 开关关闭时跳过 token 准入（灰度对照口径），但仍放行并计一次放行。
        if (!properties.enabled()) {
            passedCounter.increment();
            return trimmed ? next.apply(new ReasoningInput(messages, input.tools(), input.options()))
                    : next.apply(input);
        }

        // 准入与裁剪共用 tokenCounter，确保口径一致；超限即 fail-closed，不调用 next。
        int total = tokenCounter.countMessages(messages) + tokenCounter.countTools(input.tools());
        if (total > properties.maxInputTokens()) {
            // 能走到这里说明历史已裁到最少、仍超限，根因是本轮提问自身过长。
            rejectedCounter.increment();
            return Flux.error(new TokenBudgetExceededException(total, properties.maxInputTokens()));
        }
        // 裁剪是否实际发生决定计 trimmed 还是 passed，二者互斥。
        if (trimmed) {
            trimmedCounter.increment();
            return next.apply(new ReasoningInput(messages, input.tools(), input.options()));
        }
        passedCounter.increment();
        return next.apply(input);
    }

    /**
     * 数出开头连续 SYSTEM 消息的数量，作为历史区间起点。
     *
     * @param messages 完整消息列表
     * @return system 前缀长度（没有则为 0）
     */
    private int systemPrefixSize(List<Msg> messages) {
        int index = 0;
        while (index < messages.size() && messages.get(index).getRole() == MsgRole.SYSTEM) {
            index++;
        }
        return index;
    }

    /**
     * 判断是否为可安全裁剪的纯文本问答结构：system 前缀之后严格 USER/ASSISTANT 交替，
     * 且最后一条是 USER（本轮提问）。
     *
     * <p>工具消息、多模态内容等结构不在本工程的裁剪能力内，原样送准入即可，
     * 避免按问答轮假设去裁导致上下文畸变。
     *
     * @param messages      完整消息列表
     * @param start         历史区间起点（system 前缀长度）
     * @param questionIndex 末尾提问下标
     * @return 是否可安全按问答轮裁剪
     */
    private boolean isPlainConversation(List<Msg> messages, int start, int questionIndex) {
        if (questionIndex < start || (questionIndex - start) % 2 != 0
                || messages.get(questionIndex).getRole() != MsgRole.USER) {
            return false;
        }
        for (int index = start; index < questionIndex; index += 2) {
            if (messages.get(index).getRole() != MsgRole.USER
                    || messages.get(index + 1).getRole() != MsgRole.ASSISTANT) {
                return false;
            }
        }
        return true;
    }

    /**
     * 按 token 预算裁剪历史：固定保留 system 与本轮提问，从最新历史往前逐轮装入。
     *
     * <p>预算 = min(历史上限, 整包上限 − system/提问 − 工具)，确保裁完后整包落在准入线内。
     * 滚动摘要优先占位（放不下则丢弃摘要，保原文优先）；随后从最新一轮往前累加，
     * 直到下一轮放不下为止，越旧的历史越先被裁掉——这正是"提问优先、历史让位"。
     *
     * <p>若摘要为空且一轮都没裁掉，返回原列表（无裁剪发生），由调用方复用原 input。
     * 本方法只产出本次推理用的列表，不改 AgentState（见类注释）。
     *
     * @param messages      完整消息列表
     * @param historyStart  历史区间起点
     * @param questionIndex 末尾提问下标
     * @param input         原始推理输入，用于取工具定义计数
     * @param summaryText   本轮滚动摘要正文，可能为空
     * @return 裁剪后的消息列表（可能就是原列表）
     */
    private List<Msg> fitHistory(List<Msg> messages, int historyStart, int questionIndex,
            ReasoningInput input, String summaryText) {
        Msg summary = summaryText == null || summaryText.isBlank() ? null
                : Msg.builder().role(MsgRole.ASSISTANT)
                        .textContent("较早对话的摘要，仅用于理解历史背景：\n" + summaryText).build();
        List<Msg> system = messages.subList(0, historyStart);
        Msg question = messages.get(questionIndex);
        int keepFrom = historyStart;
        if (properties.enabled()) {
            List<Msg> required = new ArrayList<>(system);
            required.add(question);
            int remaining = Math.min(properties.maxHistoryTokens(), properties.maxInputTokens()
                    - tokenCounter.countMessages(required) - tokenCounter.countTools(input.tools()));
            if (summary != null) {
                int summaryTokens = tokenCounter.countMessages(List.of(summary));
                if (summaryTokens <= remaining) {
                    remaining -= summaryTokens;
                } else {
                    summary = null;
                }
            }
            keepFrom = questionIndex;
            while (keepFrom > historyStart) {
                int turnTokens = tokenCounter.countMessages(messages.subList(keepFrom - 2, keepFrom));
                if (turnTokens > remaining) {
                    break;
                }
                remaining -= turnTokens;
                keepFrom -= 2;
            }
        }
        if (summary == null && keepFrom == historyStart) {
            return messages;
        }
        List<Msg> prepared = new ArrayList<>(system);
        if (summary != null) {
            prepared.add(summary);
        }
        prepared.addAll(messages.subList(keepFrom, messages.size()));
        return prepared;
    }
}
