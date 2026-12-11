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

    /**
     * 客户端提供的幂等键；同一 session 内相同取值的有效轮次只能有一条。
     *
     * <p>与 {@link #turnId} 的区别：{@code turnId} 由服务端每轮重新生成，客户端重试时会变；
     * {@code requestId} 由客户端为「一次用户意图」生成，重试时不变。未提供时为 null，
     * 此时该轮次没有幂等保护。
     */
    private String requestId;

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
