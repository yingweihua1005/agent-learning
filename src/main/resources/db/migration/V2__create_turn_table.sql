-- 一条 turn 记录保存一次用户提问和对应的最终回答；agent_message 作为旧消息表保留。
CREATE TABLE turn (
    id BIGINT NOT NULL AUTO_INCREMENT,
    turn_id CHAR(36) NOT NULL,
    session_id CHAR(36) NOT NULL,
    user_id VARCHAR(100) NOT NULL,
    user_message MEDIUMTEXT NOT NULL,
    answer MEDIUMTEXT NULL,
    status VARCHAR(16) NOT NULL,
    error_reason VARCHAR(512) NOT NULL DEFAULT '',
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    finished_at TIMESTAMP(6) NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_turn_session_turn_id (session_id, turn_id),
    KEY idx_turn_session_status_id (session_id, status, id),
    KEY idx_turn_user_created (user_id, created_at),
    CONSTRAINT fk_turn_conversation
        FOREIGN KEY (session_id) REFERENCES agent_conversation (session_id) ON DELETE CASCADE,
    CONSTRAINT chk_turn_status CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED', 'INTERRUPTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Agent 对话轮次';

-- 将旧消息表中的问答配对汇总进新表，旧表和原始记录均保留不删除。
INSERT INTO turn (
    turn_id, session_id, user_id, user_message, answer, status, error_reason,
    created_at, finished_at, updated_at
)
SELECT
    source.turn_id,
    source.session_id,
    source.user_id,
    source.user_message,
    source.answer,
    CASE
        WHEN source.user_status = 'FAILED' THEN 'FAILED'
        WHEN source.user_status = 'COMPLETED' AND source.answer IS NOT NULL THEN 'SUCCEEDED'
        ELSE 'INTERRUPTED'
    END,
    CASE WHEN source.user_status = 'FAILED' THEN '历史轮次失败' ELSE '' END,
    source.created_at,
    source.finished_at,
    COALESCE(source.finished_at, source.created_at)
FROM (
    SELECT
        user_message.turn_id,
        user_message.session_id,
        conversation.user_id,
        user_message.content AS user_message,
        assistant_message.answer,
        user_message.status AS user_status,
        user_message.created_at,
        assistant_message.finished_at
    FROM agent_message AS user_message
    INNER JOIN agent_conversation AS conversation
        ON conversation.session_id = user_message.session_id
    LEFT JOIN (
        SELECT
            session_id,
            turn_id,
            MAX(content) AS answer,
            MAX(created_at) AS finished_at
        FROM agent_message
        WHERE role = 'ASSISTANT' AND status = 'COMPLETED'
        GROUP BY session_id, turn_id
    ) AS assistant_message
        ON assistant_message.session_id = user_message.session_id
        AND assistant_message.turn_id = user_message.turn_id
    WHERE user_message.role = 'USER'
) AS source;
