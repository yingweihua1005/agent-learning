package com.ai.agentlearning.knowledge;

import com.ai.agentlearning.observability.TurnTrace;
import com.ai.agentlearning.config.KnowledgeProperties;
import com.ai.agentlearning.token.TokenCounter;
import io.agentscope.core.agent.RuntimeContext;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

@Component
@RequiredArgsConstructor
public final class KnowledgeRecall {
    // 知识检索无需个人业务编号。只处理检索副本，主会话保留原问题以供委派时核验单号。
    private static final Pattern BUSINESS_ID = Pattern.compile(
            "(?i)((?:订单|工单|单号)(?:编号|号)?)[\\s：:#]*(?:[a-z][a-z_-]{0,15}\\d[a-z0-9_-]{0,63}|\\d{5,})"
            + "|(?<![a-z0-9_-])(?:ORD|TKT)[-_][a-z0-9_-]{1,80}");
    private final KnowledgeProperties settings;
    private final RagSearchClient client;
    private final TokenCounter tokens;
    private final MeterRegistry metrics;

    public Mono<KnowledgeRun> prepare(RuntimeContext context, String question) {
        var policy = settings.enabled() ? KnowledgePolicy.resolve(question, settings.policy())
                : new KnowledgePolicy(KnowledgeMode.SKIP, false,"FEATURE_DISABLED");
        TurnTrace.from(context).child("RAG_POLICY","知识检索策略").attr("mode",policy.mode())
                .attr("reason",policy.reason()).attr("policyOnly",policy.policyOnly())
                .attr("toolEnabled",settings.enabled() && settings.tool().enabled() && policy.mode()!=KnowledgeMode.SKIP)
                .end(policy.mode()==KnowledgeMode.SKIP ? "SKIPPED" : "SUCCESS");
        var run = new KnowledgeRun(policy);
        if (!settings.enabled()) return Mono.just(run);
        context.put(KnowledgeRun.class, run);
        metrics.counter("agent.knowledge.policy", "mode", policy.mode().name()).increment();
        if (policy.mode() != KnowledgeMode.REQUIRED) return Mono.just(run);
        return lookup(context, run, question, "prefetch").doOnNext(run::prefetched).thenReturn(run);
    }

    Mono<KnowledgeResult> search(RuntimeContext context, String query) {
        var run = context == null ? null : context.get(KnowledgeRun.class);
        if (!settings.enabled() || !settings.tool().enabled() || run == null || run.mode() == KnowledgeMode.SKIP) {
            return Mono.just(KnowledgeResult.SKIP);
        }
        return lookup(context, run, query, "tool");
    }

    private Mono<KnowledgeResult> lookup(RuntimeContext context, KnowledgeRun run, String query, String source) {
        String user = context.getUserId();
        String turn = context.get("turnId");
        if (user == null || user.isBlank() || turn == null || turn.isBlank()) return Mono.just(KnowledgeResult.INVALID);
        String normalized = BUSINESS_ID.matcher(query).replaceAll("$1 ").strip().replaceAll("(?U)\\s+", " ");
        if (normalized.isBlank()) return Mono.just(KnowledgeResult.INVALID);
        var node = TurnTrace.from(context).child("RAG_SEARCH", "tool".equals(source) ? "知识工具补查" : "前置知识检索")
                .attr("source",source);
        return run.once(normalized, settings.maxSearchesPerTurn(),node, () ->
                Mono.defer(() -> client.search(normalized, user, turn))
                        .contextWrite(c -> c.put(TurnTrace.Node.class,node))
                        .timeout(settings.timeout())
                        .map(rows -> run.add(rows, settings, tokens,node))
                        .defaultIfEmpty(KnowledgeResult.UNAVAILABLE)
                        .onErrorReturn(TimeoutException.class, KnowledgeResult.TIMEOUT)
                        .onErrorReturn(HttpTimeoutException.class, KnowledgeResult.TIMEOUT)
                        .onErrorReturn(KnowledgeResult.UNAVAILABLE)
                        .doOnNext(status -> metrics.counter("agent.knowledge.search", "source", source,
                                "status", status.name()).increment()))
                .doOnNext(result -> node.end(result.name())).doFinally(node::terminal);
    }
}
