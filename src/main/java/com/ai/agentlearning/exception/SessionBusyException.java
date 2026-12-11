package com.ai.agentlearning.exception;

/**
 * 表示同一会话当前已有另一轮问答在处理，本次请求被拒绝。
 *
 * <p>由 {@code ApiExceptionHandler} 映射为 HTTP 409。抛出它意味着「冲突在正常路径上被拦住了」，
 * 而不是等到状态写坏之后才发现。
 */
public class SessionBusyException extends RuntimeException {

    /** 创建会话占用异常并保留面向调用方的错误说明。 */
    public SessionBusyException(String message) {
        super(message);
    }
}
