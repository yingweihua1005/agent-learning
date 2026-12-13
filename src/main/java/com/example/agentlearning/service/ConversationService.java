package com.example.agentlearning.service;

import io.agentscope.core.event.AgentEvent;
import reactor.core.publisher.Flux;

/**
 * 会话问答服务：把一次提问翻译成 AgentScope 事件流，并在成功收口时落库已完成轮次。
 */
public interface ConversationService {

    /** 固定用户标识：本分支为单租户讲解，用它隔离 Redis 键空间的 userId 段。 */
    String FIXED_USER_ID = "agent-learning-user";

    /**
     * 发起一次流式问答。
     *
     * <p>返回的事件流中，成功轮次会在 AgentResultEvent 到来时落库，作为冷启动恢复的事实源。
     *
     * @param sessionId 会话标识，同一会话复用同一 ID 共享短期记忆
     * @param question  本轮提问
     * @return AgentScope 原始事件流
     */
    Flux<AgentEvent> stream(String sessionId, String question);
}
