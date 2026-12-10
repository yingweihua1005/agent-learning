package com.ai.agentlearning.dto;

/** 成功响应，包含回答内容和后续轮次需要复用的会话 ID。 */
public record AnswerResponse(String sessionId, String answer) {
}
