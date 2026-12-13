-- user_id 是认证层分配的全局主体（租户 + 用户），此部署只有一个业务域。
ALTER TABLE turn ADD COLUMN memory_epoch BIGINT NULL, ADD COLUMN memory_revision BIGINT NULL;

CREATE TABLE agent_memory_settings (
  user_id VARCHAR(100) PRIMARY KEY,
  enabled BOOLEAN NOT NULL DEFAULT FALSE,
  epoch BIGINT NOT NULL DEFAULT 0,
  revision BIGINT NOT NULL DEFAULT 0,
  updated_at TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;

CREATE TABLE agent_memory_item (
  user_id VARCHAR(100) NOT NULL,
  memory_key VARCHAR(64) NOT NULL,
  value_text VARCHAR(120),
  origin VARCHAR(16) NOT NULL,
  state VARCHAR(12) NOT NULL,
  source_turn_id CHAR(36),
  last_source_id BIGINT NOT NULL DEFAULT 0,
  version BIGINT NOT NULL,
  min_revision BIGINT NOT NULL DEFAULT 0,
  expires_at DATETIME(6),
  updated_at TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  PRIMARY KEY (user_id,memory_key)
) ENGINE=InnoDB;

CREATE TABLE agent_memory_episode (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id VARCHAR(100) NOT NULL,
  content VARCHAR(360),
  content_hash CHAR(64) NOT NULL,
  source_turn_id CHAR(36),
  source_session_id CHAR(36),
  state VARCHAR(12) NOT NULL,
  version BIGINT NOT NULL DEFAULT 1,
  created_at TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP(6),
  expires_at DATETIME(6) NOT NULL,
  UNIQUE KEY uk_episode (user_id,content_hash),
  KEY ix_episode_list (user_id,state,id),
  KEY ix_episode_source (user_id,source_session_id),
  KEY ix_episode_expiry (state,expires_at)
) ENGINE=InnoDB;

-- 每个待蒸馏轮次一条引用，按空闲会话合批。索引任务不携带正文。
CREATE TABLE agent_memory_job (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id VARCHAR(100) NOT NULL,
  kind VARCHAR(16) NOT NULL,
  ref_id BIGINT NOT NULL,
  session_id CHAR(36),
  epoch BIGINT NOT NULL,
  status VARCHAR(12) NOT NULL DEFAULT 'READY',
  attempts INT NOT NULL DEFAULT 0,
  due_at DATETIME(6) NOT NULL,
  lease CHAR(36),
  UNIQUE KEY uk_job (kind,ref_id),
  KEY ix_lease (lease),KEY ix_poll (status,due_at,id),
  KEY ix_batch (user_id,session_id,status,ref_id)
) ENGINE=InnoDB;

CREATE TABLE agent_memory_audit (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id VARCHAR(100) NOT NULL,
  action VARCHAR(32) NOT NULL,
  subject VARCHAR(80) NOT NULL,
  source_turn_id CHAR(36),
  created_at TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP(6),
  KEY ix_audit (user_id,created_at,id)
) ENGINE=InnoDB;
