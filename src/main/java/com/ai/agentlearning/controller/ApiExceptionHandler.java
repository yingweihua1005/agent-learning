package com.ai.agentlearning.controller;

import com.ai.agentlearning.exception.ConversationNotFoundException;
import com.ai.agentlearning.exception.LockUnavailableException;
import com.ai.agentlearning.exception.SessionBusyException;
import io.agentscope.core.state.ConcurrentSessionModificationException;
import java.util.Map;
import org.springframework.http.HttpStatus;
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
        return ResponseEntity.badRequest().body(Map.of("message", message));
    }

    /** 将不存在或不属于当前用户的会话作为 HTTP 404 返回。 */
    @ExceptionHandler(ConversationNotFoundException.class)
    public ResponseEntity<Map<String, String>> handleConversationNotFound(
            ConversationNotFoundException exception) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("message", exception.getMessage()));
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
    public ResponseEntity<Map<String, String>> handleSessionBusy(SessionBusyException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("message", exception.getMessage()));
    }

    /**
     * 将 AgentScope 乐观锁冲突作为 HTTP 409 返回。
     *
     * <p>这是最后一道防线被触发：会话锁已放行，但两个请求仍重叠读写同一份 AgentState。
     * 能走到这里说明锁租约过期或 Redis 抖动，属于异常事件，需要调用方显式重试。
     *
     * <p><b>实际触发范围</b>：乐观锁冲突发生在 AgentScope 写回状态时，此时 SSE 响应头已发出，
     * 因此问答链路上它会被 {@code ConversationServiceImpl} 的 {@code onErrorResume} 接住并转成
     * 流内 {@code error} 事件，不会走到本方法。本方法只为将来新增的非流式同步入口预留。
     *
     * @param exception AgentScope 抛出的并发修改异常
     * @return 409 响应
     */
    @ExceptionHandler(ConcurrentSessionModificationException.class)
    public ResponseEntity<Map<String, String>> handleConcurrentModification(
            ConcurrentSessionModificationException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("message", "会话状态已被其他请求修改，请重试"));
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
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("message", "会话服务暂时不可用，请稍后重试"));
    }

    /** 将 UUID 或分页参数格式错误作为 HTTP 400 返回。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> handleInvalidArgument(IllegalArgumentException exception) {
        return ResponseEntity.badRequest().body(Map.of("message", exception.getMessage()));
    }
}
