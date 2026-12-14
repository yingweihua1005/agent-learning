package com.ai.agentlearning.repository;

import com.ai.agentlearning.entity.ConversationSession;
import com.ai.agentlearning.mapper.ConversationSessionMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import org.springframework.stereotype.Repository;

/**
 * agent_conversation Repository：保证会话行存在，满足 turn 表的外键约束。
 *
 * <p>本分支不实现会话列表、标题编辑等能力，只提供「确保存在」这一个方法。
 * 之所以需要它：{@code turn.fk_turn_conversation} 要求 session_id 指向真实会话，
 * 而本分支的 sessionId 由业务层随手生成，不先落会话行就会插入失败。
 */
@Repository
public class ConversationSessionRepository extends BaseRepository<ConversationSession> {

    /** agent_conversation 实体对应的强类型 Mapper。 */
    @Resource
    private ConversationSessionMapper sessionMapper;

    /** 把具体类型的 Mapper 交给基类复用；字段注入已完成赋值，此处直接返回。 */
    @Override
    protected BaseMapper<ConversationSession> mapper() {
        return sessionMapper;
    }

    /**
     * 确保会话行存在；已存在则不改动任何列。
     *
     * <p>先查后插而非直接插入：并发首轮可能同时为同一 sessionId 建会话，
     * 直接插入会撞主键冲突。这里把冲突留给唯一索引兜底——捕获后视为已存在，
     * 因为会话行的内容（userId / title）在首次创建后本分支不会再修改。
     *
     * @param sessionId 会话标识
     * @param userId    会话所属用户标识
     * @param title     会话标题；取首条提问截断
     */
    public void ensureExists(String sessionId, String userId, String title) {
        Long existing = sessionMapper.selectCount(new LambdaQueryWrapper<ConversationSession>()
                .eq(ConversationSession::getSessionId, sessionId));
        if (existing != null && existing > 0) {
            // 已存在：保留原 title，避免后续轮次用新提问把首条标题改掉。
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        ConversationSession session = new ConversationSession();
        session.setSessionId(sessionId);
        session.setUserId(userId);
        session.setTitle(title);
        session.setCreatedAt(now);
        session.setUpdatedAt(now);
        try {
            save(session);
        } catch (org.springframework.dao.DuplicateKeyException ignored) {
            // 并发首轮下另一个请求已抢先建好同一会话：主键冲突即表示目标已达成，不算失败。
        }
    }
}
