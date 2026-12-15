package com.ai.agentlearning.memory;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import java.util.*;
import org.slf4j.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 长期记忆后台任务执行器：定时领取到期任务，完成蒸馏与向量索引同步。
 *
 * <p>任务状态机：{@code READY → RUNNING → DONE / READY / FAILED}。
 * 领取用 {@code FOR UPDATE SKIP LOCKED}，多个实例并发轮询不会重复处理同一条。
 *
 * <p><b>外部调用不持有行锁</b>：蒸馏要调模型、索引要调 embedding 与 ES，都可能超时。
 * 因此领取与收口各开一次短事务，中间那段外部调用完全在事务外，
 * 避免一次慢调用把行锁占住、拖住其他任务。
 *
 * <p>任务靠 {@code lease} 令牌标识归属：执行前用 {@link #owned} 复核，
 * 租约过期后即使迟到也不能再收口，防止两个实例同时写同一批记忆。
 */
@Component
public class MemoryWorker {

    private static final Logger LOG=LoggerFactory.getLogger(MemoryWorker.class);

    /** 短事务模板：领取与收口各用一次，外部调用不放进事务。 */
    @Resource
    private TransactionTemplate tx;
    /** 数据库访问：任务领取、租约复核、状态收口。 */
    @Resource
    private JdbcTemplate db;
    /** 记忆存储：读取设置、写入记忆条目。 */
    @Resource
    private MemoryStore store;
    /** 外部调用：模型蒸馏、ES 索引与删除。 */
    @Resource
    private MemoryRemote remote;
    /** 指标：任务成功/失败按类型分别计数。 */
    @Resource
    private MeterRegistry metrics;

    /**
     * 一次领取到的一批任务（同一会话最多 8 条），用首条任务的身份驱动整批处理。
     *
     * @param id      首条任务编号
     * @param user    用户标识
     * @param kind    任务类型：DISTILL（蒸馏）/ UPSERT（建索引）/ DELETE（删索引）
     * @param ref     关联的业务主键：DISTILL 指向 turn.id，UPSERT/DELETE 指向 episode.id
     * @param session 会话标识
     * @param epoch   任务入队时的记忆世代；执行前必须与当前世代一致
     * @param token   本次领取的租约令牌，收口时凭它确认归属
     */
    record Job(long id,String user,String kind,long ref,String session,long epoch,String token) {}

    /**
     * 领取一条到期任务；DISTILL 任务顺带把同一会话已到期的最多 7 条一并领走。
     *
     * <p>同一会话合并领取是为了让蒸馏一次性看到连续的上下文，
     * 避免把同一个会话拆成多次调用、每次只看一两条。
     *
     * @return 领到的任务；没有到期任务时返回 null
     */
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

    /**
     * 复核本批任务是否仍归本次领取所有。
     *
     * <p>租约 90 秒；外部调用慢于租约时任务会被别的实例领走，此时本实例必须放弃写入。
     * 加 {@code FOR UPDATE} 是为了在收口事务里锁住任务行，避免与领取动作交错。
     *
     * @param job 本批任务
     * @return true 表示租约仍有效、可以继续写入
     */
    private boolean owned(Job job) {
        return !db.queryForList("""
            SELECT id FROM agent_memory_job WHERE id=? AND lease=? AND status='RUNNING'
              AND due_at>NOW(6) FOR UPDATE
            """,job.id,job.token).isEmpty();
    }

    /**
     * 收口本批任务：按租约令牌把仍处于 RUNNING 的行改成目标状态并清空租约。
     *
     * @param job    本批任务
     * @param status 目标状态：DONE / CANCELLED / FAILED
     */
    private void finish(Job job,String status) {
        db.update("UPDATE agent_memory_job SET status=?,lease=NULL WHERE lease=? AND status='RUNNING'",
                status,job.token);
    }

    /**
     * 执行蒸馏：把本批已完成轮次交给模型提取稳定属性与历史事件，再经策略校验落库。
     *
     * <p>流程分两段：先在事务外读来源并调模型，再开短事务复核世代与租约后写入。
     * 世代变了（用户关过记忆）就整批取消，避免把用户已撤回授权的内容写进记忆。
     *
     * @param job 本批任务
     * @throws Exception 模型调用或索引失败，由 {@link #poll} 统一转成重试或失败状态
     */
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

    /**
     * 读取事件当前的有效正文。
     *
     * <p>索引任务不信任队列里的快照：事件可能在排队期间被删除或过期，
     * 因此每次同步都回表取当前状态，避免把已删除内容重新索引出去。
     *
     * @param job 索引任务
     * @return 有效正文；已删除或已过期时返回 null
     */
    private String active(Job job) {
        return db.queryForList("""
            SELECT content FROM agent_memory_episode WHERE id=? AND user_id=?
            AND state='ACTIVE' AND expires_at>NOW()
            """,String.class,job.ref,job.user).stream().findFirst().orElse(null);
    }

    /**
     * 同步向量索引：UPSERT 建索引、DELETE 删索引。
     *
     * <p>记忆关闭时 UPSERT 任务退回 READY 并延迟一分钟，而不是直接失败——
     * 用户可能只是临时关闭，重开后仍要补上索引。
     *
     * @param j 索引任务
     * @throws Exception 外部调用失败，由 {@link #poll} 统一转成重试或失败状态
     */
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

    /**
     * 定时轮询任务队列，单轮最多处理 8 批。
     *
     * <p>失败按 {@code 5 × attempts²} 秒退避重试，累计 3 次仍失败则置 FAILED，
     * 避免一次偶发外部故障把任务永久卡在重试循环里。
     */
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

    /**
     * 定时清理：事件到期退役、已完成任务与审计日志按保留期删除。
     *
     * <p>每批限制条数，避免一次性扫描过多行造成长事务。
     */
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
