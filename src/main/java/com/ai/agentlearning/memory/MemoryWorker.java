package com.ai.agentlearning.memory;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.slf4j.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** 状态机 READY -> RUNNING -> DONE / READY / FAILED。外部调用不持有行锁。 */
@Component
@RequiredArgsConstructor
public class MemoryWorker {
    private static final Logger LOG=LoggerFactory.getLogger(MemoryWorker.class);
    private final TransactionTemplate tx;
    private final JdbcTemplate db;
    private final MemoryStore store;
    private final MemoryRemote remote;
    private final MeterRegistry metrics;
    record Job(long id,String user,String kind,long ref,String session,long epoch,String token) {}

    private Job claim() {
        String token=UUID.randomUUID().toString();
        var jobs=db.query("""
            SELECT id,user_id,kind,ref_id,session_id,epoch FROM agent_memory_job
            WHERE status IN ('READY','RUNNING') AND due_at<=NOW(6)
            ORDER BY due_at,id LIMIT 1 FOR UPDATE SKIP LOCKED
            """,(r,i)->new Job(r.getLong(1),r.getString(2),r.getString(3),r.getLong(4),
                r.getString(5),r.getLong(6),token));
        if (jobs.isEmpty()) return null;
        var j=jobs.getFirst();
        // 一次领取同一会话最多 8 条已到期消息，按原始顺序处理。
        var ids=new ArrayList<Long>();
        ids.add(j.id);
        if (j.kind.equals("DISTILL")) {
            ids.addAll(db.queryForList("""
                SELECT id FROM agent_memory_job WHERE user_id=? AND session_id=? AND epoch=? AND id<>?
                AND status='READY' AND due_at<=NOW(6) ORDER BY ref_id LIMIT 7 FOR UPDATE SKIP LOCKED
                """,Long.class,j.user,j.session,j.epoch,j.id));
        }
        for (var id:ids) db.update("""
            UPDATE agent_memory_job SET lease=?,status='RUNNING',attempts=attempts+1,
            due_at=DATE_ADD(NOW(6),INTERVAL 90 SECOND) WHERE id=?
            """,token,id);
        return j;
    }

    private boolean owned(Job job) {
        return !db.queryForList("""
            SELECT id FROM agent_memory_job WHERE id=? AND lease=? AND status='RUNNING'
              AND due_at>NOW(6) FOR UPDATE
            """,job.id,job.token).isEmpty();
    }
    private void finish(Job job,String status) {
        db.update("UPDATE agent_memory_job SET status=?,lease=NULL WHERE lease=? AND status='RUNNING'",
                status,job.token);
    }

    private void distill(Job job) throws Exception {
        var sources=db.query("""
            SELECT t.id,t.turn_id,t.session_id,t.memory_revision,t.user_message
            FROM agent_memory_job j JOIN turn t ON j.ref_id=t.id AND j.user_id=t.user_id
            JOIN agent_memory_settings s ON s.user_id=t.user_id
            WHERE j.lease=? AND j.status='RUNNING' AND j.user_id=? AND t.status='SUCCEEDED'
              AND s.enabled=1 AND s.epoch=j.epoch AND t.memory_epoch=j.epoch ORDER BY t.id
            """,(r,i)->new MemoryStore.Source(r.getLong(1),r.getString(2),r.getString(3),r.getLong(4),
                r.getString(5)),job.token,job.user).stream()
            .filter(s->s.text().length()<=1000 && !MemoryPolicy.unsafe(s.text())).toList();
        var proposals=sources.isEmpty()?List.<MemoryRemote.Proposal>of():remote.distill(sources);
        tx.executeWithoutResult(status->{
            var s=store.settings(job.user,true);
            if (!owned(job)) return;
            if (!s.enabled() || s.epoch()!=job.epoch) {
                finish(job,"CANCELLED");
                return;
            }
            for (var source:sources) for (var c:proposals) {
                if (source.id()==c.source()) store.apply(job.user,source,
                        new MemoryPolicy.Candidate(c.key(),c.value(),c.evidence()),"DISTILL");
            }
            finish(job,"DONE");
        });
    }

    private String active(Job job) {
        return db.queryForList("""
            SELECT content FROM agent_memory_episode WHERE id=? AND user_id=?
            AND state='ACTIVE' AND expires_at>NOW()
            """,String.class,job.ref,job.user).stream().findFirst().orElse(null);
    }

    private void sync(Job j) throws Exception {
        if (j.kind.equals("DELETE")) remote.remove(j.ref);
        else {
            if (!store.settings(j.user,false).enabled()) {
                db.update("""
                    UPDATE agent_memory_job SET status='READY',lease=NULL,attempts=attempts-1,
                        due_at=DATE_ADD(NOW(),INTERVAL 1 MINUTE) WHERE id=? AND lease=? AND status='RUNNING'
                    """,j.id,j.token);
                return;
            }
            String content=active(j);
            if (content!=null) remote.index(j.ref,j.user,content);
        }
        tx.executeWithoutResult(status->{
            store.settings(j.user,true);
            // 删除与迟到的索引请求交错时再次投递删除。召回始终回表。
            if (j.kind.equals("UPSERT") && active(j)==null) store.enqueueIndex(j.user,j.ref,"DELETE");
            if (owned(j)) finish(j,"DONE");
        });
    }

    @Scheduled(fixedDelayString="${ltm.poll-ms}")
    public void poll() {
        for (int n=0;n<8;n++) {
            Job j=tx.execute(status->claim());
            if (j==null) return;
            try {
                if (j.kind.equals("DISTILL")) distill(j); else sync(j);
                metrics.counter("ltm.job","kind",j.kind,"result","ok").increment();
            } catch (Exception e) {
                LOG.warn("memory job={} type={} error={}",j.id,j.kind,e.getClass().getSimpleName());
                metrics.counter("ltm.job","kind",j.kind,"result","error").increment();
                db.update("""
                    UPDATE agent_memory_job SET status=IF(attempts>=3,'FAILED','READY'),lease=NULL,
                      due_at=TIMESTAMPADD(SECOND,5*attempts*attempts,NOW(6))
                    WHERE status='RUNNING' AND lease=?
                    """,j.token);
            }
        }
    }

    @Scheduled(fixedDelay=60000)
    public void expire() {
        db.query("SELECT id,user_id FROM agent_memory_episode WHERE state='ACTIVE' AND expires_at<=NOW() LIMIT 100",
                (r,i)->Map.entry(r.getLong(1),r.getString(2))).forEach(row->tx.executeWithoutResult(status->{
                    store.settings(row.getValue(),true);
                    store.retire(row.getValue(),row.getKey());
                }));
        db.update("DELETE FROM agent_memory_job WHERE status IN ('DONE','CANCELLED') AND due_at<NOW()-INTERVAL 7 DAY LIMIT 500");
        db.update("DELETE FROM agent_memory_audit WHERE created_at<NOW()-INTERVAL 90 DAY LIMIT 500");
    }
}
