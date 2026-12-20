package com.ai.agentlearning.knowledge;

import static com.ai.agentlearning.knowledge.KnowledgePolicyTest.settings;
import static org.junit.jupiter.api.Assertions.*;

import com.ai.agentlearning.token.TokenCounter;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class KnowledgeRecallTest {
    private final RuntimeContext ctx = RuntimeContext.builder().userId("u").put("turnId", "T1").build();
    private final AtomicInteger calls = new AtomicInteger();
    private final TokenCounter tokens = new TokenCounter() {
        @Override public int count(String text) { return text.length(); }
    };

    private KnowledgeRecall recall(RagSearchClient client, Map<String,Object> overrides) {
        var config = new HashMap<String,Object>();
        config.put("agent.knowledge.enabled", true);
        config.put("agent.knowledge.client-key", "test");
        config.put("agent.knowledge.client-secret", "dummy");
        config.put("agent.knowledge.url", "http://localhost/search");
        overrides.forEach((k,v) -> config.put("agent.knowledge." + k, v));
        return new KnowledgeRecall(settings(config), client, tokens, new SimpleMeterRegistry());
    }

    private KnowledgeDocument doc(String content, double score) {
        return new KnowledgeDocument("KB1", "售后规范", "C1", content, score, "售后");
    }

    private String tool(KnowledgeRecall recall, Map<String,Object> input) {
        var request = ToolCallParam.builder().runtimeContext(ctx).input(input).build();
        var response = new KnowledgeTools(recall).callAsync(request).block(Duration.ofSeconds(2));
        return ((TextBlock) response.getOutput().getFirst()).getText();
    }

    @Test void reuseIsNotAnotherRequest() {
        var trace = new com.ai.agentlearning.observability.TurnTrace(100);
        ctx.put(com.ai.agentlearning.observability.TurnTrace.Node.class,trace.root);
        var recall = recall((q,u,t)->Mono.just(List.of(doc("内部片段",0.9))),Map.of());
        recall.prepare(ctx,"保修多久？").block();
        tool(recall,Map.of("query","保修多久？"));
        var s = trace.finish("u",new com.ai.agentlearning.entity.TurnExecution("s","T1",1),"SUCCEEDED",null);
        assertEquals(2,s.count("RAG_SEARCH"));
        assertEquals(1,s.count("RAG_FILTER"));
        assertEquals(1,s.nodes().stream().filter(n->n.attributes().containsKey("reusedFrom")).count());
    }

    @Test void bothLayersShareOnlyThisTurnsResultsAndQuota() {
        var recall = recall((query, user, turn) -> {
            calls.incrementAndGet();
            return Mono.just(List.of(doc("安装后保修两年", query.contains("补查") ? 0.77 : 0.95)));
        }, Map.of("max-searches-per-turn", 2));
        var run = recall.prepare(ctx, "保修多久？").block();
        assertTrue(run.contextText().contains("安装后保修两年"));
        assertTrue(run.contextText().contains("售后规范"));
        assertTrue(tool(recall, Map.of("query", " 保修多久？ ")).contains("FOUND"));
        assertEquals(1, calls.get());
        assertTrue(tool(recall, Map.of("query", "补查安装细则")).contains("FOUND"));
        assertTrue(tool(recall, Map.of("query", "其他事项")).contains("LIMIT"));
        assertEquals(2, calls.get());
        assertEquals(run.contextText().indexOf("安装后"), run.contextText().lastIndexOf("安装后"));
        var other = RuntimeContext.builder().userId("u2").put("turnId","T2").build();
        recall.prepare(other, "保修多久？").block();
        assertEquals(3, calls.get());
    }

    @Test void concurrentRequestsShareOneInFlightSearch() {
        var recall = recall((query, user, turn) -> Mono.defer(() -> {
            calls.incrementAndGet();
            return Mono.delay(Duration.ofMillis(25)).thenReturn(List.of(doc("可办理", 1)));
        }), Map.of());
        recall.prepare(ctx, "查询我的订单").block();
        assertEquals(0, calls.get());
        var results = Mono.zip(recall.search(ctx, "如何办理"), recall.search(ctx, "如何办理")).block();
        assertEquals(KnowledgeResult.FOUND, results.getT1());
        assertEquals(KnowledgeResult.FOUND, results.getT2());
        assertEquals(1, calls.get());
    }

    @Test void skipInvalidArgumentsAndDisabledLayersPreventNetworkAccess() {
        RagSearchClient client = (q, u, t) -> { calls.incrementAndGet(); return Mono.just(List.of()); };
        var recall = recall(client, Map.of());
        recall.prepare(ctx, "您好").block();
        assertTrue(tool(recall, Map.of("query","收费")).contains("SKIP"));
        recall.prepare(ctx, "查我的订单").block();
        assertTrue(tool(recall, Map.of("query","收费","userId","other")).contains("INVALID"));
        assertTrue(tool(recall, Map.of("query"," ")).contains("INVALID"));
        assertTrue(tool(recall, Map.of("query","x".repeat(1000))).contains("INVALID"));
        var off = recall(client, Map.of("policy.enabled",false, "tool.enabled",false));
        off.prepare(ctx, "平台如何收费").block();
        assertTrue(tool(off, Map.of("query","收费")).contains("SKIP"));
        assertEquals(0, calls.get());
    }

    @Test void dropMalformedAndOversizeDocumentsWithoutLosingShortEvidence() {
        var recall = recall((q,u,t) -> Mono.just(List.of(doc("无效", Double.NaN), doc("长".repeat(500), 1),
                doc("短证据", 0.9))), Map.of("max-context-tokens",180));
        var run = recall.prepare(ctx, "保修规则").block();
        assertTrue(run.contextText().contains("短证据"));
        assertFalse(run.contextText().contains("无效"));
        assertFalse(run.contextText().contains("长长"));
        assertTrue(run.contextText().length() <= 180);
    }

    @Test void distinguishEmptyAndOfflineAndPreserveMixedTasks() {
        var empty = recall((q,u,t) -> Mono.just(List.of()), Map.of());
        var run = empty.prepare(ctx, "保修多久？").block();
        assertEquals(KnowledgeResult.EMPTY, run.prefetch());
        assertTrue(run.shouldFallback());
        var offline = recall((q,u,t) -> Mono.error(new RuntimeException("private")), Map.of());
        var mixed = offline.prepare(ctx, "订单A100还能退款吗？").block();
        assertEquals(KnowledgeResult.UNAVAILABLE, mixed.prefetch());
        assertFalse(mixed.shouldFallback());
        assertTrue(mixed.contextText().contains("UNAVAILABLE"));
        assertFalse(mixed.contextText().contains("private"));
        assertFalse(empty.prepare(ctx, "帮我写篇文章").block().shouldFallback());
    }

    @Test void timeoutProducesOnlyASafeStatus() {
        var recall = recall((q,u,t) -> Mono.never(), Map.of("timeout","1s"));
        StepVerifier.withVirtualTime(() -> recall.prepare(ctx, "怎么申请售后？"))
                .thenAwait(Duration.ofSeconds(2))
                .expectNextMatches(run -> run.shouldFallback() && run.prefetch() == KnowledgeResult.TIMEOUT)
                .verifyComplete();
    }

    @Test void trimBothQueriesAndKeepBusinessIdsOutOfRetrieval() {
        var sent = new ArrayList<String>();
        var recall = recall((q,u,t) -> {
            sent.add(q);
            return Mono.just(List.of());
        }, Map.of());
        recall.prepare(ctx,"订单 ORD-202611-0014 的退款条件").block();
        tool(recall, Map.of("query", "工单 TKT-20261110-0001   的处理时限"));
        assertEquals(List.of("订单 的退款条件","工单 的处理时限"), sent);
    }
}
