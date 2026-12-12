-- v0 为旧版原文 SHA-256。保留历史主键、内容、时间、失败记录与未知配置。
UPDATE turn SET request_hash=SHA2(user_message,256), request_payload=JSON_OBJECT('schemaVersion',0),
    attempt_started_at=created_at
WHERE turn_id IS NOT NULL AND request_payload IS NULL;

-- 不按相同问题猜测执行关联；保留原绑定供首次合法重试原子替换。
INSERT INTO turn (user_id, request_id, session_id, request_hash, request_payload, status, attempt_no)
SELECT b.user_id, b.request_id, c.session_id,
       IF(c.session_id IS NULL,NULL,b.question_sha256),
       IF(c.session_id IS NULL,NULL,JSON_OBJECT('schemaVersion',0)),
       IF(c.session_id IS NULL,'DELETED','LEGACY_BOUND'), 0
FROM agent_question_request b
LEFT JOIN agent_conversation c ON b.session_id=c.session_id
LEFT JOIN turn t ON t.user_id=b.user_id AND t.request_id=b.request_id
WHERE t.id IS NULL;
