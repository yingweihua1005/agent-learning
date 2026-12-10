package com.ai.agentlearning.exception;

/** 表示当前用户请求的会话不存在或不属于当前用户。 */
public class ConversationNotFoundException extends RuntimeException {

    /** 创建会话不可访问异常并保留面向调用方的错误说明。 */
    public ConversationNotFoundException(String message) {
        super(message);
    }
}
