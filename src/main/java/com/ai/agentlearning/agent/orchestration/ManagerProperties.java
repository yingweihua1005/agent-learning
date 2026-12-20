package com.ai.agentlearning.agent.orchestration;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 编排运行参数。工具所属的服务端由部署配置决定，模型只能选择公开的能力。 */
@ConfigurationProperties("agent.manager")
public record ManagerProperties(
        @DefaultValue("6") int maxTasks, @DefaultValue("2") int maxParallel,
        @DefaultValue("96000") int turnInputTokens, @DefaultValue("35s") Duration taskTimeout,
        String orderClient, String ticketClient, List<String> mainMcpTools) {
    public ManagerProperties {
        if (maxTasks < 1 || maxParallel < 1 || turnInputTokens < 1 || taskTimeout.toMillis() < 1) {
            throw new IllegalArgumentException("委派次数、并发数、输入预算和子任务超时必须为正数");
        }
        mainMcpTools = mainMcpTools == null ? List.of() : List.copyOf(mainMcpTools);
    }

    public AgentCallBudget newBudget() {
        return new AgentCallBudget(maxTasks, maxParallel, turnInputTokens);
    }
}
