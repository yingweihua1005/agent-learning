# agent-learning 短期记忆缺陷修复实施报告（dirty 标记 / 裁剪放弃静默）

- 日期：2026-12-12
- 分支：`stage2`（`main`/`stage2`/`stage3` 同指 `ae8ec02`），叠加上午未提交的 token 预算改动
- **状态：已实施并验证**。B+C 保留；A 在实施后的 E2E 中**被证伪并已撤销**，全过程如实记录于 §2
- 关联文档：`docs/短期记忆方案对比-三工程-2026-12-12-v2.html`

---

## 0. 结论速览

| 缺陷 | 原判断 | 最终处置 |
|---|---|---|
| 缺陷 1：dirty 标记死循环 | 「拒绝路径未清标记」是根因，要修 A+B | **根因判断被推翻**。真正根因是 rebuild 产物不受 token 约束；**B 单独即解除死循环**。A 已撤销 |
| 缺陷 2：裁剪放弃静默 | 补 WARN + 指标（C） | **已实施**，两类放弃原因分开计数 |
| 缺陷 3：state 长度为 0 | 待查 | **已排除**，验证脚本 zsh 键名假阳性 |

**验证结果**：21 个单测全绿；单实例与双实例（8083+8084，共享 MySQL+Redis）E2E 均通过；跨 Pod「拒绝 → 另一 Pod 恢复」链路通过。

---

## 1. 术语与机制边界（先分清，避免混淆）

| 机制 | 目的 | 触发时机 | 是否改写原文 | 产物 | 失败/异常时 |
|---|---|---|---|---|---|
| **dirty 标记**（`state-dirty:{sessionId}`） | 标记「Redis 短期状态**可能不可信**，下轮必须从 MySQL 重建」 | `beginStateWrite`：进入临界区后、调用模型前打；`finishStateWrite`：**提交+裁剪都成功后**清 | 否 | Redis 单键，值=本轮锁 token | 残留 → 下轮强制 rebuild |
| **`restoreState` rebuild** | 用 MySQL `SUCCEEDED` 轮次重建 Redis 状态 | 每轮进入临界区后、调用模型前 | 否（整体替换 Redis 状态） | Redis `agent_state`（+`:ver`+`:_keys`） | CAS 冲突 → 上抛 → 409 |
| **`compactHistory`** | 把 Redis 历史压到「消息条数 + token」双上限内 | 改为**每轮进入前 + 成功后**各一次 | 是（丢弃最早的完整问答轮） | 裁剪后的 `agent_state` | 放弃裁剪 → WARN + 指标（本次修复） |
| **`TokenBudgetMiddleware`** | 调用模型前对整包输入做准入 | `onReasoning`，模型调用前 | 否 | 无 | fail-closed：返回错误流，**不调用 `next`** |
| **`TurnSweeper`** | 回收孤儿 `RUNNING` 轮次 | 定时 | 否 | DB turn 状态 | — |

一句话区分：**dirty 标记管「能不能信 Redis」，rebuild 管「不信时怎么重建」，compactHistory 管「重建/沿用的历史有多大」，准入中间件管「这一轮到底发不发」。**

---

## 2. 缺陷 1：根因判断被 E2E 推翻（最重要的一节）

### 2.1 初始判断（已作废，保留推理链以便复盘）

原判断的因果链：

```
第 N 轮：beginStateWrite 打 dirty 标记
        ↓
TokenBudgetMiddleware 超限 → Flux.error，模型未调用
        ↓  【原判断：Redis 状态本轮一字未写】
failureChunk → markTurnFailed，标记未清
        ↓
第 N+1 轮：rebuild=true → 从 MySQL 按【条数】全量重建（不受 token 约束）
        ↓
重建产物更大 → 再次超限 → 死循环
```

原方案据此设计 **A（修复）**：用「是否观察到首个 AgentScope 事件」判定「Redis 是否被写脏」，零事件就在 `doFinally` 清标记。当时还特意排除了「枚举异常类型」的做法，认为按副作用观测更通用。

现场留存证据（会话 `a732bc0f`）支持「输入放大」这一环：同阈值 200 下，两次失败分别是 295 / 453 token。

### 2.2 E2E 证伪：`saveStateAfterCallFailure` 在失败路径仍保存状态

实施 A+B+C 后跑 E2E，A **未按预期生效**——token 拒绝后 dirty 标记仍然存在（预期 0，实际 1）。追查 SDK 与实测状态：

| # | 事实 | 证据 |
|---|---|---|
| 1 | AgentScope 有专门的 `saveStateAfterCallFailure(CallExecution, Throwable)` | `javap -p ReActAgent.class` |
| 2 | 该方法字节码：仅对**中断异常**跳过保存；其余异常一律 `saveStateToSession()` 后再传播原异常 | `javap -c`：偏移 0-11 判 `containsInterruptedException`，否则 12-33 调 `saveStateToSession(...).then(Mono.error(t))` |
| 3 | 保存失败时打 WARN `Failed to persist agent state after a call failure`，不吞原异常 | 同方法 `lambda$saveStateAfterCallFailure$2` |
| 4 | **实测**：干净会话第 1 轮成功后 ver=2、dirty=0；第 2 轮超长提问被拒后 **ver=3、dirty=1** | 会话 `5c9da750-8143-46b4-9b3b-8c8e40b065ce` |
| 5 | **实测**：拒绝后 Redis 状态 `context` 从 2 条变 3 条，末尾是那条 347 字符的超长 USER，**没有对应 ASSISTANT** | 同上，`GET agent_state` 反序列化 |

**结论**：「模型未被调用 ⇒ Redis 状态未被写」是错误前提。AgentScope 在 `onReasoning` 之前就把本轮提问追加进 state；中间件返回错误后，失败路径仍把这份**半轮状态**持久化。因此 dirty 标记在拒绝路径留存是**正确行为**，A 想清掉它反而是错的——会让下一轮沿用带悬空 USER 的脏上下文。

**A 的全部改动已撤销**：删除 `stateTouched` 观测、`shouldFinishStateWrite` 判定、`doFinally` 里的清标记分支；测试改为锁定「失败/取消一律不清标记」的回归语义。

### 2.3 真正的根因与修复 B

死循环有两个环节，只有第二个是真问题：

1. ~~拒绝后标记残留~~ —— 标记残留是对的，因为状态确实被写脏了。
2. **rebuild 产物按消息条数取、不受 token 预算约束** —— 这才是输入放大的来源。修复：**在 `restoreState` 之后立刻 `compactHistory`**（B-1，每轮进入前都裁，顺带自愈配置调小后的存量状态）。

落点：`ConversationServiceImpl.askStream`，`restoreState(...)` 之后、同一把会话锁内：

```java
boolean rebuild = lock.beginStateWrite(dirtyKey(sessionId), dirtyTtl());
agentRuntime.restoreState(FIXED_USER_ID, sessionId, rebuild, () -> loadRecentAgentContext(sessionId));
// 恢复之后必须再裁剪一次：rebuild 按条数从 MySQL 重建，不受 token 预算约束；
// 不裁剪的话下一轮会沿用超预算状态，形成「拒绝 → 重建 → 更大 → 再拒绝」。
agentRuntime.compactHistory(FIXED_USER_ID, sessionId);
```

**为什么这样能解除死循环**：重建/沿用后的历史一定被压进 `max-history-tokens`，第 N+1 轮的输入不再因重建而膨胀。单轮自身超预算时仍会被准入拒绝，但那是确定性失败（`retryable=false` 已正确表达），用户精简输入即可，不是循环。

### 2.4 修复前后行为矩阵

| 终止路径 | 状态写回 | dirty 标记 | 理由 |
|---|---|---|---|
| 正常完成 | `saveStateToSession` + 裁剪 | `commitAnswer` 提交成功后清 | 唯一清除点 |
| token 准入拒绝 | **`saveStateAfterCallFailure` 仍写半轮状态** | **保留** | 下轮必须 rebuild 丢弃悬空 USER |
| 模型生成中途出错/超时 | 同上 | 保留 | 可能有半轮状态 |
| 客户端断开 | `onCallCancelled` 保存 | 保留 | 同上 |
| 前置失败（restoreState/裁剪抛异常） | 可能已 CAS 写入 | 保留 | 保守 |

---

## 3. 缺陷 2：裁剪放弃静默 → 修复 C

### 3.1 现状事实

| # | 事实 | 证据 |
|---|---|---|
| 1 | 找不到满足预算的 USER 起点时返回 `context.size()`，语义是「放弃裁剪」 | `AgentRuntime.java` `messagesToDropForTokenBudget` |
| 2 | 调用方据此 `newStart >= context.size()` 直接 `return`，原无 WARN、无指标 | `AgentRuntime.compactHistory` |
| 3 | 实测裁剪后 262 token > 预算 120（超 118%） | 对比报告 v2 §5.2 |
| 4 | 原 `AgentRuntime` 未注入 `MeterRegistry` | 原 `AgentRuntime.java` 字段区 |

### 3.2 实施内容

- 新增 `@Resource private MeterRegistry meterRegistry;`，`@PostConstruct init()` 注册三个 Counter（与 `RedisLockService.init()` 同构）。
- 同一个指标名 `agent.memory.compaction`，用 `result` 标签区分：
  - `trimmed`：丢弃了至少一条历史消息；
  - `skipped_token_unsatisfiable`：最近一轮自身就超预算，怎么裁都不达标（预期行为，但必须可见）；
  - `skipped_no_user_boundary`：上下文里找不到 USER 起点（上下文畸形，需告警）。
- 两个放弃分支各打一条 WARN，带 `userId`/`sessionId`/`messages`/`tokens`/`maxHistoryTokens`/`excessByCount`/`excessByTokens`。

**指标范围决策**：只补 `agent.memory.compaction` 系列，**未**追加对比报告 §5.4 建议的 `agent.token.rejected`（中间件超限计数）——中间件天然位于准入点，计数价值高但属独立缺口，避免在本次修复里扩大改动面。若后续补，落点明确：`TokenBudgetMiddleware.onReasoning` 超限分支。

---

## 4. 缺陷 3：已排除（验证脚本假阳性）

| 项 | 事实 |
|---|---|
| 原始观察 | 8085（3000/300）某会话 6 轮全 SUCCEEDED，但 `agent_state` 的 `STRLEN=0`、`:ver` 为 nil |
| 复核对象 | 会话 `1e89eb8f-81f3-41ac-b2fa-57dadd7131f8`（MySQL：6 轮、6 条 SUCCEEDED） |
| 复核结果 | `EXISTS=1`、`TYPE=string`、`STRLEN=4276`、`:ver=10`、`TTL≈47.8h`；载荷 `context` 含 6 条消息、USER/ASSISTANT 严格交替 |
| 假阳性根因 | 验证脚本在 **zsh** 下用 `".../$sid:agent_state"` 拼键，zsh 把 `$sid:a` 解析为参数修饰符（`:a` = 取绝对路径），键名被改写 |
| 自我复现 | 首次复核同样踩中（7 个会话全部误报为空），改用 `"${sid}:agent_state"` 后全部正常 |
| 对评分影响 | 评分不变（agent-learning 5.6） |

**固化纪律**：① shell 拼接含 `:` 的 Redis 键必须写 `${var}`；② 「数据缺失」结论必须用 `EXISTS`/`TTL` 交叉验证，不能只看 `STRLEN`。

---

## 5. 验证结果

### 5.1 单元测试（21 个，全绿）

| 测试类 | 用例数 | 覆盖 |
|---|---|---|
| `TokenCounterTest` | 6 | tiktoken 精确计数、多消息累计 |
| `TokenBudgetPropertiesTest` | 4 | 配置校验 |
| `TokenBudgetMiddlewareTest` | 3 | fail-closed、enabled=false 透传、`next` 未调用 |
| `AgentRuntimeCompactionTest` | 4 | 落 USER 边界、token 双约束、**两类放弃计数 + WARN** |
| `ConversationServiceImplStateWriteTest` | 4 | **失败/取消一律不清标记**、锁必释放（A 撤销后的回归防线） |

### 5.2 单实例 E2E（8083，200/120，共享 MySQL+Redis）

会话 `3470da37-…`：

| 轮次 | 操作 | 结果 |
|---|---|---|
| 1-2 | 短问答 | `done`，ver 2→4，dirty=0 |
| 3 | 418 token 超长提问 | `error`、`retryable=false`、零 delta；**ver 4→5、dirty=1**（证实失败路径仍写状态，A 判据错误） |
| 4 | 换短问题 | `done`；ver 5→9、**dirty=0**；context 收敛为 2 条（超长 USER 已被 rebuild 丢弃）；**死循环未发生** |

### 5.3 双实例 E2E（8083 + 8084，共享 MySQL+Redis）

同一会话跨 Pod 交替：

| 轮次 | 实例 | 操作 | 结果 |
|---|---|---|---|
| 5 | 8084 | 短问题 | `done`，ver=11，dirty=0 |
| 6 | 8084 | 超长提问 | `error`，ver=12，**dirty=1** |
| 7 | **8083** | 短问题（跨 Pod 接管） | `done`，ver=16，**dirty=0** |

跨 Pod 的 rebuild + 裁剪 + 标记清除链路一致，无实例本地状态依赖。

---

## 6. 不做什么 / 边界

- **不改 dirty 标记的两阶段语义**（先打后清），清除点仍唯一：提交 + 裁剪都成功。
- **不改 `TokenBudgetMiddleware` 的 fail-closed** 与 `retryable=false`。
- **不引入 LLM 摘要压缩**、不动 `FIXED_USER_ID`、不改 `maxHistoryMessages` 偶数校验。
- **不清理验证残留数据**（MySQL 多个验证会话、Redis state 键与 dirty 键），除非明确要求。
- token 超限是确定性失败：单条输入自身超预算时裁剪必然放弃，属预期，不追求「自动成功」。

---

## 7. 风险与回滚

| 风险 | 等级 | 缓解 / 结论 |
|---|---|---|
| ~~失败路径误清标记~~ | 高 | **A 已撤销**，回归测试锁定「失败/取消不清」 |
| 每轮多一次 `getVersioned`（必要时一次 CAS 写） | 低 | 正常路径 `toDrop<=0` 不写；仍在会话锁内 |
| `compactHistory` 在锁内抛异常 → 前置失败 409 | 低 | 与现有 `restoreState` 冲突语义一致，不新增错误码 |
| `MeterRegistry` 新依赖 | 低 | `@Resource` + `@PostConstruct`，与 `RedisLockService` 同构；单测用 `SimpleMeterRegistry` |
| 指标标签基数膨胀 | 低 | 固定 3 个 `result` 值，无动态标签 |

**回滚粒度**：B 在 `ConversationServiceImpl`，C 在 `AgentRuntime`，互相独立；A 已完全回退，无残留代码。

---

## 8. 编码规范自查

- 新增/修改的每个方法均有方法级 Javadoc（含 `@Override`），说明链路位置、入参/返回语义、边界与降级。
- 关键分支（失败路径不清标记的理由、rebuild 后必须裁剪的理由、两类放弃原因）均有中文行内注释说明**为什么**。
- 依赖注入统一 `@Resource` 字段注入；Counter 注册在 `@PostConstruct`。
- 业务服务保持「接口 + impl」，未新增无接口 service。

---

## 9. 本次决策记录

| 决策点 | 结论 |
|---|---|
| B 选型 | B-1：每轮进入前裁剪（可自愈存量超预算状态） |
| 指标范围 | 只补 `agent.memory.compaction` 三类；`agent.token.rejected` 留后续独立批 |
| 单测形态 | A 撤销后不再需要包级纯函数；改为行为级回归断言（失败/取消不清标记） |
| 数据清理 | 不清理验证残留 |
| 实施顺序 | A+B+C 一次做完 → E2E 证伪 A → 撤销 A → 全量回归 + 双实例 E2E |

**最重要的教训**：「模型是否被调用」不等于「Redis 状态是否被写」。AgentScope 在失败路径也会保存状态，任何基于「副作用观测」的推断都必须用 SDK 字节码 + 实测状态双重确认，不能只看调用链表象。
