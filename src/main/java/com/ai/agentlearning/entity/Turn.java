package com.ai.agentlearning.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 与 turn 表对应的一次问答轮次。
 *
 * <p>本表是短期记忆的<b>事实源</b>：只声明冷恢复真正用到的列。turn 表还有 request_id、
 * error_reason、attempt_no、request_hash 等列属于参考分支的幂等与执行版本能力，本分支
 * 不用，因此不映射为字段——MyBatis-Plus 只按实体字段生成 SQL，不会触碰未映射的列。
 *
 * <p>{@code status = SUCCEEDED} 的轮次才是可恢复的事实源。
 */
@Data
@TableName("turn")
public class Turn {

    /** 数据库自增主键，同时作为恢复窗口的游标。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 轮次对外 UUID；turn 表有 {@code uk_turn_id} 唯一索引，CHECK 约束要求非空。 */
    private String turnId;

    /** 所属会话 UUID；受 {@code fk_turn_conversation} 外键约束，会话必须先存在。 */
    private String sessionId;

    /**
     * 提问用户标识；turn 表该列为 NOT NULL 且无默认值，写入时必须显式给值。
     * 它同时与 sessionId 共同决定 Redis 里 AgentState 的键空间，两者必须用同一个值。
     */
    private String userId;

    /** 用户本轮原始提问。 */
    private String userMessage;

    /** 最终答复；未成功时为空。 */
    private String answer;

    /** 轮次状态：RUNNING / SUCCEEDED / FAILED / INTERRUPTED（受 chk_turn_record 约束）。 */
    private String status;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 结束时间。 */
    private LocalDateTime finishedAt;
}
