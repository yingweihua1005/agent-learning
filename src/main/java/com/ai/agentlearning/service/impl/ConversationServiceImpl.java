package com.ai.agentlearning.service.impl;

import com.ai.agentlearning.agent.AgentContextMessage;
import com.ai.agentlearning.agent.AgentRuntime;
import com.ai.agentlearning.config.MemoryProperties;
import com.ai.agentlearning.dto.AnswerResponse;
import com.ai.agentlearning.dto.ConversationMessage;
import com.ai.agentlearning.dto.ConversationSessionSummary;
import com.ai.agentlearning.dto.ConversationSessionsResponse;
import com.ai.agentlearning.dto.QuestionRequest;
import com.ai.agentlearning.dto.SessionHistoryResponse;
import com.ai.agentlearning.entity.ConversationSession;
import com.ai.agentlearning.entity.Turn;
import com.ai.agentlearning.exception.ConversationNotFoundException;
import com.ai.agentlearning.repository.ConversationSessionRepository;
import com.ai.agentlearning.repository.TurnRepository;
import com.ai.agentlearning.service.ConversationService;
import io.agentscope.core.message.Msg;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 编排会话、turn 持久化和 AgentScope 调用的对话业务实现。 */
@Service
public class ConversationServiceImpl implements ConversationService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConversationServiceImpl.class);

    /** 暂时固定的单用户标识；接入鉴权后应替换为可信的登录用户 ID。 */
    private static final String FIXED_USER_ID = "agent-learning-user";
    /** 单页会话列表最大条数。 */
    private static final int MAX_SESSION_PAGE_SIZE = 100;
    /** 单页问答轮次最大条数。 */
    private static final int MAX_TURN_PAGE_SIZE = 100;

    /** 执行 Agent 调用及短期状态恢复、裁剪和删除。 */
    private final AgentRuntime agentRuntime;
    /** 会话表数据访问层。 */
    private final ConversationSessionRepository sessionRepository;
    /** turn 表数据访问层。 */
    private final TurnRepository turnRepository;
    /** 短期记忆上下文消息数量配置。 */
    private final MemoryProperties memoryProperties;
    /** 用于确保跨 Repository 的多表写入处于同一个数据库事务。 */
    private final TransactionTemplate transactionTemplate;

    /** 使用构造器注入业务实现所需的 Agent、Repository 和事务管理器。 */
    public ConversationServiceImpl(
            AgentRuntime agentRuntime,
            ConversationSessionRepository sessionRepository,
            TurnRepository turnRepository,
            MemoryProperties memoryProperties,
            PlatformTransactionManager transactionManager) {
        this.agentRuntime = agentRuntime;
        this.sessionRepository = sessionRepository;
        this.turnRepository = turnRepository;
        this.memoryProperties = memoryProperties;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /** 执行一轮问答；模型调用前创建 RUNNING 轮次，成功后在同一行保存回答。 */
    @Override
    public AnswerResponse ask(QuestionRequest request) {
        String sessionId = normalizeSessionId(request.sessionId());
        boolean newSession = sessionId == null;
        if (newSession) {
            sessionId = UUID.randomUUID().toString();
        }
        String turnId = UUID.randomUUID().toString();
        //创建新会话（如有需要）和本轮 RUNNING 记录保存到会话表中
        createRunningTurn(newSession, sessionId, turnId, request.question());

        Msg reply;
        try {
            // Redis 中没有短期状态时，使用数据库读取的完整轮次恢复 AgentState
            agentRuntime.restoreStateIfMissing(
                    FIXED_USER_ID, sessionId, loadRecentAgentContext(sessionId));
            // 调用模型生成回答
            reply = agentRuntime.call(FIXED_USER_ID, sessionId, request.question());
            if (reply == null || reply.getTextContent() == null || reply.getTextContent().isBlank()) {
                throw new IllegalStateException("模型没有返回文本回答");
            }
        } catch (RuntimeException exception) {
            markTurnFailed(sessionId, turnId);
            clearAgentState(sessionId);
            throw exception;
        }

        try {
            // 更新轮次为 COMPLETED 状态并保存回答到表中
            completeTurn(sessionId, turnId, reply.getTextContent());
        } catch (RuntimeException exception) {
            markTurnFailed(sessionId, turnId);
            clearAgentState(sessionId);
            throw exception;
        }

        try {
            agentRuntime.compactHistory(FIXED_USER_ID, sessionId);
        } catch (RuntimeException exception) {
            // 数据库已保存完整轮次；Redis 压缩失败时清除缓存，下轮从 MySQL 恢复即可。
            LOGGER.warn("Redis 短期状态压缩失败，会在下次请求时从 MySQL 恢复，sessionId={}", sessionId, exception);
            clearAgentState(sessionId);
        }
        return new AnswerResponse(sessionId, reply.getTextContent());
    }

    /** 查询当前用户最近会话，并限制调用方传入的页大小。 */
    @Override
    public ConversationSessionsResponse listSessions(int requestedLimit) {
        int limit = Math.max(1, Math.min(requestedLimit, MAX_SESSION_PAGE_SIZE));
        List<ConversationSessionSummary> sessions = sessionRepository
                .findRecentByUser(FIXED_USER_ID, limit)
                .stream()
                .map(session -> new ConversationSessionSummary(
                        session.getSessionId(),
                        session.getTitle(),
                        toInstant(session.getCreatedAt()),
                        toInstant(session.getUpdatedAt())))
                .toList();
        return new ConversationSessionsResponse(sessions);
    }

    /** 按问答轮次读取历史，并将每行展开为前端兼容的用户和助手消息。 */
    @Override
    public SessionHistoryResponse getHistory(String sessionId, Long beforeTurnId, int requestedLimit) {
        if (!sessionRepository.existsByUser(FIXED_USER_ID, sessionId)) {
            throw new ConversationNotFoundException("会话不存在");
        }
        int limit = Math.max(1, Math.min(requestedLimit, MAX_TURN_PAGE_SIZE));
        List<Turn> newestFirst = turnRepository.findHistoryPage(sessionId, beforeTurnId, limit + 1);
        boolean hasOlderTurns = newestFirst.size() > limit;
        if (hasOlderTurns) {
            newestFirst.remove(newestFirst.size() - 1);
        }
        Long nextBeforeTurnId = hasOlderTurns && !newestFirst.isEmpty()
                ? newestFirst.get(newestFirst.size() - 1).getId()
                : null;
        Collections.reverse(newestFirst);

        List<ConversationMessage> messages = new ArrayList<>(newestFirst.size() * 2);
        for (Turn turn : newestFirst) {
            messages.add(new ConversationMessage(
                    turn.getTurnId(), "user", turn.getUserMessage(), toInstant(turn.getCreatedAt())));
            messages.add(new ConversationMessage(
                    turn.getTurnId(), "assistant", turn.getAnswer(), toInstant(turn.getFinishedAt())));
        }
        return new SessionHistoryResponse(sessionId, messages, nextBeforeTurnId);
    }

    /** 删除指定用户的会话和数据库轮次，并清理 Redis 中的短期 AgentState。 */
    @Override
    public void deleteSession(String sessionId) {
        if (!sessionRepository.existsByUser(FIXED_USER_ID, sessionId)) {
            throw new ConversationNotFoundException("会话不存在");
        }
        sessionRepository.deleteByUser(FIXED_USER_ID, sessionId);
        clearAgentState(sessionId);
    }

    /** 在一个数据库事务中创建新会话（如有需要）和本轮 RUNNING 记录。 */
    private void createRunningTurn(boolean newSession, String sessionId, String turnId, String question) {
        transactionTemplate.executeWithoutResult(status -> {
            if (newSession) {
                ConversationSession session = new ConversationSession();
                session.setSessionId(sessionId);
                session.setUserId(FIXED_USER_ID);
                session.setTitle(titleFrom(question));
                if (!sessionRepository.save(session)) {
                    throw new IllegalStateException("创建会话失败");
                }
            } else if (!sessionRepository.existsByUser(FIXED_USER_ID, sessionId)) {
                throw new ConversationNotFoundException("会话不存在");
            }
            if (!turnRepository.insertRunning(FIXED_USER_ID, sessionId, turnId, question)) {
                throw new IllegalStateException("创建问答轮次失败");
            }
        });
    }

    /** 在同一数据库事务中提交最终回答并更新会话活跃时间。 */
    private void completeTurn(String sessionId, String turnId, String answer) {
        transactionTemplate.executeWithoutResult(status -> {
            if (!turnRepository.complete(FIXED_USER_ID, sessionId, turnId, answer)) {
                throw new IllegalStateException("找不到处理中轮次，无法提交本轮回复");
            }
            if (!sessionRepository.touch(FIXED_USER_ID, sessionId)) {
                throw new ConversationNotFoundException("会话不存在");
            }
        });
    }

    /** 读取最近已完成轮次并转换为 AgentScope 所需的用户、助手上下文消息。 */
    private List<AgentContextMessage> loadRecentAgentContext(String sessionId) {
        int maxTurns = Math.max(1, memoryProperties.maxHistoryMessages() / 2);
        List<Turn> newestFirst = turnRepository.findRecentSucceeded(sessionId, maxTurns);
        Collections.reverse(newestFirst);
        List<AgentContextMessage> messages = new ArrayList<>(newestFirst.size() * 2);
        for (Turn turn : newestFirst) {
            messages.add(new AgentContextMessage("USER", turn.getUserMessage()));
            messages.add(new AgentContextMessage("ASSISTANT", turn.getAnswer()));
        }
        return messages;
    }

    /** 将模型调用失败的轮次置为 FAILED；更新失败不覆盖最初的模型异常。 */
    private void markTurnFailed(String sessionId, String turnId) {
        try {
            turnRepository.fail(sessionId, turnId, "模型调用失败");
        } catch (RuntimeException exception) {
            LOGGER.warn("更新失败轮次状态失败，sessionId={}, turnId={}", sessionId, turnId, exception);
        }
    }

    /** 清除 AgentState；Redis 暂时不可用时保留原业务异常。 */
    private void clearAgentState(String sessionId) {
        try {
            agentRuntime.clearState(FIXED_USER_ID, sessionId);
        } catch (RuntimeException exception) {
            LOGGER.warn("清除 Redis 短期状态失败，sessionId={}", sessionId, exception);
        }
    }

    /** 使用首个问题生成会话标题，并按数据库字段长度截断。 */
    private String titleFrom(String question) {
        String normalized = question.strip().replaceAll("\\s+", " ");
        return normalized.length() <= 200 ? normalized : normalized.substring(0, 197) + "...";
    }

    /** 将可选的会话 ID 标准化；首次提问时允许不传 ID。 */
    private String normalizeSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        return requireUuid(sessionId);
    }

    /** 校验会话标识格式，并转换为标准 UUID 字符串。 */
    private String requireUuid(String sessionId) {
        try {
            return UUID.fromString(sessionId).toString();
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("sessionId 格式无效");
        }
    }

    /** 按应用时区将数据库本地时间转换为 API 使用的时间戳。 */
    private java.time.Instant toInstant(LocalDateTime time) {
        return time == null ? null : time.atZone(ZoneId.systemDefault()).toInstant();
    }
}
