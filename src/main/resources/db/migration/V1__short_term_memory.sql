-- 会话内短期记忆的事实源：已完成轮次。
-- Redis 的 AgentState（含摘要消息与最近原文）是热状态，可能被驱逐；本表保存每一轮真实的
-- user_message / answer，冷启动恢复中间件在热状态缺失时从本表重建上下文。
CREATE TABLE IF NOT EXISTS conversation_turn (
    id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键',
    turn_id       VARCHAR(64)  NOT NULL                COMMENT '轮次对外 UUID',
    session_id    VARCHAR(64)  NOT NULL                COMMENT '所属会话 UUID',
    user_message  TEXT         NOT NULL                COMMENT '用户原始提问',
    answer        TEXT         NULL                    COMMENT '最终答复；失败/进行中为空',
    status        VARCHAR(16)  NOT NULL DEFAULT 'RUNNING'
                  COMMENT '状态：RUNNING/SUCCEEDED/FAILED/INTERRUPTED',
    created_at    DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '创建时间',
    finished_at   DATETIME(6)  NULL                    COMMENT '结束时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_turn_id (turn_id),
    KEY idx_session_status (session_id, status, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='会话轮次（短期记忆冷恢复事实源）';
