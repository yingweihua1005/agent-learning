# 长期记忆方案复核：ai-cs-platform 与 agent-learning stage3

评审范围：`ai-cs-platform` 本地 `main@43d8c59` 的代码、OpenSpec 设计和历史验证报告；`agent-learning` 的 [stage3 评审方案](technical-design.md)。后者仍处在设计阶段。本文是静态复核，没有运行测试、查询正在运行的数据库或验证生产部署配置；文中的默认行为按项目配置文件判断。

## 1. ai-cs-platform 的总体设计

`ai-cs-platform` 做的是客服场景的**自然语言长期记忆**。例如保存「用户最喜欢藏青色」，换会话问「我上次说喜欢什么颜色」时，即使没有出现“藏青色”这个词，也能按语义找回相关记忆。它允许稳定偏好、约束或画像事实以自然语言写入，并从已结束的聊天里生成摘要和少量持久记忆。

这套能力由平台接管。主 `HarnessAgent` 禁用 SDK 文件式记忆工具、禁用 `MEMORY.md` 自动注入，注册自研的 `memory_save`、`memory_search` 和召回中间件。MySQL 的 `long_term_memory` 是长期记忆事实源；`session_summary` 单独保留会话蒸馏结果。ES 保存带文本和 embedding 的派生索引，用它返回候选记忆 ID；Redis 继续负责短期 AgentState、后台任务协调和临时召回 ID 传递。当前召回代码检索的是长期记忆索引，没有把 `session_summary` 直接当作可召回记录。

入口：[HarnessAgentRuntime 装配](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/agent/HarnessAgentRuntime.java:272)、[长期记忆和会话摘要表](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/resources/db/migration/V1__init.sql:140)。

## 2. 写入：主对话主动保存，以及会话关闭后补提炼

**主对话主动保存。** 用户表达稳定偏好后，主 Agent 可以在生成回答的工具循环中自主调用 `memory_save(content)`，不要求用户说“请记住”。这是回答期间的工具调用，没有等待轮次在 MySQL 变成 `SUCCEEDED`。工具身份来自平台传入的 `RuntimeContext`，模型不给租户或用户 ID。存储服务检查开关、空内容和已知 PII 模式，先向 MySQL 插一条 `ACTIVE + embedding_status=PENDING` 的记忆，然后同步调 embedding、upsert ES，最后标记 `DONE`。向量化或索引失败时保留 MySQL 记录、回报“已记录，稍后生效”，并交后台补偿。该路径记为 `MANUAL`，这里指**模型实时写入**，不是用户通过管理面板手动编辑。

**会话关闭后蒸馏。** 显式关闭 API 只把会话置为 `CLOSED`。后台也能把持续空闲的会话自动关闭，当前源码配置默认空闲 10 分钟、每 60 秒扫描。Job 从 MySQL 读取关会话的 `SUCCEEDED` 问答，按预算截取最近内容，调用小模型产生结构化摘要和默认最多 3 条记忆。记忆经过过滤后走同一存储服务，来源为 `DISTILL`；摘要单独落 `session_summary`。这条链路不等待客户端回答结束后的网络事件，触发边界是业务上关闭的会话，也不等同于每个成功轮次都蒸馏。

**补偿属于索引维护。** 后台扫描 MySQL 中 `PENDING/FAILED` 的记忆并重做 embedding 和 ES upsert；两个后台 Job 各自用 Redis 固定 TTL 的租约互斥。ES 文档 ID 使用 MySQL 的记忆 ID，因此重推同一行不创建新的 ES 文档，但这不是对业务内容的去重。

入口：[MemoryTools](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/memory/MemoryTools.java:51)、[LongTermMemoryService 写主库与 ES](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/service/LongTermMemoryService.java:89)、[SessionDistillationService](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/service/SessionDistillationService.java:165)、[默认配置](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/resources/application.yml:209)。

## 3. 读取：先召回 ID，再回主库组装模型请求

进入主 Agent 的 `onReasoning` 时，中间件取最近一条用户文本，去掉输入包装标签，把查询做 embedding。ES 在 kNN 中前置过滤 `tenant_id`、`user_id`、`ACTIVE` 和未过期条件，默认取 5 个候选 ID。**当前实现是纯向量 kNN**，没有看到当前路径把 BM25 和向量结果混合，也没有看到最小相似度阈值。候选 ID 再回 MySQL 批量取正文，包装为本次推理的 synthetic 消息。`memory_search` 提供可由模型主动调用的补充召回，复用同样的 embedding、ES 和 MySQL 路径。

主 Agent 将召回 ID 临时放 Redis，提交轮次时写入 `turn.recalled_memory_ids`，前端的只读 `GET /api/memory` 可显示历史记忆和最近一轮命中。运行期召回遇到 ES 或 embedding 异常时，正常路径是略过这次长期记忆注入；配置为启用长期记忆时，启动仍检查相关配置和依赖。直接接管为专用领域 Agent 的路径停用了记忆工具，不能把主 Agent 的接入范围表述成所有领域 Agent 都已拥有一样的长期记忆链路。

入口：[MemoryRecallMiddleware](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/memory/MemoryRecallMiddleware.java:65)、[EsLtmStore kNN](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/memory/EsLtmStore.java:171)、[MemoryController](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/controller/MemoryController.java:22)、[领域 Agent 边界](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/agent/HarnessAgentRuntime.java:441)。

## 4. 已实现的优势与需要补强的现状

### 可以借鉴的做法

这套架构有实码和历史 E2E 支撑：MySQL 与 ES 分工明确，索引损坏时原始记忆不丢失；语义召回在字面不同的情况下可以找回用户偏好；会话蒸馏和实时入库共用一个长期记忆写服务；召回留痕便于分析模型是否因某条记忆而改变答案。仓库 [M2 测试报告](/Users/yingweihua/WorkBuddy/ai-cs-platform/openspec/changes/r1-core-agent-loop/test-report-m2.md:18)记录了跨会话和跨实例召回、索引补偿、过期/停用的索引侧过滤，以及 ES 故障下的降级；[M3 报告](/Users/yingweihua/WorkBuddy/ai-cs-platform/openspec/changes/r1-core-agent-loop/test-report-m3.md:25)记录了会话蒸馏、恢复重试及双实例摘要唯一。报告明确标注了多条相关性排序和换模型后全量重建的未验证边界，这里不把历史报告外推成全部生产场景已验证。

### 代码评审发现

1. **业务记忆合并与索引幂等是两回事。** 两个写入口都向 `long_term_memory` 插入新的自增 ID，表里没有按来源轮次、类别或规范化内容做唯一约束；当前未看到合并、纠正或内容去重。ES 的 `_id=memory_id` 只保证重推同一数据库行不重复。实时保存和会话蒸馏可以各写一次同一偏好；摘要唯一键也不能防住「部分记忆已经落库、摘要还没置 DONE」后的任务重试。见 [行插入逻辑](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/service/LongTermMemoryService.java:90) 和 [蒸馏提交顺序](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/service/SessionDistillationService.java:212)。
2. **MySQL 回表应承担最终的归属和有效性验证。** 当前 `getByIds()` 只按候选 ID 查询，MyBatis 租户拦截器补 `tenant_id`，没有再次核对 `user_id`、`ACTIVE` 和过期；查询也没有按 ES 的候选 ID 顺序重排。正常路径由 ES 过滤，但索引滞后时状态可能与主库不同。若把这条链路移植到新工程，承接候选时应重新查归属和当前有效版本，并保持实际注入顺序，留痕应记录真正入模的 ID。见 [回表代码](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/service/LongTermMemoryService.java:170)。
3. **蒸馏过滤了长期记忆写入，摘要落库仍需复核。** 循环把不合格候选排除在 `accepted` 之外，但最终摘要 JSON 序列化的是原始 `parsed` 对象，其中仍包含原 `memories` 数组。若某个候选含被拒写的信息而摘要正文通过检查，该候选仍可能进入 `session_summary.summary_json`。这是代码路径上的风险，未现场复现或查询历史数据。修正方式是只持久化经过校验的产品数据，同时补覆盖「摘要正文合格、单条候选被拒」的回归。见 [候选过滤和摘要序列化](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/service/SessionDistillationService.java:188)。
4. **固定租约及补偿重试还需要故障验证。** 后台两类扫描用带 TTL 的全局锁，持有期间没有看到续期或逐条提交时验证当前令牌；批次超过租期时，另一实例可开始扫描。索引补偿每次固定传 `attempt=1`，因此按默认上限 3 配置持续失败时，这条路径不会按注释累计到 3。另一个待核对点是实时保存传给 `sourceTurnId` 的参数实际来自 session ID，蒸馏传的是 `null`，不能把现有字段视为可靠的源轮次追溯。见 [索引补偿](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/memory/MemoryCompensationJob.java:62)、[蒸馏租约](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/memory/SessionDistillationJob.java:67) 和 [实时记忆来源参数](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/memory/MemoryTools.java:55)。

另需区分「后台代码支持某个状态」和「用户可以买到这个功能」：当前记忆 Controller 暴露的是只读列表，未在这条链路看到用户自助修改、暂停或删除的接口；表里的 `status`、`expires_at` 和 ES 删除方法不等于已交付用户遗忘功能。

## 5. 和 stage3 拟案的客观比较

| 对比点 | ai-cs-platform 当前实现 | stage3 当前评审方案 |
| --- | --- | --- |
| 首版能力范围 | 自然语言偏好、稳定事实、会话摘要；支持语义召回 | 固定类别偏好和受控技术栈；不覆盖自由文本事实与会话摘要 |
| 自动写入时机 | 主 Agent 工具循环实时写；另有会话关闭后蒸馏 | 成功轮次和待整理任务同事务登记；后台提取。只有面板明确操作走同步写 |
| 正文和索引 | MySQL 确认记录，ES 提供 kNN；有索引失败补偿 | MySQL 一份有效记录，按用户和类别召回；Redis 继续用于原有短期状态 |
| 去重与纠正 | 当前以追加为主；同一个 MySQL ID 的 ES 文档幂等 | 按用户和记忆键合并，同键水位和手动优先有明确规则 |
| 用户控制 | 已有查看、索引状态和召回命中留痕；记忆开关为平台配置 | 计划按账号默认关闭，支持修改、暂停和清空；旧任务不得把删除值写回来 |
| 性能与故障 | 召回需 embedding、ES、DB 和用于留痕的 Redis 操作；实时保存也会等待向量化尝试 | 固定小窗口只需 MySQL 查询；自动提取不占回答首字路径，代价是异步生效与范围较窄 |
| 当前验证状态 | 已接入，仓库有跨会话、跨实例、补偿和降级 E2E 记录 | 仅评审文档，未开发、未验收 |

## 6. 对比结论与项目决策

如果产品要的是**少量可编辑的默认偏好**，stage3 当前方案是合适的小范围商用设计：一份有效记录、覆盖规则清楚、低依赖，尤其适合验证跨实例一致性与用户控制。不能把它描述成等价于 `ai-cs-platform` 的通用长期记忆；例如没有预先定义“喜欢的颜色”这类字段时，不能保证记住并回答自由形式的问题。

如果产品要的是**用户用自然语言讲过的稳定事实能被跨会话按语义找回**，则沿用 `ai-cs-platform` 的 **MySQL 事实源 + ES 派生索引** 更符合这个能力目标。这时 ES 应列入 Stage 3 的正式选型，召回评分与延迟需用真实案例对比验证。可以保留 stage3 拟案的「成功轮次事务登记 → 后台提取」；不必同时把主模型实时写工具、会话结束摘要、后台 ES 重建等能力全部纳入一期。首版若引入自由文本，要先确认合并策略、两阶段有效性校验、纠错与删除、索引补偿以及有代表性的召回质量验收。

**我的建议**：保留固定偏好的精确读取，并用一个具体产品例子决定是否扩项——如果「在 A 说我喜欢藏青色，在 B 问我上次喜欢什么颜色」必须过验收，就把自然语言事实召回作为本阶段的明确需求，选 MySQL＋ES，复用参考架构但不照搬现有追加和补偿实现。如果这个例子不在本阶段验收，保持当前方案，ES 作为下一阶段已评估的搜索方案即可。报告不改变现有 stage3 产品范围或技术决策。
