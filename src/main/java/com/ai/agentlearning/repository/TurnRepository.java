package com.ai.agentlearning.repository;

import com.ai.agentlearning.entity.TurnExecution;
import com.ai.agentlearning.service.ExecutionSnapshotFactory.Snapshot;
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

    /** 按用户查重。先找原请求再核对会话，首帧丢失时也能恢复。 */
    public Turn findByUserAndRequestId(String userId, String requestId) {
        if (requestId == null) {
            return null;
        }
        return turnMapper.selectOne(new LambdaQueryWrapper<Turn>()
                .select(Turn::getId, Turn::getTurnId, Turn::getSessionId, Turn::getRequestHash,
                        Turn::getRequestPayload, Turn::getStatus, Turn::getAttemptNo, Turn::getAnswer)
                .eq(Turn::getUserId, userId).eq(Turn::getRequestId, requestId));
    }

    public boolean hasLaterSuccess(String sessionId, long id) {
        return turnMapper.exists(new LambdaQueryWrapper<Turn>()
                .eq(Turn::getSessionId, sessionId).eq(Turn::getStatus, "SUCCEEDED").gt(Turn::getId, id));
    }

    /** 仅在会话事务内替换旧绑定，插入新业务行失败时一并回滚。 */
    public boolean removeLegacy(long id) {
        return turnMapper.delete(new LambdaQueryWrapper<Turn>()
                .eq(Turn::getId, id).eq(Turn::getStatus, "LEGACY_BOUND")) == 1;
    }

    /** 原地重试，不能覆盖已结束的其他执行版本。 */
    public boolean restart(Turn row, Snapshot snapshot) {
        LocalDateTime now = LocalDateTime.now();
        return turnMapper.update(null, new LambdaUpdateWrapper<Turn>()
                .eq(Turn::getId, row.getId()).eq(Turn::getAttemptNo, row.getAttemptNo())
                .in(Turn::getStatus, "FAILED", "INTERRUPTED")
                .set(Turn::getStatus, "RUNNING").set(Turn::getAttemptNo, row.getAttemptNo() + 1)
                .set(Turn::getAttemptStartedAt, now).set(Turn::getUpdatedAt, now)
                .set(Turn::getModelName, snapshot.modelName()).set(Turn::getExecutionConfig, snapshot.config())
                .set(Turn::getErrorReason, "").set(Turn::getAnswer, null).set(Turn::getFinishedAt, null)) == 1;
    }

    /** 所有终态更新均须匹配当前 RUNNING 执行版本。 */
    public boolean finish(TurnExecution execution, String status, String answer, String reason) {
        LocalDateTime now = LocalDateTime.now();
        return turnMapper.update(null, new LambdaUpdateWrapper<Turn>()
                .eq(Turn::getTurnId, execution.turnId()).eq(Turn::getSessionId, execution.sessionId())
                .eq(Turn::getAttemptNo, execution.attemptNo()).eq(Turn::getStatus, "RUNNING")
                .set(Turn::getAnswer, answer).set(Turn::getErrorReason, reason)
                .set(Turn::getStatus, status).set(Turn::getFinishedAt, now).set(Turn::getUpdatedAt, now)) == 1;
    }

    /** 会话删除前脱离外键，只保留用于拒绝重放的用户及请求键。 */
    public void retireKeys(String userId, String sessionId) {
        turnMapper.update(null, new LambdaUpdateWrapper<Turn>()
                .eq(Turn::getUserId, userId).eq(Turn::getSessionId, sessionId).isNotNull(Turn::getRequestId)
                .set(Turn::getStatus, "DELETED").set(Turn::getSessionId, null).set(Turn::getTurnId, null)
                .set(Turn::getUserMessage, null).set(Turn::getAnswer, null).set(Turn::getErrorReason, "")
                .set(Turn::getRequestPayload, null).set(Turn::getRequestHash, null)
                .set(Turn::getExecutionConfig, null).set(Turn::getModelName, null)
                .set(Turn::getAttemptNo, 0).set(Turn::getAttemptStartedAt, null)
                .set(Turn::getFinishedAt, null).set(Turn::getUpdatedAt, LocalDateTime.now()));
    }

    /** 扫描只读候选，逐行在会话事务中校验版本，避免回收刚重试的轮次。 */
    public List<Turn> expiredAttempts(LocalDateTime before) {
        return turnMapper.selectList(new LambdaQueryWrapper<Turn>()
                .select(Turn::getUserId, Turn::getTurnId, Turn::getSessionId, Turn::getAttemptNo, Turn::getAttemptStartedAt)
                .eq(Turn::getStatus, "RUNNING").lt(Turn::getAttemptStartedAt, before)
                .orderByAsc(Turn::getAttemptStartedAt, Turn::getId).last("LIMIT 100"));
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
                .select(Turn::getId, Turn::getTurnId, Turn::getAttemptNo, Turn::getUserMessage, Turn::getAnswer,
                        Turn::getCreatedAt, Turn::getFinishedAt)
                .eq(Turn::getSessionId, sessionId)
                .eq(Turn::getStatus, "SUCCEEDED");
        if (beforeTurnId != null) {
            query.lt(Turn::getId, beforeTurnId);
        }
        return turnMapper.selectList(query.orderByDesc(Turn::getId).last("LIMIT " + limit));
    }

}
