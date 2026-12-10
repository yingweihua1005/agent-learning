# AgentScope Java 2 · 多轮对话与短期记忆

当前工程在 `stage2` 分支实现多轮对话短期记忆：MySQL 的 `turn` 表每轮一行保存用户问题和 Agent 回复；Redis 保存有空闲过期时间和消息数上限的 AgentScope `AgentState`。Redis 状态缺失时，服务端会用 MySQL 中最近的成功轮次恢复状态，再继续调用 Agent。

## 技术栈与能力

- JDK 21、Spring Boot 3.5
- AgentScope Java 2 的 `ReActAgent`
- MySQL 8、Flyway、Spring JDBC
- Redis AgentState 短期缓存
- AgentScope 内置同一会话请求串行化，不同会话并行处理
- HTML、CSS、jQuery 测试界面，支持最近会话列表和历史读取
- 首次提问时后端生成 `sessionId`，后续轮次复用

Java 包名为 `com.ai.agentlearning`。工程按 `controller`、`service`/`service.impl`、`repository`、`mapper`、`entity`、`dto` 分层；AgentScope 运行封装放在 `agent`，Spring 和 MyBatis-Plus 装配放在 `config`。

本阶段仍然使用固定的单用户 ID；接入登录鉴权后，应从可信的认证上下文获取 `userId`。本阶段不包含工具调用、流式响应和跨会话长期记忆。

## MySQL 初始化

先准备 MySQL 8 数据库和应用账号。Flyway 启动时会创建会话表、旧消息表、`turn` 轮次表和索引；V2 迁移会把旧消息配对写入 `turn`，并保留 `agent_message` 表及原始记录。应用账号需要对目标数据库有建表、索引、读写及迁移权限。数据库名默认为 `agent_learning`，也可以通过环境变量修改连接地址。

```sql
CREATE DATABASE agent_learning CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER 'agent_learning'@'localhost' IDENTIFIED BY '请替换为本地密码';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES
    ON agent_learning.* TO 'agent_learning'@'localhost';
```

生产环境建议把应用运行账号和 Flyway 迁移账号分开，并通过部署环境的密钥管理注入密码。

## 配置并启动

准备可访问的 MySQL、Redis，以及一个支持 OpenAI Chat Completions 协议的模型服务。模型端点、密钥、模型名称可以写入本地 `.env`；数据库连接可通过 `AGENT_DB_URL`、`AGENT_DB_USERNAME`、`AGENT_DB_PASSWORD` 覆盖默认值。`.env` 已加入 `.gitignore`，不要把真实凭证提交到 Git。

```bash
set -a
source .env
set +a
mvn spring-boot:run
```

记忆参数：

- `AGENT_STATE_TTL`：Redis 状态空闲过期时间，默认 `48h`；重新提问会续期。
- `AGENT_MAX_HISTORY_MESSAGES`：Redis/恢复上下文的最大消息数，默认 `20`，必须是偶数以保留完整问答轮次。
- MySQL 中的消息没有随 Redis 状态一起过期，因此刷新页面仍可读取历史；再次提问时，如果 Redis 已过期，服务端从 MySQL 取最近消息恢复短期上下文。

## 网页使用

启动后打开 [http://localhost:8080](http://localhost:8080)。第一次提问会自动创建会话；左侧最近会话列表和聊天内容都从 MySQL 读取。点击“新建对话”只切换到空白窗口，不会删除旧会话。jQuery 通过本地 WebJar 加载。

## 接口

- `POST /api/ask`：提问；首次省略 `sessionId`，后续请求携带响应返回的 ID。
- `GET /api/sessions?limit=50`：读取最近会话摘要，单页最多 100 个。
- `GET /api/sessions/{sessionId}?limit=50&beforeTurnId=...`：读取已完成问答轮次并展开为消息；通过 `beforeTurnId` 向更早历史翻页。
- `DELETE /api/sessions/{sessionId}`：删除该用户的会话、全部 MySQL 消息和 Redis AgentState。

`turn` 会先以 `RUNNING` 状态保存用户问题；模型成功后在同一行写入助手回答并改为 `SUCCEEDED`。失败轮次改为 `FAILED`，不会进入模型后续上下文或普通历史列表。既有 `agent_message` 表保留为旧版消息记录，不再承接新请求写入。

## 一轮请求的调用路径

```text
POST /api/ask
    ↓
MySQL 创建/校验会话，并在 `turn` 表记录本轮问题和 `RUNNING` 状态
    ↓
读取 Redis AgentState
    ├─ 命中：使用已有短期上下文
└─ 未命中：从 MySQL 读取最近已完成轮次，恢复 AgentState 到 Redis
    ↓
ReActAgent.call(question, RuntimeContext(userId, sessionId))
    ↓
MySQL 原子保存本轮回答并将 `turn` 状态改为 `SUCCEEDED`
    ↓
裁剪 Redis 状态到配置的消息上限并返回回答
```

`AgentConfiguration` 展示 Agent 和模型装配；`ConversationHistoryService` 管理数据库记录；`QuestionController` 展示 Redis 缓存未命中时如何从持久历史恢复 AgentScope 状态。
