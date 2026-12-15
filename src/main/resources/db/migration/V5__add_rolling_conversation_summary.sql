-- 滚动摘要和覆盖游标属于会话。删除会话时同步删除，每次更新都和游标一起提交。
ALTER TABLE agent_conversation
    ADD COLUMN memory_summary MEDIUMTEXT NULL,
    ADD COLUMN memory_summary_through_id BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN memory_summary_failures INT NOT NULL DEFAULT 0,
    ADD COLUMN memory_summary_retry_at DATETIME(6) NULL;
