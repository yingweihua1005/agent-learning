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
import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/** 在实际模型输入上分配历史预算，保留系统提示与当前提问。 */
@Component
public class TokenBudgetMiddleware implements MiddlewareBase {

    public static final String CONVERSATION_SUMMARY = "agent-learning.conversation-summary";

    @Resource
    private TokenCounter tokenCounter;

    @Resource
    private TokenBudgetProperties properties;

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext context, ReasoningInput input,
            Function<ReasoningInput, Flux<AgentEvent>> next) {
        String summary = context == null ? null : context.get(CONVERSATION_SUMMARY);
        List<Msg> messages = input.messages();
        int historyStart = systemPrefixSize(messages);
        int questionIndex = messages.size() - 1;
        if (isPlainConversation(messages, historyStart, questionIndex)) {
            messages = fitHistory(messages, historyStart, questionIndex, input, summary);
        }

        if (properties.enabled()) {
            int total = tokenCounter.countMessages(messages) + tokenCounter.countTools(input.tools());
            if (total > properties.maxInputTokens()) {
                return Flux.error(new TokenBudgetExceededException(total, properties.maxInputTokens()));
            }
        }
        ReasoningInput prepared = messages == input.messages() ? input
                : new ReasoningInput(messages, input.tools(), input.options());
        return next.apply(prepared);
    }

    private int systemPrefixSize(List<Msg> messages) {
        int index = 0;
        while (index < messages.size() && messages.get(index).getRole() == MsgRole.SYSTEM) {
            index++;
        }
        return index;
    }

    /** 只裁剪本工程的纯文本问答结构。其他结构完整送入最后的准入检查。 */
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
