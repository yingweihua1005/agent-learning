package com.ai.agentlearning.repository;

import com.ai.agentlearning.agent.ConversationSummary;
import com.ai.agentlearning.entity.ConversationSession;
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

    /**
     * 在创建 RUNNING 轮次的同一事务中登记执行者；较旧的执行者不再有权提交。
     *
     * <p>登记后本会话的 {@code active_turn_id} 指向本轮，后续 {@link #finishTurn} 会校验
     * 同一个值。新轮次接管时这里会直接覆盖旧值，旧轮次即使晚收到模型结果，
     * 也会因为条件不匹配而无法提交——这是 Redis 租约之外的第二道独立栅栏，
     * 两者互不依赖：租约过期后 Redis 不再可信，但数据库仍然能拦住旧轮次。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @param turnId    本轮轮次标识
     * @return 是否恰好更新了一行
     */
    public boolean claimTurn(String userId, String sessionId, String turnId) {
        return sessionMapper.update(null, new LambdaUpdateWrapper<ConversationSession>()
                .eq(ConversationSession::getUserId, userId)
                .eq(ConversationSession::getSessionId, sessionId)
                .set(ConversationSession::getActiveTurnId, turnId)) == 1;
    }

    /**
     * 条件更新会话活跃时间并注销执行者；提交轮次与此更新必须在同一事务内。
     *
     * <p>{@code active_turn_id} 条件是轮次栅栏的核心：只有仍被会话认可的执行者才能更新，
     * 影响 0 行说明本轮已被新轮次接管或会话已删除，调用方必须放弃提交。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @param turnId    本轮轮次标识
     * @return 是否恰好更新了一行
     */
    public boolean finishTurn(String userId, String sessionId, String turnId) {
        LocalDateTime now = LocalDateTime.now();
        return sessionMapper.update(null, new LambdaUpdateWrapper<ConversationSession>()
                .eq(ConversationSession::getUserId, userId)
                .eq(ConversationSession::getSessionId, sessionId)
                .eq(ConversationSession::getActiveTurnId, turnId)
                .set(ConversationSession::getActiveTurnId, null)
                .set(ConversationSession::getUpdatedAt, now)) == 1;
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
    public boolean saveSummary(String userId, String sessionId, String turnId, long expectedThroughId,
            ConversationSummary summary) {
        return sessionMapper.update(null, new LambdaUpdateWrapper<ConversationSession>()
                .eq(ConversationSession::getUserId, userId)
                .eq(ConversationSession::getSessionId, sessionId)
                .eq(ConversationSession::getActiveTurnId, turnId)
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
