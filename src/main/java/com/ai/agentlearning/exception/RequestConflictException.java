package com.ai.agentlearning.exception;

/**
 * 请求键已绑定其他会话或提问；重复发送当前请求不会解决冲突。
 *
 * <p>与 {@link SessionBusyException} 的区别：后者是「同一会话有轮次在处理」，
 * 稍后用<b>原键</b>重试即可；本异常是「这个键已经属于别的问题或会话」，
 * 无论等多久、用原键重试多少次都不会成功，客户端必须换一个新的 requestId。
 * 因此 {@code ApiExceptionHandler} 对它返回 409 且带 {@code retryable = false}。
 */
public class RequestConflictException extends RuntimeException {

    /** 保留可直接返回给客户端的冲突说明。 */
    public RequestConflictException(String message) {
        super(message);
    }
}
