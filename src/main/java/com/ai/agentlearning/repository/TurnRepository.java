package com.ai.agentlearning.repository;

import com.ai.agentlearning.entity.Turn;
import com.ai.agentlearning.mapper.TurnMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.stereotype.Repository;

/** turn Repository：封装轮次写入、状态迁移和历史上下文查询。 */
@Repository
public class TurnRepository extends BaseRepository<Turn> {

    /** turn 实体对应的强类型 Mapper。 */
    private final TurnMapper turnMapper;

    /** 通过构造器注入 turn Mapper。 */
    public TurnRepository(TurnMapper turnMapper) {
        super(turnMapper);
        this.turnMapper = turnMapper;
    }

    /** 创建一条处理中轮次；本次提问和最终回答保存在同一行。 */
    public boolean insertRunning(String userId, String sessionId, String turnId, String question) {
        LocalDateTime now = LocalDateTime.now();
        Turn turn = new Turn();
        turn.setTurnId(turnId);
        turn.setSessionId(sessionId);
        turn.setUserId(userId);
        turn.setUserMessage(question);
        turn.setStatus("RUNNING");
        turn.setErrorReason("");
        turn.setCreatedAt(now);
        turn.setUpdatedAt(now);
        return save(turn);
    }

    /** 仅在轮次仍为处理中时提交回答，使用状态条件避免重复或冲突收口。 */
    public boolean complete(String userId, String sessionId, String turnId, String answer) {
        LocalDateTime now = LocalDateTime.now();
        return turnMapper.update(null, new LambdaUpdateWrapper<Turn>()
                .eq(Turn::getUserId, userId)
                .eq(Turn::getSessionId, sessionId)
                .eq(Turn::getTurnId, turnId)
                .eq(Turn::getStatus, "RUNNING")
                .set(Turn::getAnswer, answer)
                .set(Turn::getStatus, "SUCCEEDED")
                .set(Turn::getFinishedAt, now)
                .set(Turn::getUpdatedAt, now)) == 1;
    }

    /** 仅将仍在处理的轮次置为失败，避免覆盖已经完成的终态。 */
    public boolean fail(String sessionId, String turnId, String reason) {
        LocalDateTime now = LocalDateTime.now();
        return turnMapper.update(null, new LambdaUpdateWrapper<Turn>()
                .eq(Turn::getSessionId, sessionId)
                .eq(Turn::getTurnId, turnId)
                .eq(Turn::getStatus, "RUNNING")
                .set(Turn::getStatus, "FAILED")
                .set(Turn::getErrorReason, reason)
                .set(Turn::getFinishedAt, now)
                .set(Turn::getUpdatedAt, now)) == 1;
    }

    /**
     * 仅将仍在处理的轮次置为中断，用于客户端主动断开流式连接的场景。
     *
     * <p>与 {@link #fail} 分开是因为语义不同：中断是客户端行为（用户关页面、切会话），
     * 不是系统故障，错误原因不应展示成「模型调用失败」。同样带 {@code status = RUNNING}
     * 条件，避免把已经落 SUCCEEDED 的终态改回中断。
     *
     * @param sessionId 所属会话标识
     * @param turnId    轮次标识
     * @param reason    对用户脱敏后的中断原因
     * @return 是否恰好更新了一行
     */
    public boolean interrupt(String sessionId, String turnId, String reason) {
        LocalDateTime now = LocalDateTime.now();
        return turnMapper.update(null, new LambdaUpdateWrapper<Turn>()
                .eq(Turn::getSessionId, sessionId)
                .eq(Turn::getTurnId, turnId)
                .eq(Turn::getStatus, "RUNNING")
                .set(Turn::getStatus, "INTERRUPTED")
                .set(Turn::getErrorReason, reason)
                .set(Turn::getFinishedAt, now)
                .set(Turn::getUpdatedAt, now)) == 1;
    }

    /** 查询最近完成的轮次，供 Redis 状态过期后恢复 Agent 上下文。 */
    public List<Turn> findRecentSucceeded(String sessionId, int limit) {
        return turnMapper.selectList(new LambdaQueryWrapper<Turn>()
                .select(Turn::getUserMessage, Turn::getAnswer)
                .eq(Turn::getSessionId, sessionId)
                .eq(Turn::getStatus, "SUCCEEDED")
                .orderByDesc(Turn::getId)
                .last("LIMIT " + limit));
    }

    /** 分页查询已完成轮次；游标按数据库自增主键向更早记录移动。 */
    public List<Turn> findHistoryPage(String sessionId, Long beforeTurnId, int limit) {
        LambdaQueryWrapper<Turn> query = new LambdaQueryWrapper<Turn>()
                .eq(Turn::getSessionId, sessionId)
                .eq(Turn::getStatus, "SUCCEEDED");
        if (beforeTurnId != null) {
            query.lt(Turn::getId, beforeTurnId);
        }
        return turnMapper.selectList(query.orderByDesc(Turn::getId).last("LIMIT " + limit));
    }
}
