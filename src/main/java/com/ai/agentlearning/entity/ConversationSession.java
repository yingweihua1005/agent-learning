package com.ai.agentlearning.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 与 agent_conversation 表对应的持久会话。
 *
 * <p>本分支只用它满足 {@code turn.fk_turn_conversation} 外键：写轮次前会话必须存在。
 * 表里 memory_summary / active_turn_id 等列属于参考分支的滚动摘要与轮次栅栏能力，
 * 本分支不用，不映射为字段。
 */
@Data
@TableName("agent_conversation")
public class ConversationSession {

    /** 会话 UUID；由业务层生成后显式写入，不走数据库自增。 */
    @TableId(value = "session_id", type = IdType.INPUT)
    private String sessionId;

    /** 会话所属用户标识；NOT NULL 且无默认值。 */
    private String userId;

    /** 会话标题；NOT NULL 且无默认值，本分支用首条提问截断生成。 */
    private String title;

    /** 会话创建时间。 */
    private LocalDateTime createdAt;

    /** 最近更新时间。 */
    private LocalDateTime updatedAt;
}
