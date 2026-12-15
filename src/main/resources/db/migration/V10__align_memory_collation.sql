-- 统一长期记忆表与 turn / agent_conversation 的排序规则。
--
-- 背景：V9 建表时没有显式指定字符集，继承的是库默认值（agent_learning 为 utf8mb4_unicode_ci），
-- 而 V1/V2 建 turn、agent_conversation 时显式指定了 utf8mb4_0900_ai_ci。
-- 两者混用会让跨表关联直接报错，例如 MemoryStore.accepted 的
--   UPDATE turn t JOIN agent_memory_settings s ON s.user_id=t.user_id ...
-- 会抛 "Illegal mix of collations"，导致每轮都打不上记忆世代戳、长期记忆整体静默失效。
--
-- 为什么新开 V10 而不是改 V9：V9 已在存量库应用过，修改其内容会让 Flyway 的 checksum 校验失败，
-- 所有已升级的环境都会在启动时中止。因此这里用一次独立的迁移把列排序规则对齐。
--
-- 只改排序规则不动类型与长度：列定义仍为 VARCHAR(100) / CHAR(36)，数据不需要转换。

ALTER TABLE agent_memory_settings CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
ALTER TABLE agent_memory_item CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
ALTER TABLE agent_memory_episode CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
ALTER TABLE agent_memory_job CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
ALTER TABLE agent_memory_audit CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
