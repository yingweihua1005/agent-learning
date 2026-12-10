package com.ai.agentlearning.dto;

import java.time.Instant;

/** 前端会话列表展示所需的会话摘要。 */
public record ConversationSessionSummary(
        String sessionId,
        String title,
        Instant createdAt,
        Instant updatedAt) {
}
