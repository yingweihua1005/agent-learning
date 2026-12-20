package com.ai.agentlearning.service.impl;

import com.ai.agentlearning.memory.MemoryRun;
import com.ai.agentlearning.memory.MemoryStore;
import com.ai.agentlearning.concurrency.SessionLock;
import com.ai.agentlearning.dto.QuestionRequest;
import com.ai.agentlearning.entity.ConversationSession;
import com.ai.agentlearning.entity.Turn;
import com.ai.agentlearning.entity.TurnExecution;
import com.ai.agentlearning.exception.ConversationNotFoundException;
import com.ai.agentlearning.exception.RequestConflictException;
import com.ai.agentlearning.exception.SessionBusyException;
import com.ai.agentlearning.repository.ConversationSessionRepository;
import com.ai.agentlearning.repository.TurnRepository;
import com.ai.agentlearning.service.ExecutionSnapshotFactory;
import com.ai.agentlearning.service.RequestFingerprint;
import com.ai.agentlearning.service.TurnTransactionService;
import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 会话和业务轮次必须一起提交；所有写入统一按会话、轮次的顺序加锁。 */
@Service
public class TurnTransactionServiceImpl implements TurnTransactionService {
    @jakarta.annotation.Resource private MemoryStore memoryStore;
    @Resource
    private ConversationSessionRepository sessions;
    @Resource
    private TurnRepository turns;
    @Resource
    private ExecutionSnapshotFactory snapshots;

    /** 先确认用户有权访问指定会话，避免未经授权的请求占用他人会话锁。 */
    @Override
    public Turn lookup(String userId, QuestionRequest request) {
        String requested = request.sessionId();
        if (requested != null && !sessions.existsByUser(userId, requested)) {
            throw new ConversationNotFoundException("会话不存在");
        }
        Turn row = turns.findByUserAndRequestId(userId, request.requestId());
        if (row != null) {
            validate(row, request);
            if (requested == null && !sessions.existsByUser(userId, row.getSessionId())) {
                throw new ConversationNotFoundException("会话不存在");
            }
        }
        return row;
    }

    static void validate(Turn row, QuestionRequest request) {
        if ("DELETED".equals(row.getStatus())) {
            throw new ConversationNotFoundException("会话已删除");
        }
        int version = RequestFingerprint.version(row.getRequestPayload());
        if ((request.sessionId() != null && !request.sessionId().equals(row.getSessionId()))
                || !RequestFingerprint.hash(request, version).equals(row.getRequestHash())) {
            throw new RequestConflictException("该 requestId 已绑定其他会话或提问，请使用新的 requestId");
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Admission begin(String userId, String sessionId, boolean createSession,
            QuestionRequest request, SessionLock lock) {
        if (createSession) {
            ConversationSession session = new ConversationSession();
            session.setUserId(userId);
            session.setSessionId(sessionId);
            String title = request.question().strip().replaceAll("\\s+", " ");
            session.setTitle(title.codePointCount(0, title.length()) <= 200
                    ? title : title.substring(0, title.offsetByCodePoints(0, 197)) + "...");
            if (!sessions.save(session)) {
                throw new IllegalStateException("无法创建会话");
            }
        } else if (!sessions.lockOwned(userId, sessionId)) {
            throw new ConversationNotFoundException("会话不存在");
        }
        if (!lock.isOwner()) {
            throw new SessionBusyException("会话锁已失效，请重试");
        }
        // 并发首问可能各自锁住不同的候选 UUID。由用户级唯一键仲裁，冲突时回滚整个候选会话。
        Turn row = createSession ? null : turns.findByUserAndRequestId(userId, request.requestId());
        if (row != null) {
            validate(row, request);
            if (!sessionId.equals(row.getSessionId())) {
                throw new RequestConflictException("该请求已绑定其他会话");
            }
            if ("SUCCEEDED".equals(row.getStatus())) {
                return new Admission(TurnExecution.of(row), row.getAnswer());
            }
            if ("LEGACY_BOUND".equals(row.getStatus())) {
                if (!turns.removeLegacy(row.getId())) {
                    throw new SessionBusyException("原请求已被其他实例接管");
                }
                row = null;
            }
        }
        TurnExecution execution = row == null ? insert(userId, sessionId, request) : restart(row);
        if (!sessions.claimTurn(userId, execution) || !lock.isOwner()) {
            throw new SessionBusyException("会话执行权已变化，请重试");
        }
        return new Admission(execution, null);
    }

    private TurnExecution insert(String userId, String sessionId, QuestionRequest request) {
        Turn row = new Turn();
        row.setUserId(userId);
        row.setSessionId(sessionId);
        row.setTurnId(UUID.randomUUID().toString());
        row.setRequestId(request.requestId());
        row.setUserMessage(request.question());
        row.setRequestHash(RequestFingerprint.hash(request, RequestFingerprint.CURRENT));
        row.setRequestPayload(RequestFingerprint.payload(request));
        var snapshot = snapshots.snapshot();
        row.setModelName(snapshot.modelName());
        row.setExecutionConfig(snapshot.config());
        row.setStatus("RUNNING");
        row.setAttemptNo(1);
        LocalDateTime now = LocalDateTime.now();
        row.setAttemptStartedAt(now);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        if (!turns.save(row)) {
            throw new IllegalStateException("无法创建轮次");
        }
        memoryStore.accepted(userId,row.getTurnId());
        return TurnExecution.of(row);
    }

    private TurnExecution restart(Turn row) {
        if (!"FAILED".equals(row.getStatus()) && !"INTERRUPTED".equals(row.getStatus())) {
            throw new SessionBusyException("原请求状态已变化，请重新获取结果");
        }
        if (turns.hasLaterSuccess(row.getSessionId(), row.getId())) {
            throw new RequestConflictException("会话已有后续回答，请作为新问题发送");
        }
        if (!turns.restart(row, snapshots.snapshot())) {
            throw new SessionBusyException("原请求已被其他实例接管");
        }
        return new TurnExecution(row.getSessionId(), row.getTurnId(), row.getAttemptNo() + 1);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void completeTurn(String userId, TurnExecution execution, String answer, SessionLock lock, MemoryRun run) {
        if (!sessions.finishTurn(userId, execution, true) || !lock.isOwner()
                || !turns.finish(execution, "SUCCEEDED", answer, "")) {
            throw new SessionBusyException("本次执行已失去提交资格");
        }
        memoryStore.committed(run);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean abort(String userId, TurnExecution execution, boolean interrupted, String reason) {
        // 已被另一轮接管时，只结束旧执行自身，不能注销新执行者。
        sessions.finishTurn(userId, execution, false);
        return turns.finish(execution, interrupted ? "INTERRUPTED" : "FAILED", null, reason);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void delete(String userId, String sessionId, SessionLock lock) {
        if (!sessions.lockOwned(userId, sessionId)) {
            throw new ConversationNotFoundException("会话不存在");
        }
        memoryStore.deleteSession(userId,sessionId);
        turns.retireKeys(userId, sessionId);
        if (!sessions.deleteByUser(userId, sessionId) || !lock.isOwner()) {
            throw new SessionBusyException("会话状态已变化，请重试");
        }
    }
}
