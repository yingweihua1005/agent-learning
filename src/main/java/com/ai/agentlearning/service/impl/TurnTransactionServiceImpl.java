package com.ai.agentlearning.service.impl;

import com.ai.agentlearning.concurrency.SessionLock;
import com.ai.agentlearning.entity.ConversationSession;
import com.ai.agentlearning.entity.QuestionBinding;
import com.ai.agentlearning.entity.Turn;
import com.ai.agentlearning.exception.ConversationNotFoundException;
import com.ai.agentlearning.exception.RequestConflictException;
import com.ai.agentlearning.exception.SessionBusyException;
import com.ai.agentlearning.repository.ConversationSessionRepository;
import com.ai.agentlearning.repository.TurnRepository;
import com.ai.agentlearning.service.TurnTransactionService;
import jakarta.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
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
     * 绑定请求键并找回或创建会话。
     *
     * <p>无请求键时按旧客户端处理：无法绑定，续聊只校验归属，首问直接建会话。
     * 有请求键时先写入绑定再用锁定读读回，拿到的一定是「所有实例都认可」的那一份，
     * 因此同键换问题或换会话能在这里被准确识别。
     *
     * @param userId             用户标识
     * @param requestedSessionId 客户端传入的会话标识；首次提问为 null
     * @param requestId          客户端请求键，可为 null
     * @param question           用户本轮提问
     * @return 本次请求生效的会话标识
     * @throws ConversationNotFoundException 续聊时指定的会话不存在
     * @throws RequestConflictException      同键已绑定其他提问或会话
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public String resolveSession(String userId, String requestedSessionId, String requestId, String question) {
        if (requestId == null) {
            // 旧客户端没有请求键，无法绑定也无法找回会话。
            if (requestedSessionId != null) {
                if (!sessionRepository.existsByUser(userId, requestedSessionId)) {
                    throw new ConversationNotFoundException("会话不存在");
                }
                return requestedSessionId;
            }
            String sessionId = UUID.randomUUID().toString();
            insertSession(userId, sessionId, question);
            return sessionId;
        }

        String candidate = requestedSessionId == null ? UUID.randomUUID().toString() : requestedSessionId;
        String hash = questionHash(question);
        if (requestedSessionId != null) {
            if (!sessionRepository.existsByUser(userId, requestedSessionId)) {
                throw new ConversationNotFoundException("会话不存在");
            }
            // 兼容升级前已经写入 turn 的请求键：先核对旧轮次的原问题，
            // 避免用错误的提问为它创建一份永久绑定。
            validateReplayQuestion(
                    turnRepository.findBySessionAndRequestId(requestedSessionId, requestId), question);
        }

        QuestionBinding binding = turnRepository.bindRequest(userId, requestId, candidate, hash);
        if (binding == null) {
            // 写入成功却读不到，说明绑定表与当前事务不在同一个数据源上，属于配置故障。
            throw new IllegalStateException("请求键绑定写入后无法读回");
        }
        // 同键换问题或换会话：这类冲突重试多少次都不会成功，必须让客户端换新键。
        if (!hash.equals(binding.questionHash())
                || requestedSessionId != null && !requestedSessionId.equals(binding.sessionId())) {
            throw new RequestConflictException("该 requestId 已绑定其他会话或提问，请使用新的 requestId");
        }
        // 只有本轮新建的候选会话才需要落库；重试时读回的是既有绑定，不能重复建会话。
        if (requestedSessionId == null && candidate.equals(binding.sessionId())) {
            insertSession(userId, candidate, question);
        }
        return binding.sessionId();
    }

    /**
     * 在一个事务中登记本轮执行者并插入 RUNNING 记录。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @param turnId    服务端生成的轮次标识
     * @param question  用户本轮提问
     * @param requestId 客户端请求键，可为 null
     * @param lock      本轮持有的会话租约
     * @throws ConversationNotFoundException 会话不存在或不属于该用户
     * @throws SessionBusyException          登记执行者后确认已失去租约
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void createRunningTurn(String userId, String sessionId, String turnId,
            String question, String requestId, SessionLock lock) {
        // 登记执行者会锁住会话行；登记之后再确认租约，避免用陈旧租约覆盖别的实例。
        if (!sessionRepository.claimTurn(userId, sessionId, turnId)) {
            throw new ConversationNotFoundException("会话不存在");
        }
        if (!lock.isOwner()) {
            // 等待行锁期间已被另一实例接管：回滚本次登记，不能覆盖那一实例的执行者。
            throw new SessionBusyException("本轮已失去会话锁，请重试");
        }
        if (!turnRepository.insertRunning(userId, sessionId, turnId, question, requestId)) {
            throw new IllegalStateException("创建问答轮次失败");
        }
    }

    /**
     * 在一个事务中校验执行者、提交回答并更新会话活跃时间。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @param turnId    轮次标识
     * @param answer    本轮完整回答
     * @param lock      本轮持有的会话租约
     * @throws SessionBusyException 本轮已失去提交资格，或轮次已被并发收口
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void completeTurn(String userId, String sessionId, String turnId, String answer, SessionLock lock) {
        // 先在会话行校验执行者：影响 0 行说明本轮已被新轮次接管或会话已删除。
        if (!sessionRepository.finishTurn(userId, sessionId, turnId) || !lock.isOwner()) {
            throw new SessionBusyException("本轮已失去提交资格，请重试");
        }
        // 轮次更新带 status = RUNNING 条件，影响 0 行说明已被孤儿回收或并发收口。
        if (!turnRepository.complete(userId, sessionId, turnId, answer)) {
            throw new SessionBusyException("本轮已经收口，无法提交答案");
        }
    }

    /**
     * 插入空会话；首次回复成功后才由提交事务更新其活跃时间。
     *
     * @param userId    用户标识
     * @param sessionId 会话标识
     * @param question  用于生成标题的首个问题
     */
    private void insertSession(String userId, String sessionId, String question) {
        ConversationSession session = new ConversationSession();
        session.setSessionId(sessionId);
        session.setUserId(userId);
        session.setTitle(titleFrom(question));
        if (!sessionRepository.save(session)) {
            // 上抛而不是静默返回：必须让事务回滚，否则会留下一个没有任何绑定的空会话。
            throw new IllegalStateException("创建会话失败");
        }
    }

    /**
     * 老轮次也必须核对原问题；同一个键不能重放与当前问题无关的答案。
     *
     * @param existing 已存在的同键轮次，可为 null
     * @param question 当前请求的提问
     */
    private void validateReplayQuestion(Turn existing, String question) {
        if (existing != null && !question.equals(existing.getUserMessage())) {
            throw new RequestConflictException("该 requestId 已绑定其他提问，请使用新的 requestId");
        }
    }

    /**
     * 比较原始文本的 SHA-256 摘要，绑定表无需再保存一份用户提问正文。
     *
     * @param question 用户本轮提问
     * @return 十六进制摘要
     */
    private static String questionHash(String question) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(question.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("当前 Java 运行环境缺少 SHA-256", exception);
        }
    }

    /** 使用首个问题生成会话标题，并按数据库字段长度截断。 */
    private String titleFrom(String question) {
        String normalized = question.strip().replaceAll("\\s+", " ");
        return normalized.length() <= 200 ? normalized : normalized.substring(0, 197) + "...";
    }
}
