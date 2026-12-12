# AgentScope Java 2 · 多轮对话与短期记忆

MySQL 的 `turn` 表按轮保存问答，Redis 缓存近期原文。较早的成功轮次在滑出原文窗口时会进入滚动摘要，摘要和覆盖游标保存在 MySQL 会话表。Redis 过期或上轮未确认时，服务端从摘要游标之后恢复近期原文，再把摘要和本轮问题一起交给模型。

## 技术栈与能力

- JDK 21、Spring Boot 3.5
- AgentScope Java 2 的 `ReActAgent`
- MySQL 8、Flyway、Spring JDBC
- Redis AgentState 短期缓存
- Spring MVC 流式回复，以及由 Redis 会话租约和 MySQL 轮次提交条件保护的同会话并发
- HTML、CSS、jQuery 测试界面，支持最近会话列表和历史读取
- 首次提问时后端生成 `sessionId`，后续轮次复用

Java 包名为 `com.ai.agentlearning`。工程按 `controller`、`service`/`service.impl`、`repository`、`mapper`、`entity`、`dto` 分层；AgentScope 运行封装放在 `agent`，Spring 和 MyBatis-Plus 装配放在 `config`。

本阶段仍然使用固定的单用户 ID，只适合单用户环境；对多用户开放前，应接入鉴权，并从可信的认证上下文获取 `userId`。本阶段不包含工具调用和跨会话长期记忆。

## MySQL 初始化

先准备 MySQL 8 数据库和应用账号。Flyway 启动时会创建会话表、旧消息表、`turn` 轮次表和索引；V2 迁移会把旧消息配对写入 `turn`，并保留 `agent_message` 表及原始记录。应用账号需要对目标数据库有建表、索引、读写及迁移权限。数据库名默认为 `agent_learning`，也可以通过环境变量修改连接地址。

```sql
CREATE DATABASE agent_learning CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER 'agent_learning'@'localhost' IDENTIFIED BY '请替换为本地密码';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES
    ON agent_learning.* TO 'agent_learning'@'localhost';
```

生产环境建议把应用运行账号和 Flyway 迁移账号分开，并通过部署环境的密钥管理注入密码。

V4 迁移会增加请求绑定表和会话当前执行轮次字段，并调整请求键的数据库排序规则。请求绑定独立于执行尝试，即使模型调用失败，也会保留原请求对应的会话和提问摘要。升级时先完成迁移；线上部署需根据表大小评估 `ALTER TABLE` 的执行窗口。请求绑定表的留存应纳入部署的数据清理策略。V5 给会话表加上滚动摘要、覆盖游标和失败冷却字段。已有会话从空摘要开始，后续按批次生成。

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
- `AGENT_MAX_INPUT_TOKENS` 和 `AGENT_MAX_HISTORY_TOKENS` 分别限制模型输入和历史（含摘要）。系统提示和本轮问题优先。历史在完整问答边界裁剪，必要时用空历史发起请求。输入上限要按模型窗口留出输出空间。
- `AGENT_MEMORY_SUMMARY_ENABLED` 默认开启新摘要生成。关闭后仍可使用已有摘要。默认每次合并最多 8 个成功轮次，摘要上限 512 token，等待最多 8 秒。通过 `AGENT_MEMORY_SUMMARY_BATCH_TURNS`、`AGENT_MEMORY_SUMMARY_MAX_TOKENS` 和 `AGENT_MEMORY_SUMMARY_TIMEOUT` 调整。
- 摘要为空、被截断或压缩收益不足时保留上一版摘要。默认连续失败 3 次冷却 1 小时，可通过 `AGENT_MEMORY_SUMMARY_FAILURE_LIMIT` 和 `AGENT_MEMORY_SUMMARY_COOLDOWN` 调整。摘要使用同一个模型端点，其延迟计入本轮总时限。
- 摘要是模型生成的历史线索，可能遗漏细节。MySQL 保留聊天记录，刷新页面仍可查看完整历史。
- `AGENT_GENERATION_TIMEOUT`：一轮模型生成的总时限，默认 `2m`，必须短于会话锁最长持有时间。
- `AGENT_SSE_HEARTBEAT_INTERVAL`：SSE 注释帧间隔，默认 `15s`，部署时应短于网关空闲超时。

## 网页使用

启动后打开 [http://localhost:8080](http://localhost:8080)。第一次提问会自动创建会话；左侧最近会话列表和聊天内容都从 MySQL 读取。点击“新建对话”只切换到空白窗口，不会删除旧会话。jQuery 通过本地 WebJar 加载。

## 接口

- `POST /api/ask`：流式提问；首次省略 `sessionId`，后续请求携带首帧返回的 ID。一次提问生成一个 `requestId`，重试时保持原键和原问题不变。即使首帧没收到，重试也可找回原会话；同键绑定其他问题或会话时返回 409。不传请求键的旧客户端没有重试去重。
- `GET /api/sessions?limit=50`：读取最近会话摘要，单页最多 100 个。
- `GET /api/sessions/{sessionId}?limit=50&beforeTurnId=...`：读取已完成问答轮次并展开为消息；通过 `beforeTurnId` 向更早历史翻页。
- `DELETE /api/sessions/{sessionId}`：删除该用户的会话、全部 MySQL 消息和 Redis AgentState。

`turn` 会先以 `RUNNING` 状态保存用户问题；成功时在同一行写入回答并改为 `SUCCEEDED`。失败和中断轮次不进入后续上下文或普通历史列表。既有 `agent_message` 表保留为旧版消息记录，不再承接新请求写入。

成功的 SSE 响应是 `start → delta（可有多个）→ done`；已成功轮次重放只发送 `start → done`。首帧前的准备错误返回 HTTP 错误码，首帧后的生成错误发 `error`；只有 `done` 代表完整回答已写入 MySQL。

## 一轮请求的调用路径

```text
POST /api/ask
    ↓
绑定请求键并找回或创建会话，持有会话锁后登记本轮 RUNNING
    ↓
读取持久摘要，检查 Redis AgentState 和上轮待提交标记
    ├─ 状态可复用：沿用 Redis 的近期问答
    └─ 缺失或上轮未确认：读取摘要覆盖范围之后的成功轮次
    ↓
发送 start；旧轮次滑出窗口时尝试更新滚动摘要
    ↓
按本轮剩余预算注入摘要与近期原文，ReActAgent 产生正文分片
    ↓
核对本轮提交资格；MySQL 写入回答并将轮次标为 SUCCEEDED
    ↓
尝试裁剪 Redis；发送 done；释放会话锁
```

`QuestionController` 负责 HTTP 和 SSE 格式；`ConversationServiceImpl` 编排本轮生命周期；`AgentRuntime` 管理状态恢复与裁剪。失败或取消时保留 Redis 待提交标记，让下一轮重建；旧请求不会靠删除缓存去处理版本冲突。
