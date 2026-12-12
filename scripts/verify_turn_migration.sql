-- V7 停写核验：每一类均要对账，invalid 必须为 0，再运行 V8 的强制校验。
SELECT IF(t.id IS NULL, 'MISSING', t.status) AS state, COUNT(*) AS bindings,
       SUM(IF(t.id IS NOT NULL AND IF(c.session_id IS NULL,t.status='DELETED',
          t.session_id=b.session_id AND t.request_hash=b.question_sha256 AND c.user_id=b.user_id),0,1)) AS invalid
FROM agent_question_request b
LEFT JOIN agent_conversation c ON c.session_id=b.session_id
LEFT JOIN turn t ON t.user_id=b.user_id AND t.request_id=b.request_id
GROUP BY state;
