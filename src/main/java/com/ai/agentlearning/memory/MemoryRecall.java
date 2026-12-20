package com.ai.agentlearning.memory;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class MemoryRecall {
    private final JdbcTemplate db;
    private final MemoryStore store;
    private final MemoryRemote remote;
    private final MeterRegistry metrics;

    public void prepare(MemoryRun run) {
        var node = run.diagnostic.child("MEMORY_RECALL","长期记忆召回");
        if (!run.user.startsWith("ltm-")) {
            node.attr("reason","NO_ACCOUNT").end("SKIPPED");
            return;
        }
        var timer=io.micrometer.core.instrument.Timer.start(metrics);
        try {
            var s=store.settings(run.user,false);
            if (!s.enabled() || db.queryForObject("""
                SELECT COUNT(*) FROM turn WHERE user_id=? AND turn_id=? AND attempt_no=?
                AND memory_epoch=? AND status='RUNNING'
                """,Integer.class,run.user,run.turn,run.attempt,s.epoch())!=1) {
                node.attr("reason","NO_CONSENT").end("SKIPPED");
                return;
            }
            var facts=new ArrayList<>(db.queryForList("""
                SELECT CONCAT(memory_key,'=',value_text) FROM agent_memory_item
                WHERE user_id=? AND state='ACTIVE' AND (expires_at IS NULL OR expires_at>NOW())
                ORDER BY memory_key DESC LIMIT 12
                """,String.class,run.user));
            node.attr("profile",facts.size());
            if (run.question.length()<=600 && run.question.matches("(?s).*(上次|过去|曾经|之前|还记得|以前|那次|历史|接着|前天|昨天|上周|上个月|又|继续).*")) {
                List<Long> ids=List.of();
                var search=node.child("MEMORY_SEARCH","历史事件检索");
                try { ids=remote.search(run.user,run.question); search.attr("hits",ids.size()).end("SUCCESS"); }
                catch (Exception e) { search.end("DEGRADED"); metrics.counter("ltm.search.degraded").increment(); }
                int before=facts.size();
                if (!ids.isEmpty()) {
                    String slots=String.join(",",Collections.nCopies(ids.size(),"?"));
                    var args=new ArrayList<Object>(ids);
                    args.add(run.user);
                    Map<Long,String> verified=new HashMap<>();
                    db.query("SELECT id,content FROM agent_memory_episode WHERE id IN ("+slots+
                            ") AND user_id=? AND state='ACTIVE' AND expires_at>NOW()",
                            r->{verified.put(r.getLong(1),r.getString(2));},args.toArray());
                    ids.stream().distinct().map(verified::get).filter(Objects::nonNull).limit(3)
                            .forEach(text->facts.add("历史用户陈述："+text));
                }
                if (facts.size()==before) {
                    node.attr("keywordFallback",true);
                    // 无语义索引或查询降级时只检查最近 50 条，要求连续关键词命中。
                    db.queryForList("""
                        SELECT content FROM agent_memory_episode WHERE user_id=? AND state='ACTIVE'
                        AND expires_at>NOW() ORDER BY id DESC LIMIT 50
                        """,String.class,run.user).stream().filter(t->overlaps(run.question,t))
                        .limit(3).forEach(t->facts.add("历史用户陈述："+t));
                }
            }
            run.revision=s.revision();
            run.facts=List.copyOf(facts);
            node.attr("candidates",facts.size()).end("SUCCESS");
            run.epoch=s.epoch();
            metrics.counter("ltm.recall.candidates").increment(facts.size());
        } catch (RuntimeException e) {
            node.end("DEGRADED");
            metrics.counter("ltm.recall.degraded").increment();
        } finally { timer.stop(metrics.timer("ltm.recall.duration")); }
    }

    static boolean overlaps(String query,String content) {
        String text=content.toLowerCase(Locale.ROOT);
        String question=query.toLowerCase(Locale.ROOT);
        for (int i=0;i+4<=question.length();i++) {
            String part=question.substring(i,i+4);
            if (text.contains(part) && part.matches("[\\p{L}\\p{N}]{4}")) return true;
        }
        return false;
    }

    public boolean valid(MemoryRun run) {
        if (run==null || run.epoch==0) return false;
        try {
            var s=store.settings(run.user,false);
            return s.enabled() && s.epoch()==run.epoch && s.revision()==run.revision;
        } catch (RuntimeException e) { return false; }
    }
}
