package com.ai.agentlearning.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/** 与 agent_conversation 表对应的持久会话实体。 */
@Data
@TableName("agent_conversation")
public class ConversationSession {

    /** 会话 UUID。 */
    @TableId(value = "session_id", type = IdType.INPUT)
    private String sessionId;

    /** 会话所属用户标识。 */
    private String userId;

    /** 首条提问生成的会话标题。 */
    private String title;

    /** 当前允许提交最终回答的轮次；由轮次创建事务设置，成功提交时清除。 */
    private String activeTurnId;

    /** 供长会话接续的摘要以及摘要覆盖的最后一个已完成轮次。 */
    private String memorySummary;
    private long memorySummaryThroughId;

    /** 跨实例共享的连续失败次数与下次允许尝试的时刻。 */
    private int memorySummaryFailures;
    private LocalDateTime memorySummaryRetryAt;

    /** 会话创建时间。 */
    private LocalDateTime createdAt;

    /** 最近一次成功回答的更新时间。 */
    private LocalDateTime updatedAt;
}
