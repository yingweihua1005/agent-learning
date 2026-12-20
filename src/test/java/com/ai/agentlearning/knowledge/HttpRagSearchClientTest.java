package com.ai.agentlearning.knowledge;

import static com.ai.agentlearning.knowledge.KnowledgePolicyTest.settings;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class HttpRagSearchClientTest {
    @Test void usesKnowledgeBaseContractAndEncodesChineseOnce() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var request = new AtomicReference<String>();
        var auth = new AtomicReference<String>();
        var response = new AtomicReference<>("""
                {"code":0,"data":{"answerable":true,"decision":"ANSWER_FROM_EVIDENCE","trace":{"rerankKept":1},
                "hits":[{"id":"A","title":"售后","section":"办理","score":0.37,
                "excerpt":"申请流程","category":"安装","private":"不可见"}]}}
                """);
        server.createContext("/api/v1/knowledge/search", exchange -> {
            try (exchange) {
                request.set(exchange.getRequestURI().getRawQuery());
                var headers = exchange.getRequestHeaders();
                auth.set(exchange.getRequestMethod() + "/" + headers.getFirst("X-Client-Key")
                        + "/" + headers.getFirst("X-Client-Secret") + "/" + headers.getFirst("X-Tenant-Id")
                        + "/" + headers.getFirst("Authorization"));
                byte[] bytes = response.get().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try (var client = new HttpRagSearchClient(settings(Map.of("agent.knowledge.enabled", true,
                "agent.knowledge.client-key","demo", "agent.knowledge.client-secret","test-only",
                "agent.knowledge.tenant-id","example", "agent.knowledge.url",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/knowledge/search")), new ObjectMapper())) {
            var question = "如何申请？ + A&B #50%";
            var search = client.search(question,"ltm-demo.user","turn-9");
            var timeout = Duration.ofSeconds(5);
            var docs = search.block(timeout);
            assertEquals("GET/demo/test-only/example/null", auth.get());
            var params = Arrays.stream(request.get().split("&")).map(p -> p.split("=",2))
                    .collect(Collectors.toMap(p -> p[0], p -> URLDecoder.decode(p[1], StandardCharsets.UTF_8)));
            assertEquals(Map.of("q",question, "topK","3","candidates","10","hybrid","true","rerankTopK","3",
                    "minScore","0.08","relativeScoreRatio","0.0","coarseMinScore","3.0","rerankerEnabled","true"), params);
            assertEquals(1, docs.size());
            var hit = new ObjectMapper().valueToTree(docs.getFirst());
            assertEquals("A",hit.path("id").asText());
            assertEquals("申请流程",hit.path("excerpt").asText());
            assertEquals("办理",hit.path("section").asText());
            assertEquals("安装",hit.path("category").asText());
            assertFalse(hit.has("private"));
            response.set(response.get().replace("ANSWER_FROM_EVIDENCE","ESCALATE"));
            assertTrue(search.block(timeout).isEmpty(), "平台要求转人工时不能继续注入命中片段");
            response.set(response.get().replace("ESCALATE","BLOCKED_BY_POLICY"));
            assertTrue(search.block(timeout).isEmpty());
            response.set("{\"code\":403,\"data\":null}");
            assertThrows(IllegalStateException.class, () -> search.block(timeout));
            response.set("{\"code\":0,\"data\":{}}");
            assertThrows(IllegalStateException.class, () -> search.block(timeout));
        } finally {
            server.stop(0);
        }
    }
}
