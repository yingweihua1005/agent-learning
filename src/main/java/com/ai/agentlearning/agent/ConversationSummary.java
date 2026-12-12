package com.ai.agentlearning.agent;

import java.time.LocalDateTime;

/** 可恢复的会话滚动摘要。游标使用按会话内时间顺序增长的数据库轮次主键。 */
public record ConversationSummary(String text, long throughTurnId, int failures, LocalDateTime retryAt) {

    public static final ConversationSummary EMPTY = new ConversationSummary(null, 0, 0, null);
}
