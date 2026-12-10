package com.ai.agentlearning.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/** 与 turn 表对应的一次用户提问及 Agent 回复。 */
@Data
@TableName("turn")
public class Turn {

    /** 数据库自增主键，同时用于历史轮次游标。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 对外使用的轮次 UUID。 */
    private String turnId;

    /** 所属会话 UUID。 */
    private String sessionId;

    /** 提问用户标识。 */
    private String userId;

    /** 用户本轮原始提问。 */
    private String userMessage;

    /** Agent 最终回答；执行失败时为空。 */
    private String answer;

    /** 轮次状态：RUNNING、SUCCEEDED、FAILED 或 INTERRUPTED。 */
    private String status;

    /** 对用户脱敏后的失败原因。 */
    private String errorReason;

    /** 轮次创建时间。 */
    private LocalDateTime createdAt;

    /** 轮次结束时间。 */
    private LocalDateTime finishedAt;

    /** 轮次最近更新时间。 */
    private LocalDateTime updatedAt;
}
