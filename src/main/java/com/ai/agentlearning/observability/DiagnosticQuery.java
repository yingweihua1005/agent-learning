package com.ai.agentlearning.observability;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** 查询只信任服务器解析的 subject。列表不读取节点 JSON，问题预览只在查询时从本人的 turn 生成。 */
@Service
@RequiredArgsConstructor
public class DiagnosticQuery {
    private final DiagnosticSettings settings;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private static final String COLUMNS = """
            SELECT d.id,d.execution_id,d.turn_id,d.attempt_no,d.session_id,d.execution_status,
                   d.answer_type,d.completeness,d.error_code,d.started_ms,d.total_ms,d.first_text_ms,
                   d.model_wall_ms,d.model_cumulative_ms,d.retrieval_ms,d.mcp_ms,d.model_calls,
                   d.delegations,d.mcp_calls,d.rag_calls,d.documents,d.memories,d.input_tokens,
                   d.output_tokens,d.cached_tokens,d.usage_count,d.agents,d.degraded,
                   LEFT(t.user_message,64) AS preview
            """;
    private static final String OWN = """
             FROM turn_diagnostic d
             LEFT JOIN turn t ON t.turn_id=d.turn_id AND t.user_id=d.user_id AND t.session_id=d.session_id
             WHERE d.user_id=?
            """;

    private void authorize(String user) {
        if (!settings.allows(user)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    private long window(int hours) {
        if (hours < 1 || hours > 720) throw new IllegalArgumentException("时间范围应为 1 到 720 小时");
        return hours * 3600000L;
    }

    public Map<String,Object> overview(String user, int hours) {
        authorize(user);
        long now = System.currentTimeMillis();
        long start = now - window(hours);
        long width = (now-start) / 24;
        String range = " FROM turn_diagnostic WHERE user_id=? AND started_ms BETWEEN ? AND ? ";
        var summary = db.queryForMap("""
                SELECT COUNT(*) total, COUNT(IF(execution_status='SUCCEEDED',1,NULL)) succeeded,
                       COUNT(IF(execution_status='FAILED',1,NULL)) failed,
                       COUNT(IF(execution_status='INTERRUPTED',1,NULL)) interrupted,
                       COUNT(IF(execution_status='SUCCEEDED' AND degraded,1,NULL)) degraded,
                       ROUND(AVG(first_text_ms)) avg_first_ms, SUM(input_tokens) input_tokens,
                       SUM(output_tokens) output_tokens, SUM(usage_count) usage_count,
                       SUM(model_calls) model_calls, SUM(mcp_calls) mcp_calls, SUM(rag_calls) rag_calls,
                       SUM(delegations) delegations
                """ + range, user,start,now);
        summary.put("p95_ms", db.queryForObject("""
                SELECT MIN(total_ms) FROM (
                    SELECT total_ms,CUME_DIST() OVER (ORDER BY total_ms) AS percentile_rank
                """ + range + " AND total_ms IS NOT NULL) ranked WHERE percentile_rank >= 0.95",
                Long.class,user,start,now));
        var trend = db.queryForList("""
                SELECT LEAST(23,FLOOR((started_ms-?)/?)) bucket, COUNT(*) total,
                       SUM(execution_status='SUCCEEDED') succeeded, SUM(execution_status='FAILED') failed,
                       SUM(execution_status='INTERRUPTED') interrupted,
                       ROUND(AVG(total_ms)) avg_total_ms, ROUND(AVG(first_text_ms)) avg_first_ms,
                       SUM(input_tokens) input_tokens, SUM(output_tokens) output_tokens, SUM(usage_count) usage_count
                """ + range + " GROUP BY bucket ORDER BY bucket", start,width,user,start,now);
        var agents = new TreeSet<String>();
        for (String group : db.queryForList("SELECT DISTINCT agents" + range,String.class,user,start,now)) {
            if (!group.isBlank()) agents.addAll(List.of(group.split(",")));
        }
        return Map.of("summary",summary,"trend",trend,"agents",agents,"startMs",start,"bucketMs",width);
    }

    public record Page(List<Map<String,Object>> items, boolean more) {}

    public Page recent(String user, int hours, String status, String agent, UUID sessionId, Long before, int limit) {
        authorize(user);
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("条数应为 1 到 100");
        String sql = COLUMNS + OWN + " AND d.started_ms>=?";
        var args = new ArrayList<Object>(List.of(user, System.currentTimeMillis()-window(hours)));
        if ("DEGRADED".equals(status)) {
            sql += " AND d.execution_status='SUCCEEDED' AND d.degraded";
        } else if (status != null && !status.isBlank()) {
            sql += " AND d.execution_status=?";
            args.add(status);
        }
        if (agent != null && !agent.isBlank()) {
            sql += " AND FIND_IN_SET(?,d.agents)>0";
            args.add(agent);
        }
        if (sessionId != null) {
            sql += " AND d.session_id=?";
            args.add(sessionId.toString());
        }
        if (before != null) {
            sql += " AND d.id<?";
            args.add(before);
        }
        args.add(limit+1);
        var rows = db.queryForList(sql + " ORDER BY d.id DESC LIMIT ?", args.toArray());
        boolean more = rows.size()>limit;
        if (more) rows.removeLast();
        rows.forEach(this::maskPreview);
        return new Page(rows,more);
    }

    public List<Map<String,Object>> attempts(String user, UUID turn) {
        authorize(user);
        var rows = db.queryForList(COLUMNS + OWN + " AND d.turn_id=? ORDER BY d.attempt_no DESC",user,turn.toString());
        rows.forEach(this::maskPreview);
        return rows;
    }

    public Map<String,Object> execution(String user, UUID id) throws JsonProcessingException {
        authorize(user);
        var rows = db.queryForList(COLUMNS + ",CAST(d.detail AS CHAR) AS detail " + OWN
                + " AND d.execution_id=?",user,id.toString());
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var row = rows.getFirst();
        maskPreview(row);
        row.put("detail",json.readTree((String) row.get("detail")));
        return row;
    }

    private void maskPreview(Map<String,Object> row) {
        if (row.get("preview") instanceof String s) {
            row.put("preview",s.replaceAll("(?i)https?://\\S+|\\S+@\\S+|[a-z0-9_./:+-]{6,}|\\d+", "•••"));
        }
    }
}
