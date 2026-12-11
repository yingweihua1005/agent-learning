package com.ai.agentlearning.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 一轮对话的请求体；仅首次提问时可以不传 {@code sessionId}。
 *
 * @param sessionId 会话标识；首次提问不传，由服务端创建
 * @param question  用户本轮提问
 * @param requestId 客户端幂等键；同一 session 内重复提交相同取值时服务端只执行一次
 */
public record QuestionRequest(
        @Size(max = 36, message = "sessionId 长度无效") String sessionId,
        @NotBlank(message = "question 不能为空")
        @Size(max = 8000, message = "question 不能超过 8000 个字符") String question,
        // 幂等键会被拼进唯一索引与日志，限制为字母数字、连字符、下划线，避免控制字符污染日志与 SQL 语义。
        @Size(max = 64, message = "requestId 长度无效")
        @Pattern(regexp = "^[A-Za-z0-9_-]{1,64}$", message = "requestId 只能包含字母、数字、连字符和下划线")
        String requestId) {
}
