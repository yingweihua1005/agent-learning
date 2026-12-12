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

    /** 同一用户下一次提问的幂等键，重试不释放。旧客户端可为空。 */
    private String requestId;
    /** 按请求快照版本计算的业务摘要。 */
    private String requestHash;
    /** JSON 格式的扩展参数和版本，原文存于 userMessage。 */
    private String requestPayload;
    /** 最近一次执行的模型及非敏感配置。 */
    private String modelName;
    private String executionConfig;
    /** 执行版本和本次执行开始时间。 */
    private Integer attemptNo;
    private LocalDateTime attemptStartedAt;

    /** 所属会话 UUID。 */
    private String sessionId;

    /** 提问用户标识。 */
    private String userId;

    /** 用户本轮原始提问。 */
    private String userMessage;

    /** Agent 最终回答；执行失败时为空。 */
    private String answer;

    /** 轮次状态：RUNNING、SUCCEEDED、FAILED 或 INTERRUPTED。非业务保留键为 LEGACY_BOUND、DELETED。 */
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
