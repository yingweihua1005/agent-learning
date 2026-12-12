# Turn 轮次与请求幂等合并 Implementation Plan

> 本方案已确认并于 2026-12-13 实施。验证依据与测试范围见[自测报告](../../turn-request-e2e-report.md)。

**目标** 让同一用户的同一次提问对应一个稳定的业务轮次，扩展请求与执行快照，迁移全部请求键，最终删除 `agent_question_request`。

**架构** 保留 `turn` 表名。MySQL 唯一键负责请求去重，Redis 租约控制会话并发，数据库使用轮次和执行次数共同校验写入资格。沿用当前 POST + SSE 链路。

**技术栈** Java 21、Spring Boot 3.5、MyBatis-Plus、Flyway、MySQL 8、Redis、AgentScope。

**设计依据** 本文的接口契约、[README](../../../README.md)、[工程要求](../../../AGENTS.md) 与 V1 至 V5 的数据约束。后续步骤按项目根目录定位，Java 主目录为 `src/main/java/com/ai/agentlearning/`，测试目录为 `src/test/java/com/ai/agentlearning/`。

## 约束与范围

- 现有 `POST /api/ask`、历史分页、摘要游标和 SSE 事件格式保持兼容。继续支持省略 requestId 的旧客户端，此时每次提交各建一轮，无法去重。前端仍为每次新提问生成新键。
- 本次实现文本请求的快照及可演进的结构。暂不开放附件上传、知识库检索、动态模型路由、自动重连或工具操作。暂不改动旧表 `agent_message`。现有用户身份仍为固定值，用户隔离测试在服务层注入不同身份，不据此宣称已有线上鉴权。
- 验证先使用独立数据库和隔离的 Redis。只使用合成问题调用真实模型。不得把现有用户消息、附件、密钥、完整环境变量写入测试报告或发送给测试模型。

## 重点复核

1. 两个实例同时接收不带 sessionId 的首问，唯一键竞争失败的一方不能遗留空会话。
2. 同一 turnId 重试后，旧执行的延迟回调不能提交答案、修改摘要、清除新执行者或覆盖缓存。
3. 历史分页和滚动摘要按 turn.id 推进。较早的失败轮次不能在后续成功轮次之前突然变为成功，造成摘要遗漏。
4. 旧绑定没有对应轮次时不能按相同问题猜配。删除会话后，即使重放首问也不能重建会话。
5. 请求内容校验必须跨版本稳定。配置变化不能使原本合法的重放变成冲突。

## 1. 表结构和索引

保留 id、turn_id、session_id、user_id、request_id、user_message、answer、status、error_reason 及现有时间列。业务轮次的 turn_id 仍为服务端 UUID，id 仍用于历史和摘要。新增字段如下。

| 列 | 类型 | 写入和更新规则 |
|---|---|---|
| request_hash | CHAR(64) ASCII 二进制比较 | 按版本计算 SHA-256，避免重复存入原文。历史请求可使用旧算法，见迁移规则 |
| request_payload | JSON | 保存 schemaVersion 和校验后的业务扩展参数。原文只保留在 user_message。旧版只绑定键的记录标记为 v0 |
| model_name | VARCHAR(100) | 当前实际调用的配置模型名。历史不可知时为 NULL |
| execution_config | JSON | 本次执行生效的配置白名单，如 maxCompletionTokens、stream、生成超时和系统提示词版本或指纹。禁止序列化整个配置对象 |
| attempt_no | INT UNSIGNED | 首次执行为 1，每次有效重试原子加 1。历史只知道当前记录的一次执行。保留键为 0 |
| attempt_started_at | DATETIME(6) | 每次执行更新。超时回收按此列判断，created_at 保持首问时间 |

重试更新最近一次执行快照、结束时间及错误，保留原请求快照、主键、turn_id 和 request_id。仅记录执行次数和最近一次执行详情，不能从此表重建每次失败的完整过程。需要逐次审计时另评估执行明细表。

| 索引 | 决策 |
|---|---|
| UNIQUE (user_id, request_id) | 替换 (session_id, request_id)，沿用 ascii_bin，允许旧客户端为 NULL。用户范围匹配现有绑定表 |
| UNIQUE (turn_id) | 全局 UUID 查找。先核对历史无重复，替换 (session_id, turn_id) 前确认外键仍由下方索引支撑 |
| (session_id, status, id) | 保留，服务历史分页、上下文恢复与滚动摘要 |
| (status, attempt_started_at, id) | 新增，支持按批扫描超时 RUNNING 记录 |
| (user_id, created_at) | 本次保留已有索引。以实际查询和 EXPLAIN 评估进一步调整，不给 JSON 和 hash 盲目加索引 |

为兼容删除和旧绑定，允许两类无问答正文的保留键与业务轮次共用唯一索引。扩展状态约束，允许这两类记录的 turn_id、user_message 为空，DELETED 的 session_id 也为空。业务行仍强制三列非空。所有轮次查询、统计和超时任务都显式区分保留键。这样会有少量仅用于防重放的行，不能用全表 COUNT(*) 统计业务轮次。

## 2. 请求和执行契约

### 请求幂等查询与会话归属校验

下图描述**合并后的目标流程**。现有代码还会读写 `agent_question_request`。图中“读 MySQL”表示查表，“写 MySQL”表示新增或更新数据，“服务端”表示应用代码判断，“Redis”负责同一会话的并发控制。

#### 图 1 · 请求进来后，后端先查哪两张表？

以用户 U1 在会话 S1 发送提问 R1 为例。两次查询分别回答“能否使用 S1”和“R1 是否已经处理过”。同一会话可以连续提问多次，所以查到 S1 还不能判断 R1 是否重复。

```mermaid
flowchart TD
    A["前端提交提问 R1<br/>服务端确定当前用户 U1"] --> B{"前端传了 sessionId 吗？"}
    B -->|续聊，传了 S1| C["① 会话归属校验 · 读 MySQL 的 agent_conversation 表<br/>按 user_id = U1 和 session_id = S1 查会话<br/>用户 U1 能使用会话 S1 吗？"]
    C -->|查不到| D["HTTP 404<br/>会话不存在或无权访问"]
    C -->|查到，可以使用| E["② 请求幂等查询 · 读 MySQL 的 turn 表<br/>按 user_id = U1 和 request_id = R1 查请求<br/>用户 U1 的这次提问已被受理吗？"]
    B -->|首问或首问重试，没传| E
    E -->|查不到 R1| F["新请求 → 图 2<br/>准备创建轮次"]
    E -->|查到 R1| G["已有请求 → 图 3<br/>取出原会话 ID、请求摘要和执行状态"]
```

下列 SQL 说明查询条件。首问丢失响应时，前端可能还不知道 S1，因此第二条 SQL 允许通过 R1 找回 S1。旧客户端省略 requestId 时跳过第二条查询，仍须校验已有会话的归属。

```sql
-- ① 续聊时，确认当前用户拥有该会话
SELECT 1 FROM agent_conversation
WHERE user_id = :userId AND session_id = :sessionId;

-- ② 判断该用户的请求键是否已使用
SELECT session_id, turn_id, request_hash, status, attempt_no
FROM turn
WHERE user_id = :userId AND request_id = :requestId;
```

#### 图 2 · 没查到请求，什么时候写库、调用模型？

```mermaid
flowchart TD
    A["服务端 · 续聊沿用 S1，首问生成候选会话 ID"] --> B["Redis · 按会话 ID 申请锁<br/>防止同一会话同时生成两份回答"]
    B -->|会话正在使用| C["HTTP 409 · 会话忙，可稍后重试"]
    B -->|拿到锁| D["MySQL 短事务 · 复核已有会话归属<br/>再查 turn，确认其他实例是否已受理 R1"]
    D -->|已有会话失效| X["回滚并释放锁<br/>HTTP 404 · 会话不存在或无权访问"]
    D -->|其他实例已受理| E["结束事务并释放锁<br/>按图 3 处理原请求"]
    D -->|仍为新请求| F["同一事务写 MySQL<br/>首问新增 agent_conversation，续聊沿用原会话<br/>插入 RUNNING 轮次并登记执行者"]
    F -->|请求唯一键冲突| G["回滚整个事务，释放锁<br/>按用户和请求键重新查 turn → 图 3"]
    F -->|提交成功| H["调用大模型 · 生成回答"]
    H --> I["写 MySQL · 校验执行次数<br/>更新原 turn 行的答案或错误及最终状态，释放会话锁"]
```

#### 图 3 · 查到原请求，能否直接返回原答案？

```mermaid
flowchart TD
    A["读 MySQL · 用 turn 中的原 session_id 和当前 user_id<br/>复核 agent_conversation 中的会话归属"] -->|已删除或无权访问| B["HTTP 404 · 原会话不可用"]
    A -->|会话可用| C{"服务端 · 对比传入的会话 ID（若有）<br/>并按原版本计算和比对 request_hash<br/>会话和提问内容都匹配吗？"}
    C -->|不匹配| D["HTTP 409 · 请求键冲突<br/>新问题须换 requestId"]
    C -->|匹配| E{"原轮次的 status 是什么？"}
    E -->|SUCCEEDED| F["读 MySQL · 取 turn.answer 返回<br/>不再调用模型"]
    E -->|RUNNING| G["HTTP 409 · 正在生成<br/>稍后再试"]
    E -->|FAILED 或 INTERRUPTED| H["申请 Redis 会话锁，在 MySQL 事务内复核<br/>确认该轮次之后是否已有成功回答"]
    H -->|已有后续成功回答| I["HTTP 409 · 历史已推进<br/>请作为新问题发送"]
    H -->|允许重试| J["写 MySQL · 原 turn 行的 attempt_no 加 1<br/>改为 RUNNING，登记执行者，提交后调用模型"]
```

图 3 展示普通轮次。历史保留键 LEGACY_BOUND 和 DELETED 的处理见下表。重试申请锁时同样可能返回会话忙。各图按业务步骤拆分，具体 SQL 次数取决于并发冲突、事务复核和查询列的选择。

### 各类请求的处理规则

| 输入或状态 | 行为 |
|---|---|
| 首次请求 | 请求幂等查询未命中时，确定已有或候选 sessionId。获取会话租约，在同一短事务内复核、按需创建会话、插入 RUNNING 并登记执行者。提交后才调用模型 |
| 首问并发插入冲突 | 整个失败事务回滚，释放候选锁。事务外按用户和键重新查询并核对，返回已完成结果或可重试的忙碌响应。仅处理目标唯一键冲突 |
| 同键换问题、有效业务参数或会话 | HTTP 409，不可重试，不调用模型。无权访问会话时沿用 404 |
| SUCCEEDED | 返回原 sessionId 与完整回答，SSE 仅 start 和 done，不创建新轮次或再次调用模型 |
| RUNNING 或会话忙 | 返回可重试的 409。未成功受理的新请求不预先绑定，避免残留空请求 |
| FAILED、INTERRUPTED | 原键原文可重试，在事务里校验没有更晚的成功轮次，再原行更新为 RUNNING。若已有后续成功轮次则返回不可重试的 409，提示作为新提问发送，避免打乱历史和摘要 |
| LEGACY_BOUND | 旧系统只保留了请求键。先按 v0 校验原问题和会话，首次合法重试时在同一事务中替换为新业务行，取得最新 id，事务失败保留原绑定 |
| DELETED | 同一用户重放旧键返回 404。会话删除事务先将有键轮次清除问答、快照、摘要哈希及业务标识，解除 session_id 外键，仅留下防重放所需的用户、键和状态等最少信息。其余行随会话级联删除。延续当前保留策略，暂不自动过期 |

**哈希规则** v0 按原始问题 UTF-8 字节计算。v1 对服务端验证后的业务对象做确定性 UTF-8 JSON 序列化，包含 schemaVersion、question 和扩展参数。键递归排序，字符串保留原文，默认值在构造对象时统一，有序数组保持顺序。仅显式声明为集合的参数可排序去重。requestId、sessionId、时间戳、traceId 和服务端实际配置不参与。按已保存版本校验重放，未来新参数不得在旧版比较时被静默忽略。当前只支持文本，不把未生效的模型或附件参数伪装成已执行输入。

**执行隔离** 传递 `TurnExecution(sessionId, turnId, attemptNo)`。保留 active_turn_id，给会话增加 active_attempt_no。启动、完成、失败、中断、孤儿回收、摘要成功与失败回写均匹配当前执行版本，条件更新受影响行数必须符合预期。所有跨表事务先锁会话再写轮次。缓存写入和清理复核租约及版本，失去资格时禁止旧回调覆盖新状态。幂等只覆盖本系统受理和结果提交，模型已接收但本地未完成时再次执行仍可能产生费用。

## 3. 迁移、安全检查和回退

本机 2026-12-12 的只读统计显示，37 条请求绑定中 27 条直接匹配，10 条没有直接匹配。按用户、会话及提问哈希搜索失败或中断记录，7 条有一个候选，2 条有两个候选，1 条没有候选。候选不能证明原始键的归属。现有非空用户请求键和 turn_id 的重复分组均为 0。执行前必须重新统计。

1. **预检与备份** 先在独立库演练 V5 升级和空库安装。实际切换使用停写窗口，排空运行中轮次、停止旧实例和定时任务，备份并验证恢复。核对活跃请求、重复键、会话归属、哈希冲突和外键。异常阻断切换，保留旧表。
2. **扩展** 新增 Flyway V6，保留 V1–V5 原文件。先扩列、放宽保留键专用约束、增加会话执行版本和索引。已有问答主键、时间、正文和摘要游标保持不变。历史配置未知时留空。
3. **回填** V7 按批执行可恢复的数据迁移。直接匹配者核对旧摘要后写入版本化快照。无直接匹配的存活绑定转 LEGACY_BOUND，保留原始 v0 哈希；已删除会话的键转 DELETED。历史 request_id 为 NULL 的行原样保留。不得根据文本反推请求键或合并历史问答。
4. **核验与删表** 校验旧表每个键都唯一可查，按类型对账，比较历史主键、内容校验值、状态、游标并验证新索引。用独立发布的 V8 迁移删除旧表，避免普通启动自动越过核验步骤。再检查无旧表依赖、运行冒烟测试，最后放开写入。
5. **回退** MySQL DDL 不依赖事务回滚。放开写入前失败则恢复切换前备份和旧版本。放开后先停写，保存新增数据并依据 binlog 或增量对账恢复，禁止用切换前备份直接覆盖新增问答。无可用恢复手段时不得执行破坏性切换。

## 4. 实施任务和验收

下列为分步开发与验证记录，测试层级以自测报告为准。以下路径均相对上述 Java 主目录或测试目录，脚本和 SQL 从项目根目录定位。

### 任务一 · 固化请求契约

- [x] 新增 `service/RequestFingerprintTest.java`，验证 v0、v1 固定向量、中文与换行、参数顺序、不同业务值和模型配置切换。运行 `mvn -Dtest=RequestFingerprintTest test` 确认实现前失败。
- [x] 新增 `service/RequestFingerprint.java` 和 `service/ExecutionSnapshotFactory.java`，提供 `hash(QuestionRequest request, int version)` 和 `snapshot()`。依据 `config/AgentProperties.java`、`config/AgentConfiguration.java` 构建实际参数白名单，复跑并验证无敏感配置。

### 任务二 · 扩表和迁移

- [x] 新增 `src/test/resources/db/turn-v5-fixtures.sql`、`scripts/test_turn_migration.py`。在隔离库覆盖直接匹配、多候选、无候选、删除、大小写键、NULL、重复键和归属冲突，验证旧结构无法满足验收。
- [x] 实现 `src/main/resources/db/migration/V6__expand_turn.sql`、`V7__backfill_turn_requests.sql`、`entity/Turn.java`、`entity/ConversationSession.java`。新增 `scripts/verify_turn_migration.sql` 对账。V8 删除脚本在验收后单独发布，验证脚本未通过不得执行。运行 `python3 scripts/test_turn_migration.py`，要求空库、升级、冲突阻断、恢复演练均通过。

### 任务三 · 改造执行链路

- [x] 新增 `service/impl/TurnTransactionServiceImplTest.java` 和 `service/impl/TurnReplayTest.java`。覆盖同键首问、冲突、回放、失败重试、较早轮次重试和旧客户端。运行 `mvn -Dtest=TurnTransactionServiceImplTest,TurnReplayTest test`，记录当前不满足项。
- [x] 改造 `mapper/TurnMapper.java`、`repository/TurnRepository.java`、`service/TurnTransactionService.java`、`service/impl/TurnTransactionServiceImpl.java`。用 `findByUserAndRequestId(String userId, String requestId)` 和事务内复查替换旧绑定，删除 `entity/QuestionBinding.java` 及旧 SQL。新增 `entity/TurnExecution.java`。事务返回执行凭证或已存答案，不在数据库事务中等待模型。
- [x] 改造 `service/impl/ConversationServiceImpl.java`、`dto/QuestionRequest.java` 和 `controller/ApiExceptionHandler.java`，保持可重试与不可重试错误可区分。复跑测试及 `ConversationServiceImplStateWriteTest`。

### 任务四 · 执行隔离与删除

- [x] 在 `agent/RollingSummaryTest.java`、`service/impl/ConversationServiceImplStateWriteTest.java`、新增 `service/impl/TurnLifecycleTest.java` 复现旧执行迟到、重试立即被回收、删除后重放等问题。
- [x] 改造 `repository/ConversationSessionRepository.java`、`agent/RollingSummary.java`、`service/impl/TurnSweeperImpl.java` 和执行完成及删除事务。审查 `config/TtlAgentStateStore.java` 的过期写入保护。验证历史只读取必要列，排除保留键。运行 `mvn test`，核对新增和原有测试结果。

### 任务五 · 真实 E2E 与结果报告

- [x] 新增 `scripts/e2e_turn_requests.py`，用两个应用实例、隔离 MySQL 和 Redis、真实模型端点及合成输入，以基线单测和 V5 数据为参照，对新版本运行 `python3 scripts/e2e_turn_requests.py`。应用和计数观测仅记录请求次数、状态和匿名关联标识。不得只凭相同答案断言没有第二次模型调用。
- [x] 验证首问、续聊、20 个同键并发首问、同键换题或换会话、响应丢失后重发、跨实例重放、无键提交、主动断流、超时回收和原轮次重试。断言同键并发只创建一个会话和一条业务轮次，回放新增模型请求为 0。独立记录 Agent 主调用与摘要调用。
- [x] 验证旧执行晚到、后续成功后拒绝旧重试、分页、滚动摘要、Redis 冷恢复、删除再重放，以及新旧数据迁移。用 EXPLAIN 和代表性数据检查查询计划，验证清理隔离环境时不触碰现有业务数据。
- [x] 更新 `README.md`，输出 `docs/turn-request-e2e-report.md`。逐项写明测试环境、命令、预期、实际、HTTP/SSE、数据库前后行数、模型调用计数、失败原因和未覆盖项。区分单测、数据库集成和真实 E2E，无法观测的断言标为未验证。
