package com.ai.agentlearning.repository;

import com.ai.agentlearning.agent.ConversationSummary;
import com.ai.agentlearning.entity.ConversationSession;
import com.ai.agentlearning.entity.TurnExecution;
import com.ai.agentlearning.mapper.ConversationSessionMapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.stereotype.Repository;

/** 会话 Repository：封装会话归属校验、列表、更新时间和删除操作。 */
@Repository
public class ConversationSessionRepository extends BaseRepository<ConversationSession> {

    /** 会话实体对应的强类型 Mapper。 */
    @Resource
    private ConversationSessionMapper sessionMapper;

    /** 把具体类型的 Mapper 交给基类复用；字段注入已完成赋值，此处直接返回。 */
    @Override
    protected BaseMapper<ConversationSession> mapper() {
        return sessionMapper;
    }

    /** 判断会话是否属于指定用户。 */
    public boolean existsByUser(String userId, String sessionId) {
        return sessionMapper.selectCount(new LambdaQueryWrapper<ConversationSession>()
                .eq(ConversationSession::getUserId, userId)
                .eq(ConversationSession::getSessionId, sessionId)) > 0;
    }

    /** 查询指定用户最近活跃的会话，并限制单次返回数量。 */
    public List<ConversationSession> findRecentByUser(String userId, int limit) {
        return sessionMapper.selectList(new LambdaQueryWrapper<ConversationSession>()
                .select(ConversationSession::getSessionId, ConversationSession::getTitle,
                        ConversationSession::getCreatedAt, ConversationSession::getUpdatedAt)
                .eq(ConversationSession::getUserId, userId)
                .orderByDesc(ConversationSession::getUpdatedAt)
                .orderByDesc(ConversationSession::getSessionId)
                .last("LIMIT " + limit));
    }

    /** 按归属锁住会话行。同一会话内跨表事务统一先锁会话，再修改轮次。 */
    public boolean lockOwned(String userId, String sessionId) {
        return sessionMapper.selectOne(new LambdaQueryWrapper<ConversationSession>()
                .select(ConversationSession::getSessionId)
                .eq(ConversationSession::getSessionId, sessionId)
                .eq(ConversationSession::getUserId, userId).last("FOR UPDATE")) != null;
    }

    public boolean claimTurn(String userId, TurnExecution execution) {
        return sessionMapper.update(null, new LambdaUpdateWrapper<ConversationSession>()
                .eq(ConversationSession::getSessionId, execution.sessionId())
                .eq(ConversationSession::getUserId, userId)
                .set(ConversationSession::getActiveTurnId, execution.turnId())
                .set(ConversationSession::getActiveAttemptNo, execution.attemptNo())) == 1;
    }

    private LambdaUpdateWrapper<ConversationSession> current(String userId, TurnExecution execution) {
        return new LambdaUpdateWrapper<ConversationSession>()
                .eq(ConversationSession::getSessionId, execution.sessionId())
                .eq(ConversationSession::getUserId, userId)
                .eq(ConversationSession::getActiveTurnId, execution.turnId())
                .eq(ConversationSession::getActiveAttemptNo, execution.attemptNo());
    }

    /** 旧执行不能清除新执行者。只有成功回复更新会话活跃时间。 */
    public boolean finishTurn(String userId, TurnExecution execution, boolean success) {
        return sessionMapper.update(null, current(userId, execution)
                .set(ConversationSession::getActiveTurnId, null)
                .set(ConversationSession::getActiveAttemptNo, null)
                .set(success, ConversationSession::getUpdatedAt, LocalDateTime.now())) == 1;
    }

    /** 摘要和游标从同一行读取，使冷恢复始终使用同一个检查点。 */
    public ConversationSummary loadSummary(String userId, String sessionId) {
        ConversationSession row = sessionMapper.selectOne(new LambdaQueryWrapper<ConversationSession>()
                .select(ConversationSession::getMemorySummary, ConversationSession::getMemorySummaryThroughId,
                        ConversationSession::getMemorySummaryFailures, ConversationSession::getMemorySummaryRetryAt)
                .eq(ConversationSession::getUserId, userId)
                .eq(ConversationSession::getSessionId, sessionId));
        return row == null ? ConversationSummary.EMPTY : new ConversationSummary(row.getMemorySummary(),
                row.getMemorySummaryThroughId(), row.getMemorySummaryFailures(), row.getMemorySummaryRetryAt());
    }

    /** 当前轮次与旧游标都匹配时才提交，阻止过期执行者覆盖摘要。 */
    public boolean saveSummary(String userId, TurnExecution execution, long expectedThroughId,
            ConversationSummary summary) {
        return sessionMapper.update(null, current(userId, execution)
                .eq(ConversationSession::getMemorySummaryThroughId, expectedThroughId)
                .set(ConversationSession::getMemorySummary, summary.text())
                .set(ConversationSession::getMemorySummaryThroughId, summary.throughTurnId())
                .set(ConversationSession::getMemorySummaryFailures, summary.failures())
                .set(ConversationSession::getMemorySummaryRetryAt, summary.retryAt())) == 1;
    }

    /** 删除指定用户拥有的会话；数据库外键负责级联删除 turn 记录。 */
    public boolean deleteByUser(String userId, String sessionId) {
        return sessionMapper.delete(new LambdaQueryWrapper<ConversationSession>()
                .eq(ConversationSession::getUserId, userId)
                .eq(ConversationSession::getSessionId, sessionId)) == 1;
    }
}
