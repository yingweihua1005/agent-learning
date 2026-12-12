package com.ai.agentlearning.repository;

import com.ai.agentlearning.entity.QuestionBinding;
import com.ai.agentlearning.entity.Turn;
import com.ai.agentlearning.mapper.TurnMapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.stereotype.Repository;

/** turn Repository：封装轮次写入、状态迁移和历史上下文查询。 */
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
     * 首次占用请求键并读取生效的绑定；调用方应在同一事务内完成会话创建。
     *
     * <p>写入用「无操作更新」保证并发下先到者胜出，随后用 {@code FOR UPDATE} 锁定读回
     * 真正生效的那一行。因此调用方拿到的一定是「所有实例都认可」的那份绑定，
     * 不会出现本实例以为自己绑定成功、实际被别的实例覆盖的情况。
     *
     * @param userId       用户标识
     * @param requestId    客户端请求键
     * @param sessionId    候选会话标识
     * @param questionHash 原始提问的 SHA-256 十六进制摘要
     * @return 当前生效的绑定
     */
    public QuestionBinding bindRequest(String userId, String requestId, String sessionId, String questionHash) {
        turnMapper.bindRequest(userId, requestId, sessionId, questionHash);
        return turnMapper.findRequestBinding(userId, requestId);
    }

    /**
     * 创建一条处理中轮次；本次提问和最终回答保存在同一行。
     *
     * @param userId    提问用户标识
     * @param sessionId 所属会话标识
     * @param turnId    服务端生成的轮次标识
     * @param question  用户本轮提问
     * @param requestId 客户端幂等键；未提供时为 null
     * @return 是否恰好插入一行
     */
    public boolean insertRunning(String userId, String sessionId, String turnId,
            String question, String requestId) {
        LocalDateTime now = LocalDateTime.now();
        Turn turn = new Turn();
        turn.setTurnId(turnId);
        turn.setRequestId(requestId);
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

    /**
     * 仅将仍在处理的轮次置为失败，避免覆盖已经完成的终态。
     *
     * <p>同时把 {@code request_id} 置为 NULL：唯一索引 {@code uk_turn_session_request_id}
     * 只允许一条有效轮次占用某个 requestId，失败后必须释放这个槽位，否则客户端用同一
     * requestId 重试时会撞唯一键。成功完成的轮次<b>不</b>释放——重试应该拿到同一个回答。
     *
     * @param sessionId 所属会话标识
     * @param turnId    轮次标识
     * @param reason    对用户脱敏后的失败原因
     * @return 是否恰好更新了一行
     */
    public boolean fail(String sessionId, String turnId, String reason) {
        LocalDateTime now = LocalDateTime.now();
        return turnMapper.update(null, new LambdaUpdateWrapper<Turn>()
                .eq(Turn::getSessionId, sessionId)
                .eq(Turn::getTurnId, turnId)
                .eq(Turn::getStatus, "RUNNING")
                .set(Turn::getStatus, "FAILED")
                .set(Turn::getErrorReason, reason)
                .set(Turn::getRequestId, null)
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
     * <p>与 {@link #fail} 一样释放 {@code request_id} 槽位：中断的轮次没有产出回答，
     * 客户端用同一 requestId 重试应当被允许。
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
                .set(Turn::getRequestId, null)
                .set(Turn::getFinishedAt, now)
                .set(Turn::getUpdatedAt, now)) == 1;
    }

    /**
     * 按会话与客户端幂等键查询轮次。
     *
     * <p>用于重试去重：同一次用户意图重复提交时，先看这个 requestId 是否已经落过轮次，
     * 再决定是返回已有结果、拒绝，还是正常新建。
     *
     * @param sessionId 所属会话标识
     * @param requestId 客户端幂等键
     * @return 匹配的轮次；不存在时返回 null
     */
    public Turn findBySessionAndRequestId(String sessionId, String requestId) {
        if (requestId == null) {
            return null;
        }
        return turnMapper.selectOne(new LambdaQueryWrapper<Turn>()
                .eq(Turn::getSessionId, sessionId)
                .eq(Turn::getRequestId, requestId)
                // 理论上唯一索引保证最多一行；显式排序让行为在极端情况下也可预期。
                .orderByDesc(Turn::getId)
                .last("LIMIT 1"));
    }

    /**
     * 查询游标之后最近完成的轮次，供 Redis 状态过期后恢复 Agent 上下文。
     *
     * <p>只取摘要游标之后的轮次：更早的历史已被滚动摘要覆盖，无需再进原文窗口。
     *
     * @param sessionId   会话标识
     * @param afterTurnId 摘要覆盖游标（不含）
     * @param limit       最多返回条数
     * @return 按时间倒序的已完成轮次
     */
    public List<Turn> findRecentSucceeded(String sessionId, long afterTurnId, int limit) {
        return turnMapper.selectList(succeededAfter(sessionId, afterTurnId)
                .orderByDesc(Turn::getId)
                .last("LIMIT " + limit));
    }

    /** 从摘要游标起读取最早一批待压缩轮次，避免跳过尚未摘要的旧内容。 */
    public List<Turn> findSummaryBatch(String sessionId, long afterTurnId, long throughTurnId, int limit) {
        return turnMapper.selectList(succeededAfter(sessionId, afterTurnId)
                .le(Turn::getId, throughTurnId)
                .orderByAsc(Turn::getId)
                .last("LIMIT " + limit));
    }

    /**
     * 构造"某会话、游标之后、已完成"的查询骨架，供恢复与摘要复用。
     *
     * <p>只 select 摘要真正需要的三列（id、提问、回答），避免把大字段与时间元数据带出来；
     * 游标用严格大于，保证摘要批次与原文恢复按同一边界切分、不重不漏。
     *
     * @param sessionId   会话标识
     * @param afterTurnId 起始轮次主键（不含），0 表示从头开始
     * @return 尚未设置排序与条数限制的查询条件
     */
    private LambdaQueryWrapper<Turn> succeededAfter(String sessionId, long afterTurnId) {
        return new LambdaQueryWrapper<Turn>()
                .select(Turn::getId, Turn::getUserMessage, Turn::getAnswer)
                .eq(Turn::getSessionId, sessionId)
                .eq(Turn::getStatus, "SUCCEEDED")
                .gt(Turn::getId, afterTurnId);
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

    /**
     * 批量回收超时仍停在 RUNNING 的孤儿轮次。
     *
     * <p>进程在模型调用中途崩溃（OOM、Pod 被驱逐）时，轮次会永远停在 RUNNING。
     * 本方法把创建时间早于阈值的 RUNNING 行置为 INTERRUPTED，并释放其 {@code request_id} 槽位。
     *
     * <p>带 {@code status = RUNNING} 条件保证只改真正超时的行：正常轮次在收口时会先于
     * 回收任务把状态改掉，这里不会误伤。
     *
     * @param createdBefore 创建时间早于该时刻的 RUNNING 行才会被回收
     * @param reason        写入 error_reason 的脱敏原因
     * @return 被回收的行数
     */
    public int expireOrphans(LocalDateTime createdBefore, String reason) {
        LocalDateTime now = LocalDateTime.now();
        return turnMapper.update(null, new LambdaUpdateWrapper<Turn>()
                .eq(Turn::getStatus, "RUNNING")
                .lt(Turn::getCreatedAt, createdBefore)
                .set(Turn::getStatus, "INTERRUPTED")
                .set(Turn::getErrorReason, reason)
                .set(Turn::getRequestId, null)
                .set(Turn::getFinishedAt, now)
                .set(Turn::getUpdatedAt, now));
    }
}
