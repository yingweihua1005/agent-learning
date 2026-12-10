package com.ai.agentlearning.dto;

import java.util.List;

/** 当前用户最近会话列表的查询结果。 */
public record ConversationSessionsResponse(List<ConversationSessionSummary> sessions) {
}
