package com.ai.agentlearning.dto;

/**
 * 非流式问答的响应体。
 *
 * @param sessionId 本轮会话标识；后续提问带上它才能续上同一份短期记忆
 * @param answer    模型完整回答
 */
public record AnswerResponse(String sessionId, String answer) {
}
