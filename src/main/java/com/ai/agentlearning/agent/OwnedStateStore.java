package com.ai.agentlearning.agent;

import com.ai.agentlearning.concurrency.SessionLock;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.State;

/** 应用主动恢复与裁剪时，在普通 CAS 上增加会话锁令牌校验。 */
public interface OwnedStateStore extends AgentStateStore {
    long saveOwned(String userId, String sessionId, String stateName, State state,
            long expectedVersion, SessionLock lock);
}
