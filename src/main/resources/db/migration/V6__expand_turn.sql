-- 切换期间所有旧写入端和定时任务须停用。先检查再变更，防止把不一致的旧数据静默合并。
CREATE TEMPORARY TABLE turn_guard (issue VARCHAR(64) PRIMARY KEY);
INSERT INTO turn_guard VALUES ('running'),('duplicate_request'),('duplicate_turn'),('owner'),('binding');
INSERT INTO turn_guard SELECT 'running' FROM turn WHERE status='RUNNING' LIMIT 1;
INSERT INTO turn_guard SELECT 'duplicate_request' FROM turn WHERE request_id IS NOT NULL
    GROUP BY user_id, request_id HAVING COUNT(*) > 1 LIMIT 1;
INSERT INTO turn_guard SELECT 'duplicate_turn' FROM turn GROUP BY turn_id HAVING COUNT(*) > 1 LIMIT 1;
INSERT INTO turn_guard SELECT 'owner' FROM turn t JOIN agent_conversation c ON c.session_id=t.session_id
    WHERE t.user_id<>c.user_id LIMIT 1;
INSERT INTO turn_guard SELECT 'binding' FROM agent_question_request b
    LEFT JOIN agent_conversation c ON c.session_id=b.session_id
    LEFT JOIN turn t ON t.user_id=b.user_id AND t.request_id=b.request_id
    WHERE c.user_id<>b.user_id OR t.session_id<>b.session_id
       OR SHA2(t.user_message,256)<>b.question_sha256 LIMIT 1;
DROP TEMPORARY TABLE turn_guard;

ALTER TABLE turn
    DROP CHECK chk_turn_status,
    MODIFY turn_id CHAR(36) NULL,
    MODIFY session_id CHAR(36) NULL,
    MODIFY user_message MEDIUMTEXT NULL,
    ADD request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '按快照版本计算的请求摘要',
    ADD request_payload JSON NULL COMMENT '业务扩展参数及版本',
    ADD model_name VARCHAR(100) NULL COMMENT '最近执行选用的模型',
    ADD execution_config JSON NULL COMMENT '最近执行的非敏感配置',
    ADD attempt_no INT UNSIGNED NOT NULL DEFAULT 1 COMMENT '执行版本，保留键为0',
    ADD attempt_started_at DATETIME(6) NULL COMMENT '当前执行开始时间',
    DROP INDEX uk_turn_session_turn_id,
    DROP INDEX uk_turn_session_request_id,
    ADD UNIQUE INDEX uk_turn_id (turn_id),
    ADD UNIQUE INDEX uk_turn_user_request (user_id, request_id),
    ADD INDEX idx_turn_status_attempt_started (status, attempt_started_at, id),
    ADD CONSTRAINT chk_turn_record CHECK (
        (status IN ('RUNNING','SUCCEEDED','FAILED','INTERRUPTED') AND attempt_no>0
            AND turn_id IS NOT NULL AND session_id IS NOT NULL AND user_message IS NOT NULL)
        OR (attempt_no=0 AND turn_id IS NULL AND request_id IS NOT NULL
            AND user_message IS NULL AND answer IS NULL AND (
                (status='LEGACY_BOUND' AND session_id IS NOT NULL AND request_hash IS NOT NULL)
                OR (status='DELETED' AND session_id IS NULL AND request_hash IS NULL)
            )));
ALTER TABLE agent_conversation ADD active_attempt_no INT UNSIGNED NULL COMMENT '当前执行版本';
-- 预检已排除 RUNNING。旧版失败退出可能留下执行者，必须一并清空。
UPDATE agent_conversation SET active_turn_id=NULL WHERE active_turn_id IS NOT NULL;
