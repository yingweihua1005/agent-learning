package com.ai.agentlearning.controller;

import com.ai.agentlearning.exception.InputTokenBudgetExceededException;
import com.ai.agentlearning.exception.RequestConflictException;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** 将常见请求校验和生成错误转换为稳定的 JSON 响应。 */
@RestControllerAdvice
public class ApiExceptionHandler {

    /**
     * 将请求字段校验错误作为 HTTP 400 返回。
     *
     * @param exception 字段校验异常
     * @return 400 响应
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> handleValidation(MethodArgumentNotValidException exception) {
        String message = exception.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(error -> error.getDefaultMessage() == null ? "请求参数无效" : error.getDefaultMessage())
                .orElse("请求参数无效");
        return error(HttpStatus.BAD_REQUEST, message);
    }

    /**
     * 将 UUID 或参数格式错误作为 HTTP 400 返回。
     *
     * @param exception 参数异常
     * @return 400 响应
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> handleInvalidArgument(IllegalArgumentException exception) {
        return error(HttpStatus.BAD_REQUEST, exception.getMessage() == null ? "请求参数无效" : exception.getMessage());
    }

    /**
     * 将记忆版本冲突作为 HTTP 409 返回。
     *
     * <p>长期记忆管理面用 {@code revision} 做乐观锁：用户看到的界面版本与当前不一致时，
     * 继续提交会覆盖别人（或后台蒸馏）刚写入的新数据。返回 409 让前端刷新后重新确认，
     * 而不是静默丢弃或静默覆盖。
     *
     * @param exception 记忆版本冲突异常
     * @return 409 响应
     */
    @ExceptionHandler(RequestConflictException.class)
    public ResponseEntity<Map<String, String>> handleConflict(RequestConflictException exception) {
        return error(HttpStatus.CONFLICT, exception.getMessage());
    }

    /**
     * 将输入 token 超限作为 HTTP 413（Content Too Large）返回。
     *
     * <p>413 比 400 更精确地表达「请求体过大」。超限通常发生在 SSE 流内的 onReasoning 阶段
     * （此时已经发出 200，走 SSE error 事件），这里保留同步阶段的映射——非流式接口
     * {@code /api/ask} 会经过本处理器，客户端能拿到正确状态码。
     *
     * <p>超限是确定性的（同一输入必然再次超限），因此不带 retryable 提示，调用方应精简输入。
     *
     * @param exception token 预算超限异常
     * @return 413 响应
     */
    @ExceptionHandler(InputTokenBudgetExceededException.class)
    public ResponseEntity<Map<String, String>> handleTokenBudgetExceeded(
            InputTokenBudgetExceededException exception) {
        return error(HttpStatus.PAYLOAD_TOO_LARGE, exception.getMessage());
    }

    /**
     * 将模型生成失败作为 HTTP 500 返回。
     *
     * <p>只回业务层已脱敏的文案：原始异常可能含模型服务地址或密钥片段，
     * 不能直接透给客户端。
     *
     * @param exception 生成阶段异常
     * @return 500 响应
     */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> handleGenerationFailure(IllegalStateException exception) {
        return error(HttpStatus.INTERNAL_SERVER_ERROR,
                exception.getMessage() == null ? "生成失败，请稍后重试" : exception.getMessage());
    }

    /**
     * 显式声明 JSON。SSE 的异步分派可能已选中 text/event-stream 但尚未提交首帧，
     * 此时仍需返回 JSON，否则客户端会拿到一个解析不了的错误体。
     *
     * @param status  HTTP 状态码
     * @param message 面向用户的脱敏文案
     * @return JSON 错误响应
     */
    private ResponseEntity<Map<String, String>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("message", message));
    }
}
