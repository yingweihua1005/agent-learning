package com.ai.agentlearning.service;

import com.ai.agentlearning.memory.MemoryRun;
import com.ai.agentlearning.concurrency.SessionLock;
import com.ai.agentlearning.dto.QuestionRequest;
import com.ai.agentlearning.entity.Turn;
import com.ai.agentlearning.entity.TurnExecution;

/** 会话与轮次的事务边界。模型调用在事务之外执行。 */
public interface TurnTransactionService {
    Turn lookup(String userId, QuestionRequest request);
    /** 事务内若发现先前实例已经完成，直接返回答案，调用方释放租约。 */
    record Admission(TurnExecution execution, String answer) {
        public Admission {
            if ((execution == null) == (answer == null)) {
                throw new IllegalArgumentException("只能选择新执行或已完成答案");
            }
        }
    }

    Admission begin(String userId, String sessionId, boolean createSession, QuestionRequest request, SessionLock lock);
    void completeTurn(String userId, TurnExecution execution, String answer, SessionLock lock, MemoryRun run);
    boolean abort(String userId, TurnExecution execution, boolean interrupted, String reason);
    void delete(String userId, String sessionId, SessionLock lock);
}
