package com.ai.agentlearning.dto;

import java.time.Instant;

/** 用于前端恢复聊天记录的文本消息；turnId 与 attemptNo 标识产生回答的那次执行。 */
public record ConversationMessage(String turnId, Integer attemptNo, String role, String content, Instant createdAt) {
}
