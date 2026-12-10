package com.ai.agentlearning.dto;

import java.util.List;

/** 单个会话中已持久化的对话消息。 */
public record SessionHistoryResponse(
        String sessionId,
        List<ConversationMessage> messages,
        Long nextBeforeTurnId) {
}
