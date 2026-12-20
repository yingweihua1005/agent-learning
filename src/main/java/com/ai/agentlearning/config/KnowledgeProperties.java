package com.ai.agentlearning.config;

import com.ai.agentlearning.knowledge.KnowledgeMode;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** HTTP 知识服务的连接信息、两层开关和每轮共享的检索上限。 */
@ConfigurationProperties("agent.knowledge")
public record KnowledgeProperties(
        boolean enabled, URI url, @DefaultValue("") String clientKey, @DefaultValue("") String clientSecret,
        @DefaultValue("vendor-a") String tenantId, @DefaultValue("") String knowledgeBase,
        @DefaultValue("3") int topK, @DefaultValue("10") int candidates, @DefaultValue("true") boolean hybrid,
        @DefaultValue("true") boolean rerankerEnabled, @DefaultValue("0") int rerankTopK,
        @DefaultValue("0.08") double minScore, @DefaultValue("3.0") double coarseMinScore,
        @DefaultValue("0") double relativeScoreRatio,
        @DefaultValue("3") int maxSearchesPerTurn, @DefaultValue("2000") int maxContextTokens,
        @DefaultValue("8s") Duration timeout, @DefaultValue Policy policy, @DefaultValue Tool tool) {

    public record Policy(@DefaultValue("true") boolean enabled,
                         @DefaultValue("REQUIRED") KnowledgeMode defaultMode, List<String> requiredTerms) {
        public Policy {
            requiredTerms = requiredTerms == null ? List.of() : requiredTerms.stream()
                    .map(String::strip).filter(term -> !term.isEmpty()).distinct().toList();
        }
    }
    public record Tool(@DefaultValue("true") boolean enabled) {}

    public KnowledgeProperties {
        if (enabled && (url == null || url.getHost() == null || url.getUserInfo() != null || url.getFragment() != null
                || !("https".equalsIgnoreCase(url.getScheme()) || "http".equalsIgnoreCase(url.getScheme()))
                || url.getQuery() != null || clientKey.isBlank() || clientSecret.isBlank() || tenantId.isBlank())) {
            throw new IllegalArgumentException("启用知识检索需要服务地址、客户标识、服务密钥和租户");
        }
        if (rerankTopK == 0) rerankTopK = topK;
        if (topK < 1 || topK > 50 || maxSearchesPerTurn < 1 || maxContextTokens < 1
                || rerankTopK < topK || rerankTopK > 100 || candidates < rerankTopK || candidates > 100
                || !Double.isFinite(minScore) || minScore < 0 || minScore > 1
                || !Double.isFinite(relativeScoreRatio) || relativeScoreRatio < 0 || relativeScoreRatio > 1
                || !Double.isFinite(coarseMinScore) || coarseMinScore < 0 || timeout.toMillis() < 1) {
            throw new IllegalArgumentException("知识检索的数量、分数、预算或超时配置无效");
        }
    }

    @Override public String toString() { return "KnowledgeProperties[enabled=" + enabled + "]"; }
}
