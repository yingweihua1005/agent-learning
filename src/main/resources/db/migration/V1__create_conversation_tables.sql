-- 持久会话表是会话列表与会话归属关系的唯一数据来源。
CREATE TABLE agent_conversation (
    session_id CHAR(36) NOT NULL,
    user_id VARCHAR(100) NOT NULL,
    title VARCHAR(200) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (session_id),
    KEY idx_agent_conversation_user_updated (user_id, updated_at, session_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Agent 持久会话';

-- 消息先写入待处理状态；只有用户问题和助手回答完整写入后才标记为已完成。
CREATE TABLE agent_message (
    id BIGINT NOT NULL AUTO_INCREMENT,
    session_id CHAR(36) NOT NULL,
    turn_id CHAR(36) NOT NULL,
    role VARCHAR(16) NOT NULL,
    content MEDIUMTEXT NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_agent_message_turn_role (session_id, turn_id, role),
    KEY idx_agent_message_context (session_id, status, id),
    CONSTRAINT fk_agent_message_conversation
        FOREIGN KEY (session_id) REFERENCES agent_conversation (session_id) ON DELETE CASCADE,
    CONSTRAINT chk_agent_message_role CHECK (role IN ('USER', 'ASSISTANT')),
    CONSTRAINT chk_agent_message_status CHECK (status IN ('PENDING', 'COMPLETED', 'FAILED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Agent 持久对话消息';
