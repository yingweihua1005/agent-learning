package com.ai.agentlearning.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class DiagnosticWriter {
    private static final Set<String> DEGRADED_STATES =
            Set.of("DEGRADED","TIMEOUT","UNAVAILABLE","FAILED","DENIED","REJECTED","LIMIT");
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final DiagnosticSettings settings;
    private final MeterRegistry metrics;
    private final ExecutorService workers = new ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(500), Thread.ofPlatform().daemon().name("turn-diagnostic-", 1).factory());

    public void submit(TurnTrace.Snapshot snapshot) {
        if (snapshot == null) return;
        try {
            workers.execute(() -> {
                try {
                    write(snapshot);
                } catch (DuplicateKeyException duplicate) {
                    // 同一终态可能被重复通知，保留首个已落库的快照。
                } catch (Exception failure) {
                    dropped(failure);
                }
            });
        } catch (RejectedExecutionException full) {
            dropped(full);
        }
    }

    private void dropped(Exception failure) {
        metrics.counter("agent.diagnostic.dropped").increment();
        log.warn("诊断快照未保存 type={}", failure.getClass().getSimpleName());
    }

    private void write(TurnTrace.Snapshot s) throws Exception {
        var entries = s.nodes();
        String completeness = s.completeness();
        String detail = json.writeValueAsString(Map.of("schemaVersion",1,"nodes",entries));
        if (detail.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 262144) {
            var minimal = entries.stream().map(n -> new TurnTrace.Entry(n.id(),n.parentId(),n.type(),n.name(),
                    n.startMs(),n.elapsedMs(),n.status(),Map.of())).toList();
            detail = json.writeValueAsString(Map.of("schemaVersion",1,"nodes",minimal,"truncated",true));
            completeness = "PARTIAL";
        }
        boolean degraded = "SUCCEEDED".equals(s.status()) &&
                (entries.stream().anyMatch(n -> DEGRADED_STATES.contains(n.status())
                        || ("RAG_SEARCH".equals(n.type()) && "EMPTY".equals(n.status())))
                || Set.of("FALLBACK","PARTIAL").contains(s.answerType()));
        String agents = entries.stream().filter(n->n.type().equals("AGENT"))
                .map(TurnTrace.Entry::name).distinct().collect(Collectors.joining(","));
        var k = s.key();
        boolean recovered = "RECOVERED".equals(completeness);
        long reported = s.usageCount();
        for (int attempt=0; ; attempt++) {
            try {
                db.update("""
                    INSERT INTO turn_diagnostic(execution_id,turn_id,attempt_no,session_id,user_id,
                      execution_status,answer_type,completeness,error_code,started_ms,total_ms,first_text_ms,
                      model_wall_ms,model_cumulative_ms,retrieval_ms,mcp_ms,model_calls,delegations,mcp_calls,
                      rag_calls,documents,memories,input_tokens,output_tokens,cached_tokens,usage_count,agents,degraded,detail)
                    VALUES(?,?,?,?,?, ?,?,?,?,?,?,?, ?,?,?,?,?,?,?, ?,?,?,?,?,?,?,?,?,?)
                    """,s.executionId(),k.turnId(),k.attemptNo(),k.sessionId(),s.user(),s.status(),s.answerType(),
                    completeness,s.errorCode(),s.started().toEpochMilli(),recovered ? null : s.totalMs(),s.firstTextMs(),
                    s.wall("MODEL"),s.sum("MODEL","elapsedMs"),s.wall("RAG_HTTP"),s.wall("MCP"),
                    s.count("MODEL"),s.count("DELEGATION"),s.count("MCP"),s.count("RAG_HTTP"),
                    s.sum("RAG_FILTER","added"),s.sum("MEMORY_RECALL","candidates"),
                    reported==0 ? null : s.sum("MODEL","inputTokens"),reported==0 ? null : s.sum("MODEL","outputTokens"),
                    reported==0 ? null : s.sum("MODEL","cachedTokens"),reported,agents,degraded,detail);
                break;
            } catch (TransientDataAccessException ex) {
                if (attempt >= 2) throw ex;
                Thread.sleep(100L << attempt);
            }
        }
    }

    @Scheduled(fixedDelay=3600000, initialDelay=60000)
    public void expire() {
        if (settings.enabled() && settings.retentionDays() > 0) {
            db.update("DELETE FROM turn_diagnostic WHERE created_at < TIMESTAMPADD(DAY,?,NOW()) LIMIT 5000",
                    -settings.retentionDays());
        }
    }

    @PreDestroy
    public void close() throws InterruptedException {
        workers.shutdown();
        workers.awaitTermination(3,TimeUnit.SECONDS);
    }
}
