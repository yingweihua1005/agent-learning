package com.ai.agentlearning.service.impl;

import com.ai.agentlearning.entity.ConversationSession;
import com.ai.agentlearning.exception.ConversationNotFoundException;
import com.ai.agentlearning.repository.ConversationSessionRepository;
import com.ai.agentlearning.repository.TurnRepository;
import com.ai.agentlearning.service.TurnTransactionService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link TurnTransactionService} 的实现，事务边界由本类的方法级注解声明。
 *
 * <p><b>为什么本类必须是独立 bean</b>：{@code @Transactional} 靠 AOP 代理生效，只有跨 bean 调用
 * 才会经过代理。同类内部的 {@code this.xxx()} 调用绕过了代理，注解会静默失效——既不报错也不回滚。
 * 因此调用方必须注入本接口、由代理对象发起调用。
 */
@Service
public class TurnTransactionServiceImpl implements TurnTransactionService {

    /** 会话表数据访问层。 */
    @Resource
    private ConversationSessionRepository sessionRepository;
    /** turn 表数据访问层。 */
    @Resource
    private TurnRepository turnRepository;

    /**
     * 在一个事务中创建新会话（如需要）并插入本轮 RUNNING 记录。
     *
     * @param userId     提问用户标识
     * @param newSession 是否为首次提问（需要新建会话）
     * @param sessionId  会话标识
     * @param turnId     服务端生成的轮次标识
     * @param question   用户本轮提问
     * @param requestId  客户端幂等键，可为 null
     * @throws ConversationNotFoundException 续聊时指定的会话不存在
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void createRunningTurn(String userId, boolean newSession, String sessionId,
            String turnId, String question, String requestId) {
        if (newSession) {
            // 首次提问：先建会话，turn 表通过外键依赖它，所以顺序不能反。
            ConversationSession session = new ConversationSession();
            session.setSessionId(sessionId);
            session.setUserId(userId);
            session.setTitle(titleFrom(question));
            if (!sessionRepository.save(session)) {
                // 上抛而不是静默返回：必须让事务回滚，否则会留下一个没有轮次的空会话。
                throw new IllegalStateException("创建会话失败");
            }
        } else if (!sessionRepository.existsByUser(userId, sessionId)) {
            // 续聊但会话不存在或不属于该用户：抛 404 语义的异常，让事务回滚掉本次插入。
            throw new ConversationNotFoundException("会话不存在");
        }
        if (!turnRepository.insertRunning(userId, sessionId, turnId, question, requestId)) {
            throw new IllegalStateException("创建问答轮次失败");
        }
    }

    /**
     * 在一个事务中把轮次置为 SUCCEEDED 并更新会话活跃时间。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @param turnId    轮次标识
     * @param answer    本轮完整回答
     * @throws ConversationNotFoundException 轮次成功但会话已不存在（并发删除）
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void completeTurn(String userId, String sessionId, String turnId, String answer) {
        if (!turnRepository.complete(userId, sessionId, turnId, answer)) {
            // 更新带 status = RUNNING 条件，影响 0 行说明轮次已不在处理中：
            // 可能已被孤儿回收置为 INTERRUPTED，或已被并发收口。此时绝不能对客户端宣称成功。
            throw new IllegalStateException("找不到处理中轮次，无法提交本轮回复");
        }
        if (!sessionRepository.touch(userId, sessionId)) {
            // 会话在生成期间被删除了：回滚 turn 的 SUCCEEDED，保持数据一致。
            throw new ConversationNotFoundException("会话不存在");
        }
    }

    /** 使用首个问题生成会话标题，并按数据库字段长度截断。 */
    private String titleFrom(String question) {
        String normalized = question.strip().replaceAll("\\s+", " ");
        return normalized.length() <= 200 ? normalized : normalized.substring(0, 197) + "...";
    }
}
