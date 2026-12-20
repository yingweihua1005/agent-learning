package com.ai.agentlearning.knowledge;

import com.ai.agentlearning.observability.TurnTrace;
import com.ai.agentlearning.config.KnowledgeProperties;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** knowledge-base-service 的 GET /api/v1/knowledge/search。租户和文档访问范围由服务端鉴权决定。 */
@Slf4j
@Component
public final class HttpRagSearchClient implements RagSearchClient, AutoCloseable {
    private static final int MAX_BYTES = 1024 * 1024;
    private final KnowledgeProperties settings;
    private final ObjectMapper json;
    private final HttpClient http;

    public HttpRagSearchClient(KnowledgeProperties settings, ObjectMapper json) {
        this.settings = settings;
        this.json = json;
        this.http = HttpClient.newBuilder().connectTimeout(settings.timeout()).build();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Response(Integer code, Data data) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Data(Boolean answerable, String decision, List<KnowledgeDocument> hits, Trace trace) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Trace(int bm25Hits, int knnHits, int rerankKept, boolean cacheHit) {}

    private URI searchUri(String query) {
        var uri = UriComponentsBuilder.fromUri(settings.url())
                .queryParam("q", "{query}").queryParam("topK", settings.topK())
                .queryParam("hybrid", settings.hybrid()).queryParam("rerankTopK", settings.rerankTopK())
                .queryParam("candidates", settings.candidates()).queryParam("rerankerEnabled", settings.rerankerEnabled())
                .queryParam("minScore", settings.minScore()).queryParam("relativeScoreRatio", settings.relativeScoreRatio())
                .queryParam("coarseMinScore", settings.coarseMinScore());
        if (!settings.knowledgeBase().isBlank()) uri.queryParam("kb", "{kb}");
        // 作为变量进行一次严格编码，避免中文二次转义和 +、& 等改变查询语义。
        return uri.encode().buildAndExpand(Map.of("query", query, "kb", settings.knowledgeBase())).toUri();
    }

    @Override public Mono<List<KnowledgeDocument>> search(String query, String userId, String turnId) {
        return Mono.deferContextual(ctx -> {
            var node = TurnTrace.from(ctx).child("RAG_HTTP","调用知识平台")
                    .attr("topK",settings.topK()).attr("hybrid",settings.hybrid()).attr("rerank",settings.rerankerEnabled());
            return Mono.fromCallable(() -> searchBlocking(query,turnId,node)).doOnError(node::error)
                    .doOnNext(result -> node.end("SUCCESS")).doFinally(node::terminal);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private List<KnowledgeDocument> searchBlocking(String query,String turnId,TurnTrace.Node node) throws Exception {
            var request = HttpRequest.newBuilder(searchUri(query)).timeout(settings.timeout())
                    .header("Accept", "application/json")
                    .header("X-Client-Key", settings.clientKey())
                    .header("X-Client-Secret", settings.clientSecret())
                    .header("X-Tenant-Id", settings.tenantId())
                    .header("X-Trace-Id", turnId)
                    .GET().build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            node.attr("httpStatus",response.statusCode());
            try (var stream = response.body()) {
                if (response.statusCode() / 100 != 2) throw new IllegalStateException("知识服务 HTTP " + response.statusCode());
                byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) throw new IllegalStateException("知识检索响应过长");
                return acceptedHits(json.readValue(bytes, Response.class), turnId, node);
            }
    }

    private List<KnowledgeDocument> acceptedHits(Response response, String turnId, TurnTrace.Node node) {
        if (response == null || !Integer.valueOf(0).equals(response.code()) || response.data() == null) {
            throw new IllegalStateException("知识平台返回业务错误");
        }
        Data data = response.data();
        if (data.answerable() == null || data.decision() == null || data.hits() == null) {
            throw new IllegalStateException("知识平台响应缺少检索字段");
        }
        // 平台可能有候选命中但明确要求转人工。拒答时不将候选片段交给主模型。
        boolean accepted = data.answerable() && "ANSWER_FROM_EVIDENCE".equals(data.decision());
        node.attr("answerable",data.answerable()).attr("decision",data.decision())
                .attr("returned",data.hits().size()).attr("accepted",accepted ? data.hits().size() : 0);
        var trace = data.trace();
        if (trace != null) {
            node.attr("bm25Hits",trace.bm25Hits()).attr("knnHits",trace.knnHits())
                    .attr("rerankKept",trace.rerankKept()).attr("cacheHit",trace.cacheHit());
        }
        log.info("知识检索 turnId={} accepted={} hits={} trace={}", turnId, accepted, data.hits().size(), data.trace());
        return accepted ? data.hits() : List.of();
    }

    @Override public void close() { http.shutdownNow(); }
}
