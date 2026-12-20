# AgentScope Java 2 · 多智能体协作与编排

本项目在两层 RAG 检索基础上提供[监控面板与单轮诊断](#监控面板与单轮诊断)。主助手统一管理用户会话，订单与工单两个子 Agent 各自运行 ReAct 循环。单 Agent 版本保留在 `feature/mcp-client-integration`。

**团队走读**　[Manager Pattern 调用链、配置、断点与验收](docs/manager-pattern.md) · [主 Agent 入口](src/main/java/com/ai/agentlearning/agent/main/MainAgentConfiguration.java) · [子 Agent 装配](src/main/java/com/ai/agentlearning/agent/sub/DomainAgentFactory.java)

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

## 监控面板与单轮诊断

准备好[数据库、Redis 和模型](#配置并启动)后，单人本机调试可执行下面的命令。这个配置会开启诊断并默认绑定 `127.0.0.1`，请勿将共享账号模式对外开放。

```bash
set -a
source .env
set +a
mvn spring-boot:run -Dspring-boot.run.profiles=monitor-local
```

从聊天页右上角进入[监控面板](http://127.0.0.1:8080/monitor.html)，也可在新回答或历史回答旁点“查看诊断”定位原始执行。开启后发送一条问题即可看到第一条记录。推荐从以下三个角度排查问题。

- **慢在哪里**　切换时间范围及执行、耗时、Token 趋势。单轮瀑布图按实际起止时间排列，展开节点可查看上级、开始偏移和耗时。并行模型调用分别显示合并重叠后的耗时与累计耗时。首段正文指服务端产生第一个非空 SSE 正文分片，未产生分片时留空。
- **为什么没有给出明确答复**　筛选失败、中断或完成但有降级的执行。查看知识检索策略、平台决策、候选数和接纳数，再看子任务结果、参数校验与授权。组件调用量按模型请求、委派尝试、实际 RAG HTTP 请求和远程 MCP 调用统计。命中本轮检索复用或在本地拒绝工具调用不会增加远程调用数。
- **消耗了多少 Token**　查看各次模型请求的输入、输出、缓存和推理用量。总量为已上报的输入加输出，缓存和推理用量不重复累加。用量缺失会显示上报覆盖数，本地输入预算估算值单独展示。

**统计范围**　运行概览统计当前账号在所选时间内开始且已保存终态的执行，状态和 Agent 筛选仅作用于最近记录。完成率为已成功提交回答的执行数除以总执行数，包含知识兜底。P95 排除缺失耗时的回收记录。每个 `turnId + attemptNo` 对应一次执行，失败重试分开记录，已成功的回放沿用原记录。SSE 的 `start` 事件包含 `sessionId`、`turnId`、`attemptNo` 和 `replayed`。准入前拒绝的请求没有执行记录。

**权限和保留**　默认关闭。多人部署请配置已有的 `AGENT_MEMORY_ACCOUNTS` 认证并设置 `AGENT_DIAGNOSTICS_ENABLED=true`，无需用户开启长期记忆。未配置账号时，只有显式允许共享用户 `AGENT_DIAGNOSTICS_ALLOW_SHARED_USER=true` 才会采集和开放读取。诊断表不复制问题、答案、记忆正文、检索原文或工具参数。问题预览在查询时从本人的 `turn` 取前 64 个字符并遮盖常见编号、网址等，仍可能含有个人信息。会话删除时级联清除诊断。默认保留 14 天，启用时每小时分批清理，可用 `AGENT_DIAGNOSTICS_RETENTION_DAYS` 调整。

**写入和读取**　终态确认并释放会话锁后，快照通过有界队列异步保存。写入故障或队列满时，问答结果保持不变，`agent.diagnostic.dropped` 计数增加。进程异常退出可能丢失未写入的诊断。默认每次最多 300 个节点，可通过 `AGENT_DIAGNOSTICS_MAX_NODES` 调整到 10–500。截断或用量不全时标注 `PARTIAL`，后台回收的中断只保留终态并标注 `RECOVERED`。

| GET 路径 | 用途 |
| --- | --- |
| `/api/diagnostics/access` | 当前账号能否查看 |
| `/api/diagnostics/overview?hours=24` | 运行指标、24 段趋势和 Agent 列表 |
| `/api/diagnostics/recent` | 支持 `hours`、`status`、`agent`、`sessionId`，用上一页最后的 `id` 作为 `before`，`limit` 默认 20、最大 100 |
| `/api/diagnostics/turns/{turnId}` | 同一轮的全部已保存尝试，按尝试次数倒序 |
| `/api/diagnostics/executions/{executionId}` | 单次执行摘要与节点树 |

**本地验证**　先执行 `mvn package`，再运行 `python3 -B scripts/verify_diagnostics.py`。需要 PATH 中的 MySQL 8 服务端和客户端、Redis、JDK 21 与 Python 3。脚本在本机回环地址启动独立临时实例，模型与知识服务使用测试响应。已安装 Python Playwright 和 Chrome 时，加 `--browser` 可同时检查桌面和手机布局，截图写入 `target/monitor-desktop.png` 和 `target/monitor-mobile.png`。

## RAG 知识搜索

知识检索默认关闭。启用后，Java 先按问题决定是否召回，主助手在 ReAct 循环中还可以通过 `knowledge_search` 补查。两层共用一个 HTTP 服务和本轮的 [KnowledgeRun](src/main/java/com/ai/agentlearning/knowledge/KnowledgeRun.java)，无需配置 MCP。配置项见 [application.yml](src/main/resources/application.yml)。

### 与本机 knowledge-base-service 联调

确认独立知识平台已在 `127.0.0.1:8083` 运行。执行 [本机联调脚本](scripts/knowledge_local.py) 时，两层检索会自动开启。脚本优先读取环境变量 `KB_CS_KEY`、`KB_CS_SECRET`。两者都未设置时，使用同级 `../customer-service-agent/src/main/resources/application.yml` 中对应的开发默认值。脚本只向子进程传递凭据，未将密钥写进本项目。

```bash
# 只读检索两篇已有知识，无需模型、问答库或 Redis
python3 scripts/knowledge_local.py verify

# 启动问答服务前准备好应用的 MySQL、Redis 和模型配置
set -a
source .env
set +a
mvn package
python3 scripts/knowledge_local.py run
```

[KnowledgeBaseServiceIT](src/test/java/com/ai/agentlearning/knowledge/KnowledgeBaseServiceIT.java) 会检查「平台退款到账时间是多久？」预检索命中 `kb-ord-refund-002`，以及「二次上门收费吗？」工具补查命中 `kb-log-stock-002`。这两篇文档需在对应租户下可见。普通 `mvn test` 不访问真实平台。

单独部署时通过环境注入上述凭据并设置 `AGENT_KNOWLEDGE_ENABLED=true`。用 `CS_KB_REMOTE_URL` 指定平台根地址（默认 `http://127.0.0.1:8083`），或用 `RAG_SEARCH_URL` 指定完整路径。当前采用单个已注册的服务身份，`KB_CS_TENANT_ID` 默认 `vendor-a`。部署到其他租户时应更换匹配的客户端及租户配置。留空 `RAG_KNOWLEDGE_BASE` 时省略 `kb` 参数，由知识平台按注册的客户和文档权限过滤。

### 检索时机

| 用户问题 | 前置策略 | 主助手后续行为 |
|---|---|---|
| 平台退款多久到账？ | REQUIRED | 使用预检索资料。明确的纯政策咨询未命中或服务异常时直接答复无法确认 |
| 订单 A100 还能退款吗？ | REQUIRED | 先取规则，再委派查订单，按实际状态补查细则。知识不可用时仍可查单 |
| 我的退款到账了吗？ | AUTO | 无前置请求，主助手按可用业务工具判断能否查询 |
| 先查订单 A100，如果已签收再查退款政策 | AUTO | 由主助手先验证条件，再决定是否调用知识工具 |
| 谢谢 | SKIP | 不预检索，隐藏知识工具 |

[KnowledgePolicy](src/main/java/com/ai/agentlearning/knowledge/KnowledgePolicy.java) 使用中文规则。未匹配时默认 REQUIRED，设 `AGENT_KNOWLEDGE_DEFAULT_MODE=AUTO` 可改为由模型判断。用 `AGENT_KNOWLEDGE_REQUIRED_TERMS=上门费,空跑费` 扩展强制检索词。将 `AGENT_KNOWLEDGE_POLICY_ENABLED=false` 可单独测试工具层，将 `AGENT_KNOWLEDGE_TOOL_ENABLED=false` 可单独测试前置层。

### HTTP 协议

[HttpRagSearchClient](src/main/java/com/ai/agentlearning/knowledge/HttpRagSearchClient.java) 对齐客服工程的 `RemoteKnowledgeClient`，使用 `GET /api/v1/knowledge/search`，携带 `X-Client-Key`、`X-Client-Secret`、`X-Tenant-Id` 和本轮 `X-Trace-Id`。模型只能提供 `query`。检索副本会移除常见订单和工单编号，仍可能包含其他个人信息，需限制请求地址及访问日志的可见范围。

默认传入 `q`、`topK=3`、`candidates=10`、`hybrid=true`、`rerankTopK=3`、`rerankerEnabled=true`、`minScore=0.08`、`relativeScoreRatio=0` 和 `coarseMinScore=3`。平台分别处理 BM25 和重排分数。仅在 `code=0`、`answerable=true` 且 `decision=ANSWER_FROM_EVIDENCE` 时使用 `data.hits`。简化的返回示例如下。

```json
{"code":0,"data":{"answerable":true,"decision":"ANSWER_FROM_EVIDENCE","hits":[{"id":"kb-ord-refund-002","title":"退款多久到账","section":"","excerpt":"退款审核通过后按原路退回……","score":0.99,"category":"订单交易"}]}}
```

- 通过日志的 `bm25Hits`、`knnHits`、`rerankKept` 和 `cacheHit` 判断实际召回路径。即使请求了混合检索，向量服务不可用时也可能只有关键词命中。缓存命中时跟踪字段可能来自缓存生成时的检索。
- 丢弃缺少文档编号、正文或有效分数的条目，只保留能完整放入本轮 2,000 token 预算的片段。
- 两层共享每轮 3 次查询，每次超时 8 秒。规范化后相同的查询复用在途或已完成的结果。下一轮重新计数。通过 `agent.knowledge.policy` 和 `agent.knowledge.search` 指标观察策略、来源和检索状态。
- 检索原文由 [TokenBudgetMiddleware](src/main/java/com/ai/agentlearning/token/TokenBudgetMiddleware.java) 注入当次主模型输入。工具消息只返回状态。子助手不继承知识上下文。直接降级的答复仍提交 MySQL，下一轮重建会话缓存。
- 本期不审核模型输出。前置规则漏判且模型没有补查时，仍可能产生缺少依据的回答。

运行 `mvn test` 可验证两层协作。知识服务协议测试临时监听本机回环地址。混合场景测试使用真实 AgentScope 和模拟模型、订单接口及知识接口，无需外部服务。

## MCP 工具接入与团队分享

[打开 14 页演示稿](docs/Agent调用MCP-整体设计与实现分享.html) · [按代码走读](docs/mcp-implementation-walkthrough.html) · [配置示例](src/main/resources/application.yml)

用浏览器打开本地 HTML。方向键翻页，按 T 看目录，按 N 看讲者备注，按 F 全屏。第 4 页讲同名工具，第 7 页切换账号，第 12 页运行双服务演示。

- **启动注册**　从 `McpToolkitConfig.registerOnce` 看起。每个客户端独占一个 SDK Toolkit，模型使用 `clientId__工具原名`，MCP Server 收到原名。McpToolRegistrar 检查整批名称后建立签名工具目录。主 Agent 默认只看到委派入口和按权限开放的记忆工具，领域 MCP 分别装配到子 Agent。
- **请求执行**　`IdentityGuardedTool` 对模型隐藏 `callerToken` 和 `traceId`。按当前来源的账号映射签名，使用服务端声明的参数传递轮次，签名只在出站边界加入。
- **迁移**　默认关闭，单服务沿用 `AGENT_MCP_ENABLED`、`AGENT_MCP_NAME`、`AGENT_MCP_URL`、`AGENT_MCP_CALLER_SECRET` 和 `user-ids`。单服务也带前缀，需更新硬编码旧名的提示词及脚本。配置非空 `agent.mcp.clients` 后，每项单独配置 `id`、`url`、`caller-secret` 和 `user-ids`。可用 `exclude-tools` 按全名或原名筛选。
- **启动失败**　启用 MCP 后必须全部接入。网络错误默认等待 1、2、4 秒，最多尝试四次。可调整 `AGENT_MCP_STARTUP_MAX_ATTEMPTS` 和 `AGENT_MCP_STARTUP_BACKOFF_MS`。旧版 `AGENT_MCP_RETRY_DELAY` 已移除。业务调用不自动重放。

### 双服务现场演示

需要 JDK 21、Maven、Python 3、支持 traceId 的 mcp-test-server JAR 和已初始化的本地测试库（用户 6 有演示订单）。请使用测试库的只读账号。无需启动问答应用、模型或 Redis。

```bash
mvn test
export MCP_SERVER_JAR=/path/to/mcp-test-server.jar
python3 -B scripts/demo_mcp.py
```

脚本启动两个本机进程，分别使用独立临时密钥。故意延迟 first，恢复后通过真实 Toolkit 分别调用 `first__list_orders` 和 `second__list_orders`，检查服务端原名、轮次与订单结果并关闭进程。两次查询都应通过，两个服务各记录一次自己的轮次。

另有多智能体问答脚本（需同时初始化订单和工单演示数据） `scripts/verify_mcp_e2e.py`，使用模拟模型和真实问答应用。该脚本会写入测试会话，需先打包、启动单个测试服务、准备独立 MySQL 和 Redis，并在运行脚本前导出与服务端一致的 `AGENT_MCP_CALLER_SECRET`。它与以上双服务演示的验证范围不同。

## 长期记忆

[配置、数据流、删除语义与验收说明](docs/long-term-memory.md)。默认兼容原单用户问答，未配置独立账户时禁用长期记忆。配置账户后使用 HTTP Basic 登录，页面左侧可打开「管理长期记忆」。仅在可信内网或 HTTPS 终止代理后部署。

## MySQL 初始化

先准备 MySQL 8 数据库和应用账号。Flyway 启动时会创建会话表、旧消息表、`turn` 轮次表和索引；V2 迁移会把旧消息配对写入 `turn`，并保留 `agent_message` 表及原始记录。应用账号需要对目标数据库有建表、索引、读写及迁移权限。数据库名默认为 `agent_learning`，也可以通过环境变量修改连接地址。

```sql
CREATE DATABASE agent_learning CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER 'agent_learning'@'localhost' IDENTIFIED BY '请替换为本地密码';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES, DROP, CREATE TEMPORARY TABLES
    ON agent_learning.* TO 'agent_learning'@'localhost';
```

生产环境建议把应用运行账号和 Flyway 迁移账号分开，并通过部署环境的密钥管理注入密码。

### 轮次升级与发布

空库启动时 Flyway 自动初始化到 V10。V9 升到 V10 会新增 `turn_diagnostic` 表，不回填历史执行。已有 V8 启动时自动增加长期记忆表和轮次授权快照，历史问答不补录。已有 V5 数据库需要先离线迁移，应用启动不会直接删除旧请求表。V1 至 V4 的实例请先使用旧版应用升级至 V5。请让迁移账号持有上面的建表、临时表、索引及删表权限，运行账号仅授予所需读写权限。

1. 停止写入，排空运行中的提问，停止全部旧实例和定时任务。备份整个库并验证恢复，记录会话数、历史轮次数、绑定数和摘要游标。评估 MySQL DDL 锁表时间和回填容量。
2. 在项目根目录使用 JDK 21 执行下列命令。先通过部署环境设置 AGENT_DB_URL（完整 JDBC URL）、AGENT_DB_USERNAME、AGENT_DB_PASSWORD。工具只接受明确的目标版本。先在恢复库演练。

```bash
mvn package
unzip -qo target/agent-learning-*.jar 'BOOT-INF/lib/*' -d target/turn-migration
javac -proc:none -cp 'target/turn-migration/BOOT-INF/lib/*' -d target/turn-migration scripts/TurnMigrate.java
java -cp 'target/turn-migration:target/turn-migration/BOOT-INF/lib/*' TurnMigrate 7
```

3. V6 扩表并阻断运行中、重复键、归属和摘要冲突。独立工具默认每批 500 条，支持 -Dturn.batchSize=500 调整。若在 V6 完成后的预回填阶段中断，核实 Flyway 无失败迁移后可再次执行 TurnMigrate 7。V7 将旧数据按 v0 原文 SHA-256 回填，无法直接对应的存活请求键记为 LEGACY_BOUND。用目标库执行 [核验 SQL](scripts/verify_turn_migration.sql)，要求各类 invalid 为零，合计等于旧绑定总数，原问答、主键及摘要游标一致。
4. 保持停写，核对通过后再执行下列命令。V8 复核绑定后删除 agent_question_request。确认 Flyway 版本、历史数据及索引后，启动新版本并开放流量。

```bash
java -cp 'target/turn-migration:target/turn-migration/BOOT-INF/lib/*' TurnMigrate 8
```

MySQL DDL 无法整体回滚。切换前异常应保留现场、恢复已验证的备份并使用旧版本。开放写入后须停写并对账新增数据，不能直接用升级前的备份覆盖。不要把旧版本应用指向 V8 数据库。

### 轮次与幂等约定

- 客户端每次新提问生成 requestId。MySQL 在用户范围内对 request_id 唯一约束，区分大小写。首帧丢失时即使没有 sessionId，同键仍可找回已受理的提问。未提供 requestId 时每次都创建新轮次。
- 续聊先确认会话归属。成功请求重放时直接返回答案，正在处理返回 409 SESSION_BUSY。修改提问或改用其他会话返回 409 REQUEST_CONFLICT。失败或中断后可用原键重试，复用 turn_id、原行 id 和创建时间，递增 attempt_no。若已有后续成功轮次，则须换新键提交，防止历史和摘要游标错位。
- 新轮次用 v1 请求摘要，保留 user_message 原文和 request_payload 扩展快照。目前只受理文本。model_name、execution_config、attempt_started_at 记录最近一次执行配置与开始时间。历史未知参数为空。幂等保证业务轮次去重，无法保证上游只计费一次。
- LEGACY_BOUND 首次合法重试时在同一事务内转为最新业务行。删除会话会清除问答内容及执行快照，保留 DELETED 请求键，重放返回 404。这两类保留键没有 turn_id。统计业务轮次时使用 COUNT(turn_id)，展示和记忆只查询 SUCCEEDED。
- 测试命令和覆盖范围见 [自测报告](docs/turn-request-e2e-report.md)。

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
校验会话归属并按用户与请求键查重，已成功则回放。持会话锁后事务内创建或重启 RUNNING 轮次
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
