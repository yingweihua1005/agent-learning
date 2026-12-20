package com.ai.agentlearning.observability;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("agent.diagnostics")
public record DiagnosticSettings(boolean enabled, boolean allowSharedUser,
                                 @DefaultValue("300") int maxNodes, @DefaultValue("14") int retentionDays) {
    public boolean allows(String subject) {
        return enabled && subject != null && (subject.startsWith("ltm-") ||
                (allowSharedUser && subject.equals("agent-learning-user")));
    }

    public TurnTrace start(String subject) {
        return allows(subject) ? new TurnTrace(Math.clamp(maxNodes, 10, 500)) : null;
    }
}
