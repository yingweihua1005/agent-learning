package com.ai.agentlearning.memory;

import com.ai.agentlearning.exception.RequestConflictException;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MemoryStore {
    final JdbcTemplate db;
    private final int idle;
    private final boolean indexing;
    public MemoryStore(JdbcTemplate db, @Value("${ltm.idle-seconds}") int idle,
                       @Value("${ltm.es-url}") String url) {
        this.db = db;
        this.idle = Math.max(1, idle);
        this.indexing = !url.isBlank();
    }

    record Settings(boolean enabled, long epoch, long revision) {}
    Settings settings(String user, boolean lock) {
        return db.query("SELECT enabled,epoch,revision FROM agent_memory_settings WHERE user_id=?"
                        + (lock ? " FOR UPDATE" : ""),
                (r,i) -> new Settings(r.getBoolean(1),r.getLong(2),r.getLong(3)),user)
                .stream().findFirst().orElse(new Settings(false,0,0));
    }

    void audit(String user,String action,String subject,String turn) {
        db.update("INSERT INTO agent_memory_audit(user_id,action,subject,source_turn_id) VALUES(?,?,?,?)",
                user,action,subject,turn);
    }

    public void accepted(String user, String turn) {
        if (!user.startsWith("ltm-")) return;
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
        var write = run.diagnostic.child("MEMORY_WRITE","事务内处理记忆候选");
        try {
            synchronized (run.pending) {
                write.attr("pending",run.pending.size());
                for (var c : run.pending.values()) apply(run.user,source,c,"TOOL");
            }
            boolean distill = !MemoryPolicy.unsafe(source.text);
            write.attr("distill",distill);
            if (distill) scheduleDistillation(run,source);
            write.end("SUCCESS");
        } catch (RuntimeException error) {
            write.error(error);
            throw error;
        }
    }

    private void scheduleDistillation(MemoryRun run, Source source) {
        db.update("""
            INSERT INTO agent_memory_job(user_id,kind,ref_id,session_id,epoch,due_at)
            VALUES(?,'DISTILL',?,?,?,TIMESTAMPADD(SECOND,?,NOW(6)))
            """,run.user,source.id,source.session,run.epoch,idle);
        db.update("""
            UPDATE agent_memory_job SET due_at=TIMESTAMPADD(SECOND,?,NOW(6))
            WHERE user_id=? AND session_id=? AND kind='DISTILL' AND status='READY' AND attempts=0
            """,idle,run.user,source.session);
    }

    record Source(long id,String turn,String session,long revision,String text) {}
    // 必须先持有主体设置行锁。所有管理、工具、蒸馏操作遵守相同顺序。
    void apply(String user,Source source,MemoryPolicy.Candidate c,String origin) {
        if (!MemoryPolicy.accepts(source.text,c,origin.equals("DISTILL"))) {
            audit(user,"REJECT","policy",source.turn);
            return;
        }
        if (c.key().equals("episode")) {
            String hash = MemoryIdentity.hash(user+"|"+c.value().replaceAll("[\\s。，,.]",""));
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

    void enqueueIndex(String user,long id,String kind) {
        if (indexing || "DELETE".equals(kind)) {
            if (!indexing && db.queryForList("SELECT id FROM agent_memory_job WHERE kind='UPSERT' AND ref_id=?",id).isEmpty()) return;
            db.update("""
                INSERT INTO agent_memory_job(user_id,kind,ref_id,epoch,due_at) VALUES(?,?,?,0,NOW(6))
                ON DUPLICATE KEY UPDATE status='READY',due_at=NOW(6),attempts=0,lease=NULL
                """,user,kind,id);
        }
    }

    void retire(String user,long id) {
        if (db.update("""
            UPDATE agent_memory_episode SET state='DELETED',content=NULL,version=version+1,
                source_turn_id=NULL,source_session_id=NULL WHERE user_id=? AND id=? AND state='ACTIVE'
            """,user,id) == 0) return;
        db.update("UPDATE agent_memory_job SET status='CANCELLED' WHERE kind='UPSERT' AND ref_id=?",id);
        enqueueIndex(user,id,"DELETE");
        audit(user,"REMOVED",String.valueOf(id),null);
    }

    public void deleteSession(String user,String session) {
        if (!user.startsWith("ltm-")) return;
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

    public record Change(long revision,String action,String key,String value,Long id) {}
    @Transactional
    public void change(String user,Change cmd) {
        if (!user.startsWith("ltm-") || cmd.action==null) throw new IllegalArgumentException("需要认证账号");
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
                if (cmd.key==null || !MemoryPolicy.FIELDS.containsKey(cmd.key)
                        || save && (!s.enabled || !MemoryPolicy.allowed(cmd.key,cmd.value)))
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
        return Map.of("enabled",s.enabled,"revision",s.revision,"fields",MemoryPolicy.FIELDS,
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
