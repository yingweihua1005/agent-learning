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
    /** 同一轮次内的执行版本，与 activeTurnId 同时更新。 */
    private Integer activeAttemptNo;

    /** 供长会话接续的滚动摘要正文。 */
    private String memorySummary;
    /** 摘要已覆盖到的最后一个已完成轮次主键，作为原文恢复与增量摘要的游标。 */
    private long memorySummaryThroughId;

    /** 跨实例共享的连续摘要失败次数，达到阈值后进入冷却。 */
    private int memorySummaryFailures;
    /** 冷却期内不允许再尝试摘要的时刻，null 表示可立即尝试。 */
    private LocalDateTime memorySummaryRetryAt;

    /** 会话创建时间。 */
    private LocalDateTime createdAt;

    /** 最近一次成功回答的更新时间。 */
    private LocalDateTime updatedAt;
}
