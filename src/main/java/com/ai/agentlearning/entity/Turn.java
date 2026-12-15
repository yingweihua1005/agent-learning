package com.ai.agentlearning.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 与 turn 表对应的一次问答轮次。
 *
 * <p>本表是短期记忆的<b>事实源</b>：只声明冷恢复与长期记忆授权真正用到的列。
 * turn 表还有 request_id、error_reason、request_hash、request_payload、model_name、
 * execution_config、attempt_started_at 等列属于参考分支的幂等与执行快照能力，本分支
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

    /**
     * 执行版本号；本分支一轮只执行一次，固定写 1。
     *
     * <p>该列不参与本分支的幂等与接管逻辑，保留映射只是为了让 MyBatis-Plus 生成的
     * INSERT 显式带上它——长期记忆的授权复核 SQL 按
     * {@code turn_id + attempt_no + memory_epoch} 定位唯一一次执行，
     * 依赖数据库默认值虽然也能得到 1，但显式写入能让「本轮用的哪个执行版本」在代码里可见。
     */
    private Integer attemptNo;

    /**
     * 本轮所属的记忆世代；记忆未开启时为空，本轮不参与长期记忆。
     *
     * <p>由 {@code MemoryStore.accepted} 在轮次创建后从 {@code agent_memory_settings.epoch} 抄过来，
     * 召回、提交候选、蒸馏三处都靠它判断「这一轮是否属于当前记忆世代」。
     * 用户关掉再打开记忆会让 epoch 递增，旧轮次因此不会被继续蒸馏。
     */
    private Long memoryEpoch;

    /**
     * 本轮开始时用户记忆的数据版本；蒸馏写入新事实后该值会变。
     *
     * <p>与 {@link #memoryEpoch} 的区别：epoch 判断「授权是否还成立」，revision 判断
     * 「基于旧版本准备的内容是否已过期」。两者分别由
     * {@code MemoryRecall.valid} 与 {@code MemoryStore.apply} 校验。
     */
    private Long memoryRevision;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 结束时间。 */
    private LocalDateTime finishedAt;
}
