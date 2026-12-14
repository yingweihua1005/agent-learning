# Agent 长期记忆：商用主流方案盘点与本项目选型建议

状态：独立方案稿，**不替代**同目录下的 [产品需求](product-requirements.md) 与 [技术方案](technical-design.md)。工程基线 `main@ae8ec02`。

本稿回答三个问题：市场上主流商用产品怎么做长期记忆、它们的真实取舍是什么、本项目应该站在哪个位置。文中「现状事实」一节的所有结论都附文件行号或字节码证据，非推测。

---

## 0. 本稿与现有两份文档的关系

`technical-design.md` 已经给出了一套可实施设计（MySQL 存结构化偏好、成功轮次驱动后台整理、生成前按用户读取）。本稿不推翻它，而是补上它**没有覆盖**的三件事：

| 差异点 | 现有技术方案 | 本稿 |
|---|---|---|
| AgentScope 2.0.5 自带 `LongTermMemory` 契约 | 未提及 | 完整梳理（§4.2），并给出「实现它还是绕过它」的决策依据（§7.3） |
| 商用产品的机制对照 | 引用了 LangGraph / AgentCore 文档 | 四条路线 + 六条架构定律 + 口径警告（§1–§3） |
| 记忆注入位置 | `MiddlewareBase.onModelCall()` 改消息列表 | 建议 `onSystemPrompt()`，理由见 §4.2.6 与 §6.2 |

**结论先行**：现有技术方案的选型方向（结构化偏好 + MySQL + 异步后台整理 + 按键精确读取）与商用主流的收敛方向一致，本稿支持它；需要补强的是框架契约的取舍、注入位置、以及治理三件套。

---

## 1. 商用方案盘点：四条路线

### 1.1 路线 A：异步后台巩固 + 摘要条目（消费级产品路线）

**代表：ChatGPT Memory / Dreaming V3**（OpenAI 官方博客 2026-06-04）

演进三阶段：2024-04 Saved Memories（仅对话内写入、依赖「记住我…」这类强提示、易过时）→ 2025-04 Dreaming V0（后台引用聊天历史自动整理，但只是补充）→ 2026-06 Dreaming V3（以 dreaming 为主系统，取代 Saved Memories）。

工程形态：用户空闲时启动异步进程，用向量相似度对历史对话聚类，压缩去重后分层摘要归档到长期偏好库；记忆摘要页可查看、增补、指定「什么时候该提什么话题」。官方明确三个优化目标：**freshness**（时效修正，如「7 月要去新加坡」→「2026 年 7 月去过新加坡」）、**continuity**、**relevance**。

取舍：成本最低、无需用户操作、可横向扩展到数亿用户；代价是记忆被压成摘要，粒度与可查询性弱，且过度推断（错误总结偏好）带来合规风险。

> 网上流传的「事实回忆率 41.5%→82.8%、长期信息准确率 9%→75.1%」来自中文二手转述，**引用前须核对 OpenAI 原文**。

### 1.2 路线 B：Agent 自主管理的文件系统（Harness 路线）

**代表：Claude Memory Tool / Claude Code Auto Memory**，Anthropic《The components of agent memory》（2026-11，作者 Lance Martin）

四元件框架：

| 元件 | 职责 |
|---|---|
| 会话记录 Transcripts | 可搜索的原始日志，负责「经历过什么」和回查依据 |
| 记忆笔记 Memory notes | 模型自己判断值得记的事实、规则、发现，写入文件 |
| 记忆表示 Memory representations | 以 wiki 形式组织主题页，建立事实间链接 |
| 预载上下文 Injected context | 会话启动时注入的少量索引（Claude Code 为 `MEMORY.md` 前 200 行或前 25KB） |

实现要点：目录含 `MEMORY.md` 索引 + 每主题一文件；文件带 YAML frontmatter 与 ISO 8601 时间戳，可审计编辑；**按需整文件读取，不做向量检索**；2026-05 新增 AutoDream 离线整理。API Memory Tool 采取客户端存储——工具调用只发出增删改查指令，落盘由开发者决定。

取舍（最值得对照的一组）：

- 优势：零数据库依赖、LLM 原生可读、Git 友好可 diff 审计、文件级用户可控、容量理论无上限、只调相关文件而非全量注入。
- 代价：**无语义检索**，只有索引关键词/摘要匹配，召回率受限；`MEMORY.md` 200 行硬截断会**静默丢弃**超出内容；记忆为机器本地，不跨机共享；子 Agent 不继承主对话自动记忆。
- 哲学差异：Anthropic 把传统「信息抽取 → 重要性评分 → 存储决策」三段流水线统一为**一次 LLM 推理**，由模型自己管记忆；这与 ChatGPT 的「独立抽取 pipeline + 向量库」是根本分歧。代价是质量强依赖模型判断力——Pokémon 实验里 Sonnet 3.7 写了 413 个记忆文件分布在 225 个目录只拿到 1 枚徽章，Fable 5 只写 9 个文件 + 1 份总览拿到 4 枚，说明「写多少」和「写得对不对」同样致命。
- 官方明确表态：LoCoMo 类分数测的是 Agent 的上下文管理能力，而非记忆层本身。

### 1.3 路线 C：时序知识图谱（事实有效期路线）

**代表：Zep / Graphiti**

事实存成带 validity window 的时序知识图谱：不只记「是不是真的」，而记「什么时候为真、什么时候失效」。冲突在**写入侧**用边失效（edge invalidation）解决；检索侧用六个原语（facts / entities / episodes / thread summaries / observations / user summaries）组装 token 高效的上下文块，混合检索 + 图遍历。

取舍：时序强、合规可追溯、token 效率高；代价是写入复杂度高、读延迟高于纯向量、自托管需自管图数据库（Neo4j / FalkorDB / Kuzu）。

### 1.4 路线 D：托管记忆基础设施（云平台路线）

**AWS Bedrock AgentCore Memory**：双层架构——短期记忆为原始事件**不可变**存储（按 `actorId` + `sessionId`，带时间戳）；长期记忆为**异步**提取的结构化洞察，提取 + 整合 20–40 秒完成，检索语义搜索约 200ms。四种内置策略：**Semantic**（独立事实）、**User Preference**（偏好演化追踪）、**Summary**（长对话压缩）、**Episodic**（完整交互片段 + 跨 episode 反思）。三档可控性：Built-in / Built-in with Overrides / Self-managed。生成三阶段：Extraction → Consolidation → Reflection（Reflection 仅 Episodic）。

**腾讯云 TencentDB Agent Memory**：短期压缩 + 长期四层金字塔（原始对话 → 原子记忆 → 场景记忆 → 核心记忆），符号化压缩 + 混合检索（关键词 + 向量 + RRF 融合）+ 白盒溯源。厂商自报 Token 开销降约 61%、任务成功率升约 51%、PersonaMem 48%→76%、超长 Session 通过率 33%→50%。代价是云生态绑定、极端定制受平台抽象层限制。

**Azure AI Foundry Memory**：以开放模块接入 Foundry Agent 流水线，利于混合云；长期记忆治理与可溯源仍在演进。

### 1.5 开发者侧独立记忆层（自建对照实现）

Mem0、Letta（MemGPT）、LangMem、Cognee、Supermemory、MemMachine、Hindsight、EverMemOS 等。这一层既是独立产品，也是路线 A–D 在开发者市场的对照实现。

### 1.6 横向对照

| 方案 | 表示形式 | 写入/巩固 | 矛盾解决位置 | 自报精度 | 检索延迟 | 部署/认证 |
|---|---|---|---|---|---|---|
| ChatGPT Dreaming V3 | 分层摘要条目 | 异步后台聚类 + 巩固 | 后台时效修正 | 未公开基准分 | 未公开 | 闭源 SaaS |
| Claude Memory Tool | 文件系统（MD + wiki） | 模型自主写文件 + 离线 dreaming | 模型编辑/全文重写 | 官方拒用 LoCoMo 口径 | 文件读取，1–3s 级（社区估） | 客户端存储 / 本地 |
| Zep / Graphiti | 时序知识图谱 | 增量入图 + 边失效 | **写入侧** validity window | LongMemEval 90.2%、LoCoMo 94.7%（自报，GPT-5.4） | 87–104ms p50 | 云/BYOC；SOC 2 Type II、HIPAA BAA |
| Mem0 | 事实条目 + 属性图（Pro） | LLM 抽取 + ADD/UPDATE/DELETE | **检索侧** reader 判定 | LongMemEval 94.4%、LoCoMo 92.5%（自报，2026-04 算法，~6.8–7K token/查询） | 180ms / 0.148s p50（托管） | Apache-2.0 可自托管；SOC 2 Type I |
| Letta | OS 式三层（core/recall/archival）+ git 追踪块 | Agent 自编辑 + sleep-time | 覆盖式 / Agent 判断 | LongMemEval 83.2%（第三方口径） | 取决于工具调用轮次，1–3s 级 | 开源自托管；锁定深 |
| LangMem | 语义/情景/程序三分 | Hot path + background | 规则 + LLM | LoCoMo 78.05% | 17.99s p50（p95 59.82s） | LangGraph 原生库 |
| AgentCore Memory | 事件流 + 四类长期策略 | 异步提取/整合/反思 | 整合侧去重更新 | 未公开 | 检索 ~200ms | AWS 托管 |

> **口径警告（重要）**：Mem0 的 49% 与 94.4%、Zep 的 63.8% 与 90.2% 都曾在不同时点、不同 reader 模型 / judge / 检索深度下被引用，网上大量对比文章混用了新旧两组数据。2026-09 之后的可靠说法是「两家自报都在 90%+，**排序不可判定**」。本表数字仅用于说明各家量级，**不可作为本项目的选型依据**。

---

## 2. 从盘点提炼的六条架构定律

**定律 1：热/冷分层 + 异步冷路径巩固，是全行业的收敛形态。** OpenAI（Dreaming）、Anthropic（离线 dreaming）、AWS（异步提取 20–40s）、腾讯云（四层金字塔）都走向「在线只取少量热记忆、后台异步整理长记忆」。反证也已出现：专为百万级长对话设计的 BEAM 基准显示，即使上下文最大的模型，在「矛盾消解」上仍吃力——「无限扩上下文」不成立。

**定律 2：谁决定「记什么」，没有免费午餐。** 后台抽取器（Mem0、AgentCore）一致性好、省 token、可横向扩展，但「什么值得记」的判断与 Agent 推理脱钩；Agent 自主（Letta、Claude）透明可审计、能自我演化结构，但强依赖模型判断力，且带来更多工具调用与不可控的记忆膨胀。**前者牺牲可调试性，后者牺牲一致性。**

**定律 3：矛盾在哪里解决，决定读时成本与可审计性。** 写入侧（Zep validity window、AWS 整合去重）读时便宜、可审计，但需要更强的图/整合逻辑；检索侧（Mem0 2026 版改为 additive extraction + reader 判定）写入简单、精度高，但把判断负担转给模型与检索深度。**受监管、事实随时间演变的场景选写入侧；消费级个性化选检索侧。**

**定律 4：表示形式决定建设成本。** 摘要省 token 但失真；条目易检索但缺关系；图谱能多跳与时效推理，但建设成本约为纯向量 RAG 的 2 倍（图谱 12–16 周 vs 向量 6–8 周上线）。微软 GraphRAG 研究：多实体关系型查询上图检索完整性 86% vs 纯向量 57%——**差距只在「需要沿关系行走」时出现**，文档问答场景纯向量仍占优。

**定律 5：亚 200ms 是产品手感红线。** 社区普遍把亚 200ms 视为「原生感」与「在加载」的分界。热路径分层参考：工作记忆 <1ms、进程内/Redis 缓存 <5ms、向量 20–100ms、情景 50–200ms、程序 5–50ms；冷路径 LLM 反思合成 800–3000ms、写入 500–2000ms。Hindsight 的高分正是靠额外 800–3000ms 的 reflect 步换来的——典型的「精度买来的延迟」。

**定律 6：治理是 2026 年真正的决策变量，也是所有方案的空白。** 记忆写入是**持久化攻击面**：一条被注入的「事实」会长期影响后续所有会话。删除时必须连带处理索引、摘要与派生推断——OpenAI 提供溯源与摘要页编辑、Anthropic 提供文件级 diff，**其余多数方案仍是空白**。多 Agent/多租户必须按 `actorId`/namespace 作用域隔离。自动推断的心理画像在 GDPR 下风险高。

---

## 3. 评测：榜单已成熟，但都只是代理指标

| 基准 | 考察重点 |
|---|---|
| LoCoMo | 超长对话单跳/多跳/时序/开放域问答，行业事实标准 |
| LongMemEval-S（ICLR 2025） | 500 题、六类记忆能力，含「该拒答时能否拒答」 |
| DMR | 大规模历史对话召回，Zep 论文主基准 |
| AMB（2026） | 真实场景（个人对话、Agent 轨迹、时间敏感知识），开放可复现 |
| BEAM | 百万级长对话，专测矛盾消解 |

两个公认陷阱：

1. **跑分与生产脱节**——LoCoMo 测「对话记忆」，真实 Agent 面对的是「轨迹记忆 + 业务数据」，榜单冠军未必生产最优。
2. **自评不可比**——reader 模型、judge、检索深度不同即不可排序。

**可行做法**：从自有 trace 里拉 50 条含真实矛盾与时效依赖的样本，测准确率、p50、每查询 token 数。这比再读一周厂商页面更快定案。

---

## 4. 现状事实（已核实，非假设）

### 4.1 本项目已有能力

| 能力 | 位置 |
|---|---|
| 短期记忆（Redis + AgentScope `AgentState`，48h TTL，20 条上限） | `MemoryConfiguration.java:28-37`、`MemoryProperties.java:8-14`、`AgentRuntime.compactHistory` `AgentRuntime.java:126-156` |
| 会话锁 + 轮次栅栏 + 请求键绑定 + 生成超时 + SSE 心跳 | `ConversationServiceImpl.java:137-192`、`TurnTransactionServiceImpl.java:56-149` |
| 事务边界（独立 bean + `@Transactional`） | `TurnTransactionServiceImpl.java:55/112/139` |
| 孤儿轮次回收（分布式锁 + 定时调度） | `TurnSweeperImpl`、`SchedulingConfiguration` |

### 4.2 AgentScope 2.0.5 自带长期记忆原语（**现有技术方案未覆盖**）

以下全部由 `javap` 对 `agentscope-core-2.0.5.jar` 反编译核实。

**4.2.1 契约接口**

```java
public interface io.agentscope.core.memory.LongTermMemory {
    Mono<Void>   record(List<Msg> msgs);   // 写入
    Mono<String> retrieve(Msg msg);        // 检索
}
```

**core 包内没有任何 `LongTermMemory` 实现类**（`io/agentscope/core/memory/` 下只有 `LongTermMemory`、`LongTermMemoryMode`、`LongTermMemoryTools`、`StaticLongTermMemoryHook`、`Memory`、`InMemoryMemory`、`StateBackedMemory`、`AgentStateMemoryView`）。**框架只给契约，持久化必须自建。**

**4.2.2 三种模式与默认值**

```java
public enum LongTermMemoryMode { AGENT_CONTROL, STATIC_CONTROL, BOTH }
```

`ReActAgent$Builder` 默认 `longTermMemoryMode = BOTH`（字节码 `getstatic LongTermMemoryMode.BOTH; putfield`），默认 `longTermMemoryAsyncRecord = false`。

**4.2.3 装配逻辑**（`ReActAgent$Builder.configureLongTermMemory(Toolkit, AtomicReference<ReActAgent>)`）

- `mode == AGENT_CONTROL || mode == BOTH` → `toolkit.registerTool(new LongTermMemoryTools(longTermMemory))`
- `mode == STATIC_CONTROL || mode == BOTH` → `new AgentStateMemoryView(Supplier<ReActAgent>)` 作为 `Memory`，并 `hooks.add(new StaticLongTermMemoryHook(longTermMemory, memoryView, asyncRecord))`

**⚠️ 直接后果**：本项目 Agent 当前**没有任何工具**（`AgentConfiguration.java:46-63` 只配了 `model` + `stateStore`）。一旦调用 `.longTermMemory(...)`，默认 `BOTH` 会**自动给模型注册两个记忆工具**，ReAct 循环会多出工具调用轮次——延迟与成本变化，且模型获得**不可控的记忆写入能力**。若要接框架，必须显式 `longTermMemoryMode(STATIC_CONTROL)`。

**4.2.4 `StaticLongTermMemoryHook` 的真实行为**

- 监听 `PreCallEvent` 与 `PostCallEvent`（`onEvent` 分派到 `handlePreCall` / `handlePostCall`）。
- **PreCall（召回与注入）**：`getInputMessages()` → `extractLastUserMessageIndex` 取**最后一条 USER 消息** → `longTermMemory.retrieve(msg)` → 过滤空串 → 注入。注入方式（`lambda$handlePreCall$1` 字节码）：
  1. `LongTermMemoryTools.wrap(retrieved)` 包装；
  2. 构造 `Msg.builder().role(MsgRole.USER).name("long_term_memory").content(TextBlock(wrapped))`；
  3. `new ArrayList<>(原 inputMessages)` 复制后**追加到末尾**；
  4. `preCallEvent.setInputMessages(newList)`。

  **两点结论**：① 注入是**调用级**的，只改本次 `PreCallEvent`，**不写 `Memory`、不进 `AgentState`、不会被持久化到 Redis**——符合「召回结果不得写回原始历史」的要求；② 但注入的身份是 **USER 角色、位置在用户提问之后**，模型难以区分「这是系统提供的记忆」与「这是用户本轮说的话」。

- **PostCall（写入）**：`memory.getMessages()`（`AgentStateMemoryView`，即当前 `AgentState` 的全部上下文）→ `longTermMemory.record(list)`。**实现方拿到的是整段对话（含助手回复），抽取与筛选责任完全在实现方。**
- **失败语义**：`record` 失败只 `log.warn("Failed to record to long-term memory: {}")` 并 `Mono.just(event)`——**不失败、不上抛**。`retrieve` 失败走 `onErrorResume`，同样不中断主链路。
- **异步模式**（`asyncRecord=true`）：`record(...).subscribeOn(ASYNC_RECORD_SCHEDULER).contextWrite(...).onErrorResume(...).subscribe()` —— **fire-and-forget，无持久化、无重试、进程退出即丢**。

**4.2.5 `LongTermMemoryTools` 与包装模板**

`recordToMemory(String, List<String>)` / `retrieveFromMemory(List<String>)`（关键词 `String.join` 拼接后作为查询）。返回给模型的文案包括 `"Successfully recorded to long-term memory"`、`"No relevant memories found"`、`"Error retrieving memory: …"`。

`wrap(String)` 的模板（常量池原文）：

```text
Below is content retrieved from the long-term memory associated with the current user, Please extract useful information from it in the context of the current conversation.
<long_term_memory>
{content}
</long_term_memory>
```

**4.2.6 可用的注入点**

`MiddlewareBase`（接口，默认方法）提供：`onAgent` / `onReasoning` / `onActing` / `onModelCall` / **`onSystemPrompt(Agent, RuntimeContext, String) → Mono<String>`**。

`ModelCallInput` 是 **record**（`messages()` / `tools()` / `options()` / `model()`），要改消息必须复制后构造新实例传给 `next`——可行但较重。

`RuntimeContext` 提供 `get/put(String|Class)`、`getExtra()`、`builder().put(...)`——**调用级传参可行**，现有技术方案「把快照放进调用级 RuntimeContext」成立。

**4.2.7 RAG 原语（未使用）**

`io.agentscope.core.rag.Knowledge`（`addDocuments` / `retrieve(String, RetrieveConfig)`）、`RAGMode{GENERIC, AGENTIC, NONE}`、`GenericRAGHook`、`KnowledgeRetrievalTools`。本项目 pom 无 embedding / 向量库依赖，未接入。

**4.2.8 未被引用的扩展包**

`.m2` 中存在但 pom 未引用：`agentscope-extensions-jdbc` 2.0.4（`JdbcAgentStateStore` / `JdbcDistributedStore` / `JdbcStore`）、`agentscope-harness` 2.0.1（`MemoryFlushManager`、`MemoryConsolidator`、`ConversationCompactor`、`CompactionConfig`、`MemoryMaintenanceMiddleware`、`MemoryFlushMiddleware`）。harness 这一套是**短期记忆压缩/巩固**，不是长期记忆，但 `MemoryConsolidator` 值得后续评估。

### 4.3 前置缺口

| 缺口 | 证据 | 影响 |
|---|---|---|
| **无认证，固定单用户** | `ConversationServiceImpl.java:88` `FIXED_USER_ID = "agent-learning-user"` | 长期记忆按账号隔离无从谈起；这是**首版必须先解决**的前置项 |
| 无 embedding / 向量库依赖 | `pom.xml` 无相关 artifact | 语义检索路线当前不可用（除非引入） |
| Agent 无工具 | `AgentConfiguration.java:46-63` | 框架 `AGENT_CONTROL` 模式会凭空多出工具调用 |
| 长期记忆类型未定义 | 无相关表/类 | 需先定「记什么」再定「怎么存」（定律 2） |
| 提取模型未定义 | `AgentProperties.java:7-15` 只有 chat 模型 | 抽取需要独立模型配置（可用同一 endpoint 不同 model） |

---

## 5. 核心概念定义与归属

| 术语 | 定义 | 归属 | 与相似术语的区别 |
|---|---|---|---|
| **短期记忆** | 同一 session 内供模型续聊的上下文，保存在 Redis `AgentState`，48h TTL、20 条上限 | 已有（`AgentRuntime`） | 生命周期随 session；不跨会话 |
| **长期记忆** | 跨 session、跨实例可复用的用户级知识 | 本期新增 | 与短期记忆的边界是**是否跨会话**，不是「是否持久化」——短期记忆也持久化到 Redis |
| **记忆条目（memory item）** | 一条可独立召回、可独立更正/删除的最小记忆单位 | 本期新增 | 摘要（summary）是多条条目的有损压缩；条目是原子的 |
| **记忆键（memory key）** | 条目的稳定标识，如 `response_language` | 本期新增 | 与业务主键不同：键表达「这是哪一类记忆」，值表达「具体是什么」 |
| **候选（candidate）** | 抽取模型输出、尚未通过校验与合并的中间结果 | 本期新增 | 候选**不是**记忆；未通过校验不得进入召回 |
| **有效记忆（valid memory）** | 已提交、可被召回的条目 | 本期新增 | 「有效」包含授权状态与版本，不是「存在即有效」 |
| **授权代数（consent generation）** | 用户每次暂停/清空/手动修改都会递增的版本号 | 本期新增 | 用来拦住**在途的旧后台任务**把已删除的值写回来；与乐观锁 version 不同，它表达的是用户意图变更 |
| **巩固（consolidation / dreaming）** | 离线回看历史、纠错、合并重复、重建表示 | 本期新增（后台） | 与**短期压缩**的区别见 §6.1 |
| **召回（recall）** | 按本轮问题从有效记忆中选取条目 | 本期新增（在线） | 召回 ≠ 注入：召回是选取，注入是放进模型输入 |
| **注入（injection）** | 把召回结果放进本轮模型请求 | 本期新增（在线） | 注入必须是**调用级**的，不得写回 `AgentState` |
| **派生索引** | 由有效记忆派生出的检索结构（向量索引、摘要页） | 本期不做 | 定律 6：删除记忆时必须连带清理派生索引，否则索引会重新变成事实来源 |

---

## 6. 易混淆机制对比

### 6.1 短期压缩 vs 长期巩固 vs RAG 知识

| | 短期压缩 | 长期巩固 | RAG 知识 |
|---|---|---|---|
| 目的 | 腾出上下文窗口 | 跨会话沉淀可复用知识 | 回答「世界上有什么」 |
| 时机 | 每轮完成后 | 成功后异步 / 离线 | 查询时 |
| 原文是否改写 | 是（丢弃早期轮次） | 否（原始问答保留在 `turn`） | 否 |
| 产物 | 裁剪后的 `AgentState` | 记忆条目 | 文档片段 |
| 消费方 | 下一轮模型调用 | 后续任意会话的召回 | 本轮模型调用 |
| 本项目现状 | 已有（`compactHistory`） | 待建 | 未接入 |

### 6.2 框架 `STATIC_CONTROL` 注入 vs 自建 `onSystemPrompt` 注入

| | 框架 STATIC_CONTROL | 自建 onSystemPrompt |
|---|---|---|
| 注入身份 | **USER 角色**消息，`name=long_term_memory`，追加在用户提问**之后** | 系统提示词，语义优先级高于用户消息 |
| 是否写回状态 | 否（只改 `PreCallEvent`） | 否（只改本次请求的 system prompt） |
| 本轮用户明确要求能否覆盖记忆 | **不确定**：同为 USER 角色且记忆在最后，可能压过用户本轮要求 | 可以：系统提示词可写明「本轮明确要求优先」 |
| 记忆投毒面 | 记忆内容与用户原话同角色同位置，模型难以区分来源 | 记忆在系统层，来源边界清晰 |
| 失败语义 | 只 warn，不中断 | 自行决定（建议同样不中断，记指标） |
| 实现成本 | 低（实现 `LongTermMemory` 即可） | 中（需自己写中间件 + 读路径） |

**建议**：偏好类记忆走 `onSystemPrompt`；框架的 `LongTermMemory` 契约只作为**写入侧**的统一入口（见 §7.3）。

### 6.3 三种写入可靠性

| 方式 | 可靠性 | 代价 |
|---|---|---|
| 框架同步 `record` | 高（在本轮链路内完成） | 拖慢本轮完成时间，模型故障会阻塞收尾 |
| 框架异步 `record`（`longTermMemoryAsyncRecord=true`） | **低**：fire-and-forget，`subscribe()` 无持久化，进程退出即丢 | 不阻塞 |
| **事务外盒**（推荐） | 高：与业务提交同事务登记任务，后台领取、重试、租约接管 | 需要任务表 + 调度器 + 幂等提交 |

### 6.4 写入侧 vs 检索侧矛盾解决

| | 写入侧 | 检索侧 |
|---|---|---|
| 代表 | Zep validity window、AWS 整合 | Mem0 2026（additive + reader 判定） |
| 读时成本 | 低 | 高（把判断交给模型） |
| 可审计性 | 强（每条事实有有效期） | 弱 |
| 适用 | 事实随时间演变、受监管 | 消费级个性化 |

**本项目选写入侧**：固定键的结构化偏好天然可以按 `(user_id, memory_key)` 定位并比较版本，不需要向量相似度（定律 4 的成本论证 + 定律 3 的可审计性）。

---

## 7. 选型建议

### 7.1 推荐形态

**「结构化条目 + MySQL 事实来源 + 事务外盒异步巩固 + 按键精确召回 + 系统提示词注入」**，不引入向量库、图数据库、独立消息中间件。

理由对应定律：

- 定律 1（热/冷分层）：在线只做一次按键读（MySQL 主库，`<5ms` 量级），远低于 200ms 红线；整理全部放后台。
- 定律 2（谁决定记什么）：**首版选「后台抽取器 + 严格白名单」**，不选 Agent 自主。本项目 Agent 无工具，且产品要求「只有用户明确、可长期复用的声明和纠正才适合记」——这本质是**受限分类**问题，不是开放抽取问题。Anthropic 的 Pokémon 实验说明「让模型自己决定写多少」在当前模型能力下风险很高。
- 定律 3（矛盾位置）：写入侧。固定键可按版本比较，不依赖相似度。
- 定律 4（表示形式）：条目级、无关系、无时效多跳 → 图谱与向量都是纯成本。
- 定律 6（治理）：自建结构化表反而最容易做对「删除连带清理」——没有派生索引就没有清理盲区。

### 7.2 为什么不选向量检索 / 图谱（量化理由）

| 判据 | 本项目情况 | 结论 |
|---|---|---|
| 记忆规模 | 每用户少量固定键（4 类偏好起步） | 向量检索的收益为负；行业共识是「检索到无关情境比没有记忆更糟」 |
| 是否需要沿关系行走 | 否 | 图谱优势只在多跳关系查询出现（86% vs 57%），本项目无此需求 |
| 建设成本 | 图谱 12–16 周 vs 向量 6–8 周 | 首版都不该背这个成本 |
| 依赖 | pom 无 embedding / 向量库 | 引入即新增运维面与故障模式 |
| 治理 | 派生索引是删除盲区 | 无索引 = 无盲区 |

**重新评估触发条件**（写进方案，避免以后拍脑袋）：当出现「大量自由文本事实」「跨项目经历」「需要多跳关系推理」三者中任意一项时，按第一部分的不同检索方案重新评估。

### 7.3 与框架 `LongTermMemory` 的关系：**实现契约，但不用它的注入与写入时机**

这是本稿最关键的一个决策，给出依据：

| 框架能力 | 用不用 | 理由 |
|---|---|---|
| `LongTermMemory` 接口（`record`/`retrieve`） | **实现它** | 作为长期记忆的统一 SPI，便于将来替换后端；也便于将来切到 `AGENT_CONTROL` 做对照实验 |
| `longTermMemoryMode(STATIC_CONTROL)` 的**注入** | **不用** | 注入为 USER 角色且在提问之后（§4.2.4），与「本轮明确要求优先」「来源边界清晰」冲突；改用 `onSystemPrompt` |
| `StaticLongTermMemoryHook` 的**写入时机** | **不用** | PostCall 同步会拖慢本轮；异步是 fire-and-forget，进程退出即丢（§6.3），不满足多实例可靠性 |
| `LongTermMemoryTools`（`AGENT_CONTROL`） | **首版不用** | 会给无工具的 Agent 凭空加工具轮次，且模型自主写入不可控 |

**结果**：`record(List<Msg>)` 由后台任务在**事务外盒**驱动时调用（而不是由 Hook 在 PostCall 调用）；`retrieve(Msg)` 由自建中间件在 `onSystemPrompt` 里调用。这样契约保留、时机自控。

> ⚠️ 若将来改用框架 Hook：必须显式 `longTermMemoryMode(STATIC_CONTROL)`，否则默认 `BOTH` 会注册记忆工具。

### 7.4 三条框架不给、必须自己做的

1. **写入的持久化保证**：事务外盒（同事务登记任务）+ `FOR UPDATE SKIP LOCKED` 领取 + 租约 + 重试 + 幂等提交（校验授权代数）。
2. **可观测性**：框架的 `record`/`retrieve` 失败只 `log.warn`，**没有指标**。必须自建：队列最老任务年龄、提炼成功率、重试次数、拒绝/失败分类、召回条数与耗时。
3. **治理**：删除连带清理、来源标注（用户原话 vs 模型推断）、PII 过滤、审计轨迹。框架层完全没有。

### 7.5 分期建议

| 期 | 内容 | 依赖 |
|---|---|---|
| **M4.0 前置** | 认证接入（替换 `FIXED_USER_ID`）、长期记忆类型与白名单定稿、提取模型配置 | 阻塞项 |
| **M4.1** | 记忆表 + 事务外盒 + 后台整理 + 按键召回 + `onSystemPrompt` 注入 + 管理面板（查看/手动设置/暂停/清空）+ 指标 | M4.0 |
| **M4.2** | 冲突与边界加固：授权代数拦住在途任务、同键乱序写入、删除源会话、清空与在途竞争、跨账号隔离 E2E | M4.1 |
| **M4.3（可选）** | 引入第二类记忆（跨会话任务摘要/情景记忆），届时重新评估是否需要向量检索 | M4.2 + 触发条件 |

---

## 8. 触发机制与时机

| 环节 | 由谁触发 | 频率 | 同步/异步 | 幂等键 | 失败语义 |
|---|---|---|---|---|---|
| 读取长期记忆 | `ConversationServiceImpl.askStream` 在通过身份、会话归属、幂等判断后 | 每轮一次 | 同步（模型调用前） | 无（读操作） | 读失败 → 用默认值 + 记指标，**不阻断问答** |
| 登记整理任务 | `TurnTransactionServiceImpl.completeTurn` 同一事务 | 每成功轮次一次 | 同步（与业务同事务） | `(user_id, source_turn_id)` 唯一 | 登记失败 → **本轮不发 `done`**（宁可失败也不静默丢任务） |
| 轻量筛选 | 登记前 | 每轮 | 同步 | — | 筛选只决定「是否值得整理」，**不决定是否保存** |
| 领取任务 | 后台调度器 | 固定间隔 | 异步 | 租约令牌 | 抢不到 → 跳过（多实例正常现象，不打日志） |
| 抽取候选 | 领取后 | 每任务一次 | 异步 | 任务 ID | 瞬时错误有界重试；租约到期其他实例接管 |
| 校验 + 合并 + 提交 | 后台 | 每任务一次 | 异步（短事务） | 任务 ID + 授权代数 + 版本 | 提交前必须**再次确认**任务存在、租约归属、授权代数、启用状态；旧持有者无法提交 |
| 手动设置/暂停/移除/清空 | 管理面板 | 用户操作 | 同步 | 面板并发版本 | 版本过期 → 409，提示刷新，**不静默覆盖** |

**必须点破的因果**：靠模型主动调用记忆工具（`AGENT_CONTROL`）**一定会漏**——用户没说「记住」就不写。所以后台抽取 + 严格白名单是兜底主路径，显式操作是确定性路径，两者并存。

**三个不同的用户承诺**（不可混为一谈）：已经展示了回答 ≠ 接受了整理请求 ≠ 真正保存了记忆。因此产品上不能对用户说「已记住」，除非同步提交成功。

---

## 9. 边界：本期不做什么

1. **不做向量检索、不做知识图谱、不引入独立消息中间件**（理由见 §7.2；重新评估触发条件已写明）。
2. **不做全量对话总结、不做会话摘要入库**——那是短期压缩的范畴（§6.1）。
3. **不开放任意自由文本长期事实**——首版限定可识别类别，白名单不是提炼准确率的替代品。
4. **不缓存长期记忆正文**——每用户少量固定键，MySQL 主库读取足够；缓存会引入「事实来源」歧义。
5. **不启用框架 `AGENT_CONTROL` 模式**——模型不获得记忆写入能力。
6. **不清理已有聊天原文**——清除长期记忆不改写历史与已返回答案；已送到模型的请求不能撤回。
7. **不做租户级（组织级）记忆**——账号维度先行，租户维度另行评审。
8. **不做容量证明**——本地运行结果不代替压测结论。

---

## 10. 需要你决策的五个问题

| # | 问题 | 选项 | 本稿倾向 |
|---|---|---|---|
| 1 | 首版记忆类型范围 | 现有产品稿的 4 类偏好 / 更少 / 更多 | 维持 4 类，先跑通闭环 |
| 2 | 认证接入方式 | Spring Security OIDC + Spring Session JDBC / 其他现有认证 | 按公司既有认证来，不自造 |
| 3 | 注入位置 | `onSystemPrompt`（本稿建议）/ 框架 `STATIC_CONTROL` | `onSystemPrompt` |
| 4 | 抽取模型 | 与问答同 endpoint 不同 model / 独立配置 | 独立配置项，便于降级与成本控制 |
| 5 | 是否实现 `LongTermMemory` 契约 | 实现但不用其注入与写入时机 / 完全绕过 | 实现，保留替换与对照能力 |

---

## 11. 验收与评测方法

**功能 E2E（双实例 + 共享 MySQL/Redis + 可控身份与模型）**

- 正常链路：A 完成对话 → 后台整理 → B 在新会话的**实际模型请求**中带上记忆（必须验证到模型请求层，不是只看数据库）。
- 故障链路：A 提交后进程退出 → 任务被另一实例接管；同键乱序写入以较新有效值为准；清空与在途任务竞争；删除源会话取消未完成任务；失败与重放不重复建任务；跨账号访问被拒。
- 回归：短期记忆、SSE、首问重试、历史接口、孤儿回收、会话锁互斥。

**质量评测（不依赖厂商榜单）**

从自有 trace 构造 50 条样本，必须包含**真实矛盾**（用户改口）、**时效依赖**（时间推移后事实变化）、**跨会话回调**。指标：准确率、p50 延迟、每查询 token 数。**不要**用 LoCoMo/LongMemEval 的公开分数替代自有评测（§3 的两个陷阱）。

**上线关注项**

问答首字延迟、提炼队列最老任务年龄、重试与失败分类、召回条数与耗时。以默认关闭的功能开关灰度；回退时关闭登记、消费与召回，保留已提交数据与认证。

---

## 附：本稿事实来源

- **AgentScope 2.0.5 相关结论**：全部由本地 `agentscope-core-2.0.5.jar` 反编译（`javap`）核实，含 `LongTermMemory` / `LongTermMemoryMode` / `LongTermMemoryTools` / `StaticLongTermMemoryHook` / `ReActAgent$Builder.configureLongTermMemory` / `MiddlewareBase` / `ModelCallInput` / `RuntimeContext` / `PreCallEvent` / `PostCallEvent`。
- **本项目代码结论**：附文件行号，见 §4.1、§4.3。
- **商用产品结论**：来自公开资料检索（OpenAI 官方博客 2026-06-04、Anthropic 记忆框架 2026-11、AWS/腾讯云官方文档、Gartner 上下文平台定义 2026-08-13 为一手来源；Mem0/Zep/Letta/LangMem 精度数字均为厂商自报或第三方转述，**口径不同不可排序**，用于决策前须自行复现）。
