-- 轮次提交时校验会话当前认可的执行者。新轮次接管后，旧轮次即使晚收到模型结果也不能提交。
ALTER TABLE agent_conversation ADD COLUMN active_turn_id CHAR(36) NULL;

-- 请求绑定独立于执行尝试：首问尚未拿到 sessionId 时，也能通过同一个 requestId 找回会话。
-- 保留绑定直到按业务留存策略清理；删除会话后，重放旧请求应返回 404，不能重新创建已删除会话。
CREATE TABLE agent_question_request (
    user_id VARCHAR(100) NOT NULL,
    request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    session_id CHAR(36) NOT NULL,
    question_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (user_id, request_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='问答请求与会话及提问摘要的绑定';

-- 请求键按原样比较，避免不同大小写的键在轮次索引中被当作同一个请求。
ALTER TABLE turn MODIFY COLUMN request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL;
