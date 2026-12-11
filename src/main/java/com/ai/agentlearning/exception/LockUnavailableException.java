package com.ai.agentlearning.exception;

/**
 * 表示分布式锁所依赖的 Redis 不可用，无法判断会话是否被占用。
 *
 * <p>由 {@code ApiExceptionHandler} 映射为 HTTP 503。语义上是 <b>fail-closed</b>：
 * 拿不到锁就不放行，绝不降级成「无锁继续执行」——无锁降级等于把并发保护悄悄关掉，
 * 比直接失败危险得多。
 */
public class LockUnavailableException extends RuntimeException {

    /** 创建锁不可用异常，并保留底层故障原因供日志排查。 */
    public LockUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
