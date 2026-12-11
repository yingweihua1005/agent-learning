package com.ai.agentlearning.repository;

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
                .eq(ConversationSession::getUserId, userId)
                .orderByDesc(ConversationSession::getUpdatedAt)
                .orderByDesc(ConversationSession::getSessionId)
                .last("LIMIT " + limit));
    }

    /** 更新会话最近活跃时间。 */
    public boolean touch(String userId, String sessionId) {
        LocalDateTime now = LocalDateTime.now();
        return sessionMapper.update(null, new LambdaUpdateWrapper<ConversationSession>()
                .eq(ConversationSession::getUserId, userId)
                .eq(ConversationSession::getSessionId, sessionId)
                .set(ConversationSession::getUpdatedAt, now)) == 1;
    }

    /** 删除指定用户拥有的会话；数据库外键负责级联删除 turn 记录。 */
    public boolean deleteByUser(String userId, String sessionId) {
        return sessionMapper.delete(new LambdaQueryWrapper<ConversationSession>()
                .eq(ConversationSession::getUserId, userId)
                .eq(ConversationSession::getSessionId, sessionId)) == 1;
    }
}
