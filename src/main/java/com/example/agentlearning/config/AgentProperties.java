package com.example.agentlearning.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("agent.model")
public record AgentProperties(
        String apiKey,
        String baseUrl,
        String model,
        int maxCompletionTokens) {
}
