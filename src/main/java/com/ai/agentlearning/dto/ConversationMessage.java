package com.ai.agentlearning.dto;

import java.time.Instant;

/** 用于前端恢复聊天记录的文本消息；turnId 标识所属的问答轮次。 */
public record ConversationMessage(String turnId, String role, String content, Instant createdAt) {
}
