package com.ai.agentlearning.service;

import com.ai.agentlearning.dto.AnswerResponse;
import com.ai.agentlearning.dto.ConversationSessionsResponse;
import com.ai.agentlearning.dto.QuestionRequest;
import com.ai.agentlearning.dto.SessionHistoryResponse;

/** 对话业务服务接口；Controller 只依赖该接口，不直接访问 Agent 或数据库。 */
public interface ConversationService {

    /** 执行一轮问答；首次请求未传会话 ID 时创建会话。 */
    AnswerResponse ask(QuestionRequest request);

    /** 查询用户最近的会话列表。 */
    ConversationSessionsResponse listSessions(int limit);

    /** 按轮次游标分页读取指定会话的历史消息。 */
    SessionHistoryResponse getHistory(String sessionId, Long beforeTurnId, int limit);

    /** 删除指定会话及其关联数据。 */
    void deleteSession(String sessionId);
}
