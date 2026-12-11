package com.ai.agentlearning.service;

import com.ai.agentlearning.dto.ConversationSessionsResponse;
import com.ai.agentlearning.dto.QuestionRequest;
import com.ai.agentlearning.dto.SessionHistoryResponse;
import com.ai.agentlearning.dto.StreamSession;

/** 对话业务服务接口；Controller 只依赖该接口，不直接访问 Agent 或数据库。 */
public interface ConversationService {

    /**
     * 以流式方式执行一轮问答。
     *
     * <p>返回的 {@link StreamSession} 已经包含确定的 sessionId：会话创建、RUNNING 轮次落库、
     * 短期状态恢复都在返回前同步完成，因此这些步骤的失败会以 HTTP 错误码返回，而不是
     * 混在已经发出 200 响应头的 SSE 流里。
     *
     * @param request 提问请求；首次提问可不传 sessionId
     * @return 已确定的会话标识与本轮事件流；事件流被订阅后才会发起模型调用
     */
    StreamSession askStream(QuestionRequest request);

    /** 查询用户最近的会话列表。 */
    ConversationSessionsResponse listSessions(int limit);

    /** 按轮次游标分页读取指定会话的历史消息。 */
    SessionHistoryResponse getHistory(String sessionId, Long beforeTurnId, int limit);

    /** 删除指定会话及其关联数据。 */
    void deleteSession(String sessionId);
}
