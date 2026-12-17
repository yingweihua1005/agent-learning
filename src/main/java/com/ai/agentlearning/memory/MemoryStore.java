package com.ai.agentlearning.memory;

import com.ai.agentlearning.exception.RequestConflictException;
import jakarta.annotation.Resource;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MemoryStore {

    @Resource
    private MemoryPolicy policy;

    /** 数据库访问：所有记忆读写都走它，与轮次表共用同一个数据源。 */
    @Resource
    private JdbcTemplate db;

    /** 会话空闲多少秒后投递蒸馏任务；配置为非正数时按 1 秒兜底，避免 SQL 里出现负间隔。 */
    @Value("${ltm.idle-seconds}")
    private int idle;

    /**
     * 是否启用向量索引；由 {@code ltm.es-url} 是否留空决定。
     *
     * <p>留空时 {@link #enqueueIndex} 直接不投递 UPSERT 任务，
     * 召回降级为 MySQL 关键词匹配，记忆链路仍可用。
     */
    @Value("${ltm.es-url}")
    private String esUrl;

    /** 记忆开关、世代与数据版本三元组；所有授权复核都先读它。 */
    record Settings(boolean enabled, long epoch, long revision) {}

    /**
     * 读取用户的记忆设置。
     *
     * <p>设置行不存在时返回「未开启」，而不是抛异常：单用户演示里用户从未打开过记忆是常态，
     * 这时本轮应当静默地不参与记忆，而不是报错阻断问答。
     *
     * @param user 用户标识
     * @param lock 是否加行锁；需要「读后写」的管理变更与蒸馏收口必须传 true，
     *             纯读取（召回、注入前复核）传 false，避免无谓占锁
     * @return 记忆设置；不存在时为未开启
     */
    Settings settings(String user, boolean lock) {
        return db.query("SELECT enabled,epoch,revision FROM agent_memory_settings WHERE user_id=?"
                        + (lock ? " FOR UPDATE" : ""),
                (r,i) -> new Settings(r.getBoolean(1),r.getLong(2),r.getLong(3)),user)
                .stream().findFirst().orElse(new Settings(false,0,0));
    }

    /**
     * 写一条审计记录。
     *
     * <p>审计与业务写入同处一个事务（调用方已在事务内），因此「记忆变了但审计没记」不会发生。
     *
     * @param user    用户标识
     * @param action  动作：TOOL / DISTILL / MANUAL / EPISODE / REJECT / SKIP / REMOVED 等
     * @param subject 动作对象：属性名、事件编号或固定标识
     * @param turn    来源轮次标识；管理面操作没有来源轮次时传 null
     */
    void audit(String user,String action,String subject,String turn) {
        db.update("INSERT INTO agent_memory_audit(user_id,action,subject,source_turn_id) VALUES(?,?,?,?)",
                user,action,subject,turn);
    }

    /**
     * 给刚创建的轮次打上记忆世代戳。
     *
     * <p>把 {@code agent_memory_settings} 当前的 epoch/revision 抄到 turn 行上，
     * 后续召回、提交候选、蒸馏三处都靠它判断「这一轮是否属于当前记忆世代」。
     * 记忆未开启（{@code enabled=0}）时不打戳，该列保持 NULL，这一轮就不会参与记忆。
     *
     * @param user 用户标识
     * @param turn 轮次标识（turn.turn_id）
     */
    public void accepted(String user, String turn) {
        db.update("""
            UPDATE turn t JOIN agent_memory_settings s ON s.user_id=t.user_id
            SET t.memory_epoch=s.epoch,t.memory_revision=s.revision
            WHERE t.turn_id=? AND t.user_id=? AND s.enabled=1
            """,turn,user);
    }

    public void committed(MemoryRun run) {
        if (run == null || run.epoch == 0) return;
        var s = settings(run.user,true);
        if (!s.enabled || s.epoch != run.epoch) return;
        var source = db.queryForObject("""
            SELECT id,session_id,memory_revision FROM turn
            WHERE user_id=? AND turn_id=? AND status='SUCCEEDED' AND attempt_no=? AND memory_epoch=?
            """,(r,i)->new Source(r.getLong(1),run.turn,r.getString(2),r.getLong(3),run.question),
                run.user,run.turn,run.attempt,run.epoch);
        synchronized (run.pending) {
            for (var c : run.pending.values()) apply(run.user,source,c,"TOOL");
        }
        if (!MemoryPolicy.unsafe(source.text)) {
            int delay = Math.max(1, idle);
            db.update("""
                INSERT INTO agent_memory_job(user_id,kind,ref_id,session_id,epoch,due_at)
                VALUES(?,'DISTILL',?,?,?,TIMESTAMPADD(SECOND,?,NOW(6)))
                """,run.user,source.id,source.session,s.epoch,delay);
            db.update("""
                UPDATE agent_memory_job SET due_at=TIMESTAMPADD(SECOND,?,NOW(6))
                WHERE user_id=? AND session_id=? AND kind='DISTILL' AND status='READY' AND attempts=0
                """,delay,run.user,source.session);
        }
    }

    /** 记忆来源轮次的快照：主键、轮次标识、会话、记忆数据版本与本轮用户原文。 */
    record Source(long id,String turn,String session,long revision,String text) {}

    /**
     * 落一条记忆候选。
     *
     * <p>调用前必须已持有用户设置行锁（{@link #settings} 传 lock=true），
     * 所有管理、工具、蒸馏三条路径遵守同一加锁顺序，避免互相死锁。
     *
     * @param user   用户标识
     * @param source 来源轮次快照；{@code text} 用于校验证据确实出自本轮原文
     * @param c      候选：属性名、规范值、原文证据
     * @param origin 来源：TOOL（模型主动调用工具）/ DISTILL（后台蒸馏）/ MANUAL（用户手动设置）
     */
    void apply(String user,Source source,MemoryPolicy.Candidate c,String origin) {
        var decision = policy.evaluate(source.text, c, "DISTILL".equals(origin));
        if (!decision.accepted()) {
            audit(user, "REJECT", decision.reason().name(), source.turn);
            return;
        }
        if (c.key().equals("episode")) {
            String hash = MemoryHash.sha256(user+"|"+c.value().replaceAll("[\\s。，,.]",""));
            if (!db.queryForList("SELECT id FROM agent_memory_episode WHERE user_id=? AND content_hash=? FOR UPDATE",
                    user,hash).isEmpty()) return;
            db.update("""
                INSERT INTO agent_memory_episode(user_id,content,content_hash,source_turn_id,source_session_id,state,expires_at)
                VALUES(?,?,?,?,?,'ACTIVE',DATE_ADD(NOW(),INTERVAL 180 DAY))
                """,user,c.value(),hash,source.turn,source.session);
            long id = db.queryForObject("SELECT LAST_INSERT_ID()",Long.class);
            enqueueIndex(user,id,"UPSERT");
            audit(user,"EPISODE",String.valueOf(id),source.turn);
        } else {
            var rows = db.queryForList("""
                SELECT origin,state,last_source_id,min_revision FROM agent_memory_item
                WHERE user_id=? AND memory_key=? FOR UPDATE
                """,user,c.key());
            if (!rows.isEmpty()) {
                var old = rows.getFirst();
                if ("MANUAL".equals(old.get("origin")) || "BLOCKED".equals(old.get("state"))
                    || ((Number)old.get("last_source_id")).longValue() >= source.id
                    || ((Number)old.get("min_revision")).longValue() > source.revision) {
                    audit(user,"SKIP",c.key(),source.turn);
                    return;
                }
            }
            setItem(user,c.key(),c.value(),origin,"ACTIVE",source.turn,source.id,source.revision);
        }
        db.update("UPDATE agent_memory_settings SET revision=revision+1 WHERE user_id=?",user);
    }

    /**
     * 写入或更新一条结构化记忆。
     *
     * <p>主键冲突时走 {@code ON DUPLICATE KEY UPDATE} 覆盖值并递增 version，
     * 因此同一条属性反复被提取只会留一行，不会堆出历史版本。
     *
     * @param user   用户标识
     * @param key    属性名（{@code ltm.policy.fields} 白名单内）
     * @param value  属性值；屏蔽类操作传 null
     * @param origin 来源：TOOL / DISTILL / MANUAL / BLOCK / UNBLOCK
     * @param state  状态：ACTIVE / BLOCKED / EMPTY
     * @param turn   来源轮次标识；管理面操作传 null
     * @param id     来源轮次主键；管理面操作传 0
     * @param min    允许写入的最低 revision；用于拒绝「基于更早版本」的迟到写入
     */
    private void setItem(String user,String key,String value,String origin,String state,String turn,long id,long min) {
        db.update("""
            INSERT INTO agent_memory_item(user_id,memory_key,value_text,origin,state,source_turn_id,last_source_id,
                    version,min_revision,expires_at)
            VALUES(?,?,?,?,?,?,?,1,?,IF(? IN ('TOOL','DISTILL'),DATE_ADD(NOW(),INTERVAL 365 DAY),NULL)) AS new_item
            ON DUPLICATE KEY UPDATE value_text=new_item.value_text,origin=new_item.origin,state=new_item.state,
              source_turn_id=new_item.source_turn_id,last_source_id=new_item.last_source_id,version=agent_memory_item.version+1,
              min_revision=new_item.min_revision,expires_at=new_item.expires_at
            """,user,key,value,origin,state,turn,id,min,origin);
        audit(user,origin,key,turn);
    }

    /**
     * 投递向量索引任务。
     *
     * <p>未配置 ES 时只补投递 DELETE（清理可能残留的旧索引），
     * UPSERT 直接跳过——召回本就回表复核，索引缺失只影响召回质量，不影响正确性。
     *
     * @param user 用户标识
     * @param id   事件编号
     * @param kind UPSERT（建/更新索引）或 DELETE（删索引）
     */
    void enqueueIndex(String user,long id,String kind) {
        boolean indexing = !esUrl.isBlank();
        if (!indexing && !"DELETE".equals(kind)) return;
        if (!indexing && db.queryForList("SELECT id FROM agent_memory_job WHERE kind='UPSERT' AND ref_id=?",id).isEmpty()) return;
        db.update("""
            INSERT INTO agent_memory_job(user_id,kind,ref_id,epoch,due_at) VALUES(?,?,?,0,NOW(6))
            ON DUPLICATE KEY UPDATE status='READY',due_at=NOW(6),attempts=0,lease=NULL
            """,user,kind,id);
    }

    /**
     * 退役一条事件：清空正文、断开来源引用、取消待建索引并补投递删除。
     *
     * <p>正文置空而不是删行，是为了让「曾经存在过什么」在审计里仍可追溯，
     * 同时保证它不再可能被召回或索引出去。
     *
     * @param user 用户标识
     * @param id   事件编号
     */
    void retire(String user,long id) {
        if (db.update("""
            UPDATE agent_memory_episode SET state='DELETED',content=NULL,version=version+1,
                source_turn_id=NULL,source_session_id=NULL WHERE user_id=? AND id=? AND state='ACTIVE'
            """,user,id) == 0) return;
        db.update("UPDATE agent_memory_job SET status='CANCELLED' WHERE kind='UPSERT' AND ref_id=?",id);
        enqueueIndex(user,id,"DELETE");
        audit(user,"REMOVED",String.valueOf(id),null);
    }

    /**
     * 删除某会话产生的记忆痕迹。
     *
     * <p>三件事按同一顺序执行：取消该会话待蒸馏任务、把该会话产生的事件标记为 DELETED、
     * 解除结构化记忆对该会话轮次的来源引用（保留记忆本身，只断开来源）。
     * 最后 revision+1，让正在基于旧版本操作的前端收到冲突提示。
     *
     * @param user    用户标识
     * @param session 会话标识
     */
    public void deleteSession(String user,String session) {
        settings(user,true);
        db.update("DELETE FROM agent_memory_job WHERE user_id=? AND session_id=? AND kind='DISTILL'",user,session);
        db.queryForList("SELECT id FROM agent_memory_episode WHERE user_id=? AND source_session_id=? FOR UPDATE",
                Long.class,user,session).forEach(id->retire(user,id));
        db.update("""
            UPDATE agent_memory_item i JOIN turn t ON t.turn_id=i.source_turn_id
            SET i.source_turn_id=NULL WHERE i.user_id=? AND t.session_id=?
            """,user,session);
        db.update("UPDATE agent_memory_settings SET revision=revision+1 WHERE user_id=?",user);
    }

    /**
     * 管理面变更指令。{@code revision} 是乐观锁：与当前 revision 不一致说明记忆已被别的操作改过，
     * 直接抛 {@link RequestConflictException}，让前端刷新后重试，避免基于过期界面覆盖新数据。
     *
     * @param revision 客户端看到的记忆版本
     * @param action   操作类型：ENABLE / PAUSE / CLEAR / SET / BLOCK / UNBLOCK / DELETE_EPISODE / RETRY
     * @param key      目标属性名（SET / BLOCK / UNBLOCK 必填）
     * @param value    属性值（SET 必填）
     * @param id       目标事件编号（DELETE_EPISODE 必填）
     */
    public record Change(long revision,String action,String key,String value,Long id) {}

    /**
     * 执行一次管理面变更。
     *
     * @param user 用户标识
     * @param cmd  变更指令
     * @throws IllegalArgumentException  指令缺字段、属性或值不在白名单、记忆未开启时写属性
     * @throws RequestConflictException 记忆版本已变化
     */
    @Transactional
    public void change(String user,Change cmd) {
        if (cmd.action==null) throw new IllegalArgumentException("缺少操作类型");
        db.update("INSERT INTO agent_memory_settings(user_id) VALUES(?) ON DUPLICATE KEY UPDATE user_id=user_id",user);
        var s = settings(user,true);
        if (s.revision != cmd.revision) throw new RequestConflictException("记忆已变化，请刷新后再操作");
        db.update("UPDATE agent_memory_settings SET revision=revision+1 WHERE user_id=?",user);
        switch (cmd.action) {
            case "ENABLE","PAUSE","CLEAR" -> {
                boolean enabled = cmd.action.equals("ENABLE");
                if (enabled != s.enabled || cmd.action.equals("CLEAR")) {
                    db.update("UPDATE agent_memory_settings SET epoch=epoch+1,enabled=? WHERE user_id=?",enabled,user);
                    db.update("DELETE FROM agent_memory_job WHERE user_id=? AND kind='DISTILL'",user);
                }
                if (cmd.action.equals("CLEAR")) {
                    db.update("DELETE FROM agent_memory_item WHERE user_id=?",user);
                    db.queryForList("SELECT id FROM agent_memory_episode WHERE user_id=? AND state='ACTIVE' FOR UPDATE",
                            Long.class,user).forEach(id->retire(user,id));
                }
                audit(user,cmd.action,"settings",null);
            }
            case "SET","BLOCK","UNBLOCK" -> {
                boolean save = cmd.action.equals("SET");
                if (cmd.key==null || !policy.fields().containsKey(cmd.key)
                        || save && (!s.enabled || !policy.allowed(cmd.key,cmd.value)))
                    throw new IllegalArgumentException("请检查记忆开关、属性和可选值");
                if (cmd.action.equals("UNBLOCK") && db.queryForList("""
                    SELECT memory_key FROM agent_memory_item WHERE user_id=? AND memory_key=? AND state='BLOCKED'
                    """,user,cmd.key).isEmpty()) throw new IllegalArgumentException("该属性未屏蔽");
                setItem(user,cmd.key,save ? cmd.value : null,save?"MANUAL":cmd.action,
                    save?"ACTIVE":cmd.action.equals("BLOCK")?"BLOCKED":"EMPTY",null,0,s.revision+1);
            }
            case "DELETE_EPISODE" -> {
                if (cmd.id==null) throw new IllegalArgumentException("缺少事件编号");
                retire(user,cmd.id);
            }
            case "RETRY" -> {
                db.update("""
                    UPDATE agent_memory_job SET status='READY',due_at=NOW(),attempts=0
                    WHERE user_id=? AND status='FAILED'
                    """,user);
                audit(user,"RETRY","jobs",null);
            }
            default -> throw new IllegalArgumentException("未知操作");
        }
    }

    @Transactional(readOnly=true)
    public Map<String,Object> view(String user,long before) {
        var s = settings(user,false);
        return Map.of("enabled",s.enabled,"revision",s.revision,"fields",policy.fields(),
          "items",db.queryForList("""
            SELECT memory_key,value_text,state,origin,version,source_turn_id,expires_at FROM agent_memory_item
            WHERE user_id=? AND state<>'EMPTY' AND (expires_at IS NULL OR expires_at>NOW()) ORDER BY memory_key
            """,user),
          "episodes",db.queryForList("""
            SELECT id,content,source_turn_id,created_at,expires_at FROM agent_memory_episode
            WHERE user_id=? AND id<? AND state='ACTIVE' AND expires_at>NOW() ORDER BY id DESC LIMIT 30
            """,user,before),
          "failed",db.queryForObject("SELECT COUNT(*) FROM agent_memory_job WHERE user_id=? AND status='FAILED'",Long.class,user));
    }
}
