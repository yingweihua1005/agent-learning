package com.ai.agentlearning.memory;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 长期记忆召回：每轮开始时把与本轮相关的历史事实准备进 {@link MemoryRun}，供中间件注入模型输入。
 *
 * <p>召回有两条来源：
 * <ol>
 *   <li><b>结构化画像与偏好</b>：直接查 {@code agent_memory_item}，最多 12 条；</li>
 *   <li><b>非结构化历史经历</b>：仅当本轮提问含「上次/之前/还记得」等回溯意图时触发，
 *       先走 ES 向量+词法混合检索，失败或未配置 ES 时降级为最近 50 条的连续四字命中匹配。</li>
 * </ol>
 *
 * <p>召回结果只是<b>候选</b>：ES 返回的 id 必须回 MySQL 复核 state 与有效期后才进入模型，
 * 避免索引里的脏数据或已删除内容直接被当作事实。
 */
@Service
public class MemoryRecall {

    /** 数据库访问：复核轮次资格、读取结构化记忆与事件正文。 */
    @Resource
    private JdbcTemplate db;
    /** 记忆存储：读取当前用户的开关与世代版本。 */
    @Resource
    private MemoryStore store;
    /** 外部检索：ES 混合检索，失败时由本类降级。 */
    @Resource
    private MemoryRemote remote;
    /** 指标：召回耗时、候选条数、降级次数都要可观测。 */
    @Resource
    private MeterRegistry metrics;

    /**
     * 为本轮准备可注入的历史事实。
     *
     * <p>前置校验三个条件同时成立才召回：记忆已开启、当前世代一致、这一轮确实处于 RUNNING
     * 且世代戳匹配。任何一条不满足都直接返回（本轮不注入长期记忆），不抛异常——
     * 记忆召回是增益，不该因为它失败而阻断本轮问答。
     *
     * @param run 本轮运行时上下文，结果写回 {@code run.facts} / {@code run.epoch} / {@code run.revision}
     */
    public void prepare(MemoryRun run) {
        var timer=io.micrometer.core.instrument.Timer.start(metrics);
        try {
            var s=store.settings(run.user,false);
            if (!s.enabled() || db.queryForObject("""
                SELECT COUNT(*) FROM turn WHERE user_id=? AND turn_id=? AND attempt_no=?
                AND memory_epoch=? AND status='RUNNING'
                """,Integer.class,run.user,run.turn,run.attempt,s.epoch())!=1) return;
            var facts=new ArrayList<>(db.queryForList("""
                SELECT CONCAT(memory_key,'=',value_text) FROM agent_memory_item
                WHERE user_id=? AND state='ACTIVE' AND (expires_at IS NULL OR expires_at>NOW())
                ORDER BY memory_key DESC LIMIT 12
                """,String.class,run.user));
            if (run.question.length()<=600 && run.question.matches("(?s).*(上次|过去|曾经|之前|还记得|以前|那次|历史|接着|前天|昨天|上周|上个月|又|继续).*")) {
                List<Long> ids=List.of();
                try { ids=remote.search(run.user,run.question); }
                catch (Exception e) { metrics.counter("ltm.search.degraded").increment(); }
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
            run.epoch=s.epoch();
            metrics.counter("ltm.recall.candidates").increment(facts.size());
        } catch (RuntimeException e) {
            metrics.counter("ltm.recall.degraded").increment();
        } finally { timer.stop(metrics.timer("ltm.recall.duration")); }
    }

    /**
     * 关键词降级匹配：提问中任意连续四个字母数字字符出现在事件正文里即视为命中。
     *
     * <p>只在 ES 不可用或无命中时使用，要求四字连续是为了压低「的」「是」这类短片段造成的误召回。
     *
     * @param query   本轮提问
     * @param content 候选事件正文
     * @return 是否命中
     */
    static boolean overlaps(String query,String content) {
        String text=content.toLowerCase(Locale.ROOT);
        String question=query.toLowerCase(Locale.ROOT);
        for (int i=0;i+4<=question.length();i++) {
            String part=question.substring(i,i+4);
            if (text.contains(part) && part.matches("[\\p{L}\\p{N}]{4}")) return true;
        }
        return false;
    }

    /**
     * 注入前复核：本轮开始后记忆状态是否被改过。
     *
     * <p>模型调用是异步过程，期间用户可能关掉记忆（epoch 变）或后台蒸馏写入新事实（revision 变）。
     * 此时本轮准备好的 {@code run.facts} 已经过期，不应再注入。
     *
     * @param run 本轮运行时上下文
     * @return true 表示状态未变、可以注入
     */
    public boolean valid(MemoryRun run) {
        if (run==null || run.epoch==0) return false;
        try {
            var s=store.settings(run.user,false);
            return s.enabled() && s.epoch()==run.epoch && s.revision()==run.revision;
        } catch (RuntimeException e) { return false; }
    }
}
