package com.example.agentlearning.memory;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 与 conversation_turn 表对应的一次问答轮次。
 *
 * <p>只保留短期记忆冷恢复需要的字段：会话标识、原始提问、最终答复、状态与时间。
 * status=SUCCEEDED 的轮次才是可恢复的事实源。
 */
@Data
@TableName("conversation_turn")
public class ConversationTurn {

    /** 数据库自增主键，同时作为恢复窗口的游标。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 轮次对外 UUID。 */
    private String turnId;
    /** 所属会话 UUID。 */
    private String sessionId;
    /** 用户原始提问。 */
    private String userMessage;
    /** 最终答复；未成功时为空。 */
    private String answer;
    /** 轮次状态：RUNNING / SUCCEEDED / FAILED / INTERRUPTED。 */
    private String status;
    /** 创建时间。 */
    private LocalDateTime createdAt;
    /** 结束时间。 */
    private LocalDateTime finishedAt;
}
