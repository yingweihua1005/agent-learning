-- 为 turn 表增加客户端幂等键：同一 session 内相同 request_id 只能存在一条有效轮次。
-- request_id 允许为 NULL：历史数据没有该值，MySQL 唯一索引不约束 NULL，因此存量行不受影响。
-- 失败或中断的轮次会把 request_id 置为 NULL 释放唯一槽位，允许客户端用同一 requestId 重试。
ALTER TABLE turn
    ADD COLUMN request_id VARCHAR(64) NULL AFTER turn_id;

-- 唯一索引是幂等的唯一真相来源。不放在 Redis 里做幂等，是因为 Redis 丢了会导致重复执行，
-- 而数据库唯一索引与业务数据在同一个事务里，不会出现「去重记录没了但业务行还在」。
CREATE UNIQUE INDEX uk_turn_session_request_id ON turn (session_id, request_id);
