package com.ai.agentlearning.agent.sub;

import com.ai.agentlearning.agent.orchestration.AgentTraceMiddleware;
import com.ai.agentlearning.token.TokenBudgetMiddleware;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import org.springframework.stereotype.Component;

/**
 * 子 Agent 的装配入口。订单与工单共享客户端和中间件，但每次委派都构建新的 ReActAgent。
 * 子任务不设置 stateStore，结束即丢弃推理上下文，不能把两次调用的身份、历史或工具相互串用。
 * 工具由委派方按本次任务绑定，子 Agent 看不见主 Agent 的 memory_save 和其他领域入口。
 */
@Component
public record DomainAgentFactory(OpenAIChatModel model, TokenBudgetMiddleware tokens, AgentTraceMiddleware trace) {
    public ReActAgent create(Domain domain, Toolkit tools) {
        return ReActAgent.builder()
                .name(domain.name())
                .sysPrompt(domain.prompt())
                .model(model)
                .toolkit(tools)
                .middleware(tokens)
                .middleware(trace)
                .maxIters(3)
                .build();
    }
}
