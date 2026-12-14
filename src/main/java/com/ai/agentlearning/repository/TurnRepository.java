package com.ai.agentlearning.repository;

import com.ai.agentlearning.entity.Turn;
import com.ai.agentlearning.mapper.TurnMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.stereotype.Repository;

/**
 * turn Repository：封装轮次写入与冷启动恢复所需的查询。
 *
 * <p>本表是短期记忆的<b>事实源</b>：Redis 里的 AgentState（摘要消息 + 最近原文）是热状态，
 * 可能被驱逐或过期；每轮真实的 user_message / answer 落在这里，
 * 由 {@code ContextRecoveryMiddleware} 在热状态缺失时据此重建上下文。
 * 因此「哪些行可恢复」的判据（status = SUCCEEDED）必须收在本层，
 * 避免中间件直接拼查询条件导致口径漂移。
 */
@Repository
public class TurnRepository extends BaseRepository<Turn> {

    /** turn 实体对应的强类型 Mapper。 */
    @Resource
    private TurnMapper turnMapper;

    /** 把具体类型的 Mapper 交给基类复用；字段注入已完成赋值，此处直接返回。 */
    @Override
    protected BaseMapper<Turn> mapper() {
        return turnMapper;
    }

    /**
     * 写入一条已成功完成的轮次，作为冷启动恢复的事实源。
     *
     * <p>只在 {@code AgentResultEvent}（成功最终结果）处调用：失败或取消的轮次不会产出该事件，
     * 因此不会把半轮问答写进事实源。
     *
     * <p><b>调用方必须先 {@code ConversationSessionRepository.ensureExists}</b>：
     * {@code fk_turn_conversation} 外键要求 session_id 指向真实会话行，
     * 直接插 turn 会报外键约束失败。
     *
     * @param sessionId 所属会话标识
     * @param turnId    服务端生成的轮次标识
     * @param userId    提问用户标识；turn.user_id 为 NOT NULL 且无默认值
     * @param question  用户本轮原始提问
     * @param answer    模型最终回答
     * @return 是否恰好插入一行
     */
    public boolean insertSucceeded(String sessionId, String turnId, String userId,
            String question, String answer) {
        LocalDateTime now = LocalDateTime.now();
        Turn turn = new Turn();
        turn.setTurnId(turnId);
        turn.setSessionId(sessionId);
        // user_id 同时是 Redis AgentState 键空间的 userId 段，两处必须用同一个值，
        // 否则冷恢复读到的会话与 Redis 里的热状态对不上。
        turn.setUserId(userId);
        turn.setUserMessage(question);
        turn.setAnswer(answer);
        // 状态是恢复判据：只有 SUCCEEDED 的轮次才会被冷恢复读取。
        turn.setStatus("SUCCEEDED");
        turn.setCreatedAt(now);
        turn.setFinishedAt(now);
        return save(turn);
    }

    /**
     * 查询某会话最近若干条已完成轮次，供 Redis 热状态缺失时重建上下文。
     *
     * <p>结果按自增主键<b>倒序</b>返回（最新在前），便于调用方直接取「最近 N 轮」；
     * 重建上下文需要时间正序，由调用方反转。
     *
     * <p>走 {@code idx_turn_session_status_id} 索引（session_id, status, id），
     * 三个条件全部命中索引列，无需回表扫描全表。
     *
     * @param sessionId 所属会话标识
     * @param limit     最多返回的轮次数
     * @return 已完成轮次，按 id 倒序；无记录时返回空列表
     */
    public List<Turn> findRecentSucceeded(String sessionId, int limit) {
        return turnMapper.selectList(new LambdaQueryWrapper<Turn>()
                .eq(Turn::getSessionId, sessionId)
                .eq(Turn::getStatus, "SUCCEEDED")
                // 以自增主键为游标而非 created_at：同秒内多条轮次的时间戳可能相同，
                // 用主键才能保证「最近 N 条」的边界稳定。
                .orderByDesc(Turn::getId)
                .last("LIMIT " + limit));
    }
}
