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
     * 在调用模型前创建一条 RUNNING 轮次。
     *
     * <p>长期记忆的召回要求「本轮确实处于 RUNNING 且世代戳匹配」才放行
     * （见 {@code MemoryRecall.prepare}），因此必须在发起模型调用前先落这条记录，
     * 而不是等回答成功后才一次性写入。
     *
     * <p>RUNNING 轮次不会被冷启动恢复读取（恢复只查 SUCCEEDED），
     * 所以模型失败时留下的 RUNNING 行不会污染上下文。
     *
     * <p><b>调用方必须先 {@code ConversationSessionRepository.ensureExists}</b>：
     * {@code fk_turn_conversation} 外键要求 session_id 指向真实会话行，
     * 直接插 turn 会报外键约束失败。
     *
     * @param sessionId 所属会话标识
     * @param turnId    服务端生成的轮次标识
     * @param userId    提问用户标识；turn.user_id 为 NOT NULL 且无默认值
     * @param question  用户本轮原始提问
     * @param attemptNo 执行版本号；本分支一轮只执行一次，固定传 1
     * @return 是否恰好插入一行
     */
    public boolean insertRunning(String sessionId, String turnId, String userId,
            String question, int attemptNo) {
        Turn turn = new Turn();
        turn.setTurnId(turnId);
        turn.setSessionId(sessionId);
        // user_id 同时是 Redis AgentState 键空间的 userId 段，两处必须用同一个值，
        // 否则冷恢复读到的会话与 Redis 里的热状态对不上。
        turn.setUserId(userId);
        turn.setUserMessage(question);
        // 状态是恢复判据：只有 SUCCEEDED 的轮次才会被冷恢复读取。
        turn.setStatus("RUNNING");
        // 显式写入而不依赖数据库默认值：长期记忆按 turn_id + attempt_no 定位唯一一次执行，
        // 让「本轮用的哪个执行版本」在调用处可见。
        turn.setAttemptNo(attemptNo);
        turn.setCreatedAt(LocalDateTime.now());
        return save(turn);
    }

    /**
     * 把 RUNNING 轮次收口为 SUCCEEDED，写入最终回答。
     *
     * <p>按 {@code turn_id + status=RUNNING} 条件更新：只有仍处于 RUNNING 的行会被改写，
     * 避免重复收口覆盖已有结果。返回 false 表示没有命中，调用方据此放弃后续的记忆提交。
     *
     * @param turnId 轮次标识
     * @param answer 模型最终回答
     * @return 是否恰好更新一行
     */
    public boolean markSucceeded(String turnId, String answer) {
        Turn turn = new Turn();
        turn.setAnswer(answer);
        turn.setStatus("SUCCEEDED");
        turn.setFinishedAt(LocalDateTime.now());
        return turnMapper.update(turn, new LambdaQueryWrapper<Turn>()
                .eq(Turn::getTurnId, turnId)
                .eq(Turn::getStatus, "RUNNING")) == 1;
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
