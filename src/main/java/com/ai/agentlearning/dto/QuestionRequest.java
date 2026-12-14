package com.ai.agentlearning.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 一轮对话的请求体；仅首次提问时可以不传 {@code sessionId}。
 *
 * @param sessionId 会话标识；首次提问不传，由服务端创建
 * @param question  用户本轮提问
 */
public record QuestionRequest(
        @Size(max = 36, message = "sessionId 长度无效") String sessionId,
        @NotBlank(message = "question 不能为空")
        @Size(max = 8000, message = "question 不能超过 8000 个字符") String question) {
}
