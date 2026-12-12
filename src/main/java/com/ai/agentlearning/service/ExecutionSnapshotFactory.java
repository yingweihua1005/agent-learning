package com.ai.agentlearning.service;

import com.ai.agentlearning.config.AgentProperties;
import com.ai.agentlearning.config.ConcurrencyProperties;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 只记录生效的非敏感参数，禁止序列化整个模型配置。 */
@Component
public record ExecutionSnapshotFactory(AgentProperties model, ConcurrencyProperties concurrency) {
    public record Snapshot(String modelName, String config) {}

    public Snapshot snapshot() {
        return new Snapshot(model.model(), RequestFingerprint.json(Map.of(
                "schemaVersion", 1, "stream", true,
                "maxCompletionTokens", model.maxCompletionTokens(),
                "generationTimeoutMillis", concurrency.generationTimeout().toMillis())));
    }
}
