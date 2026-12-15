-- 最终核验。任何键丢失、归属变更、摘要不匹配或残留运行中记录都必须中止删表。
CREATE TEMPORARY TABLE turn_guard (issue VARCHAR(64) PRIMARY KEY);
INSERT INTO turn_guard VALUES ('binding_mismatch'), ('incomplete_backfill');
INSERT INTO turn_guard SELECT 'binding_mismatch' FROM agent_question_request b
    LEFT JOIN agent_conversation c ON c.session_id=b.session_id
    LEFT JOIN turn t ON t.user_id=b.user_id AND t.request_id=b.request_id
    WHERE t.id IS NULL OR (c.session_id IS NULL AND t.status<>'DELETED')
       OR (c.session_id IS NOT NULL AND (c.user_id<>b.user_id
           OR NOT (t.session_id <=> b.session_id) OR NOT (t.request_hash <=> b.question_sha256))) LIMIT 1;
INSERT INTO turn_guard SELECT 'incomplete_backfill' FROM turn
    WHERE status='RUNNING' OR (turn_id IS NOT NULL AND
       (attempt_started_at IS NULL OR request_payload IS NULL OR NOT (request_hash <=> SHA2(user_message,256)))) LIMIT 1;
DROP TEMPORARY TABLE turn_guard;
DROP TABLE agent_question_request;
