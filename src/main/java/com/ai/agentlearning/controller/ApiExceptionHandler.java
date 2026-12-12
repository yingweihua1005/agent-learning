package com.ai.agentlearning.controller;

import com.ai.agentlearning.exception.ConversationNotFoundException;
import com.ai.agentlearning.exception.LockUnavailableException;
import com.ai.agentlearning.exception.RequestConflictException;
import com.ai.agentlearning.exception.SessionBusyException;
import com.ai.agentlearning.exception.TokenBudgetExceededException;
import io.agentscope.core.state.ConcurrentSessionModificationException;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** 将常见请求校验和会话访问错误转换为稳定的 JSON 响应。 */
@RestControllerAdvice
public class ApiExceptionHandler {

    /** 将请求字段校验错误作为 HTTP 400 返回。 */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> handleValidation(MethodArgumentNotValidException exception) {
        String message = exception.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(error -> error.getDefaultMessage() == null ? "请求参数无效" : error.getDefaultMessage())
                .orElse("请求参数无效");
        return error(HttpStatus.BAD_REQUEST, message);
    }

    /** 将不存在或不属于当前用户的会话作为 HTTP 404 返回。 */
    @ExceptionHandler(ConversationNotFoundException.class)
    public ResponseEntity<Map<String, String>> handleConversationNotFound(
            ConversationNotFoundException exception) {
        return error(HttpStatus.NOT_FOUND, exception.getMessage());
    }

    /**
     * 将「同一会话已有轮次在处理」作为 HTTP 409 返回。
     *
     * <p>409 而不是 503：这是业务上的正常状态冲突，调用方应当等上一条完成后再试，
     * 而不是把它当成服务故障去退避重试。
     *
     * @param exception 会话占用异常
     * @return 409 响应
     */
    @ExceptionHandler(SessionBusyException.class)
    public ResponseEntity<Map<String, Object>> handleSessionBusy(SessionBusyException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("code", "SESSION_BUSY", "message", exception.getMessage(), "retryable", true));
    }

    /**
     * 同键不同提问或会话也返回 409，但客户端不能用当前键重试。
     *
     * <p>与 {@link SessionBusyException} 同为 409，区别在 {@code retryable}：
     * 忙碌可以等上一条结束后用<b>原键</b>重试；本冲突无论等多久、用原键重试多少次
     * 都不会成功，客户端必须换一个新的 requestId。
     *
     * @param exception 请求键冲突异常
     * @return 409 响应，带 {@code retryable = false}
     */
    @ExceptionHandler(RequestConflictException.class)
    public ResponseEntity<Map<String, Object>> handleRequestConflict(RequestConflictException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("code", "REQUEST_CONFLICT", "message", exception.getMessage(), "retryable", false));
    }

    /**
     * 将 AgentScope 乐观锁冲突作为 HTTP 409 返回。
     *
     * <p>这是最后一道防线被触发：会话锁已放行，但两个请求仍重叠读写同一份 AgentState。
     * 能走到这里说明锁租约过期或 Redis 抖动，属于异常事件，需要调用方显式重试。
     *
     * <p>首帧前重建 Redis 状态时也可能遇到版本冲突，此处返回 JSON 409；
     * 首帧发出后的冲突由业务流转成 SSE {@code error} 事件。
     *
     * @param exception AgentScope 抛出的并发修改异常
     * @return 409 响应
     */
    @ExceptionHandler(ConcurrentSessionModificationException.class)
    public ResponseEntity<Map<String, String>> handleConcurrentModification(
            ConcurrentSessionModificationException exception) {
        return error(HttpStatus.CONFLICT, "会话状态已被其他请求修改，请重试");
    }

    /**
     * 将分布式锁不可用作为 HTTP 503 返回。
     *
     * <p>fail-closed 的对外表现：Redis 不可用时拒绝服务，而不是降级成无锁继续执行。
     * 503 告诉调用方这是可恢复的临时故障，可以退避后重试。
     *
     * @param exception 锁不可用异常
     * @return 503 响应
     */
    @ExceptionHandler(LockUnavailableException.class)
    public ResponseEntity<Map<String, String>> handleLockUnavailable(LockUnavailableException exception) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "会话服务暂时不可用，请稍后重试");
    }

    /**
     * 将输入 token 超限作为 HTTP 413（Content Too Large）返回。
     *
     * <p>413 比 400 更精确地表达"请求体过大"；虽然超限通常发生在 SSE 流内的 onReasoning
     * 阶段（此时已经发出 200，走 SSE error 事件），但保留同步阶段的映射——一旦将来把
     * 准入前移到首帧之前，或中间件在冷流订阅前被触发，仍能以正确状态码响应。
     *
     * <p>超限是确定性的（同一输入必然再次超限），因此不带 retryable 提示，调用方应精简输入。
     *
     * @param exception token 预算超限异常
     * @return 413 响应
     */
    @ExceptionHandler(TokenBudgetExceededException.class)
    public ResponseEntity<Map<String, String>> handleTokenBudgetExceeded(
            TokenBudgetExceededException exception) {
        return error(HttpStatus.PAYLOAD_TOO_LARGE, exception.getMessage());
    }

    /** 将 UUID 或分页参数格式错误作为 HTTP 400 返回。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> handleInvalidArgument(IllegalArgumentException exception) {
        return error(HttpStatus.BAD_REQUEST, exception.getMessage() == null ? "请求参数无效" : exception.getMessage());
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
