# M3 方案：同一 session 并发请求的服务端保护

> 目标读者：项目作者本人（学习工业级 Agent 工程）
> 状态：**已实现并通过多实例 E2E 验证**（见 §10 实测结果）
> 适用分支：`main`（= `stage2`，含短期记忆）。`stage1` 的问题单独在 §7 说明，不在本次改动范围。

---

## 1. 本方案要解决什么

前一轮讨论得出结论：前端已经把发送按钮 `disabled`，所以"用户连点"这一类并发在有 UI 的场景基本不成立。但服务端仍然存在四类不受前端控制的并发来源：

| 编号 | 并发来源 | 前端锁为何挡不住 |
|---|---|---|
| C1 | 客户端/网关超时重试、MQ at-least-once 重投 | 自动发生，不经过按钮 |
| C2 | 多端同开（App + 网页）、渠道回调重试、用户连发两条 | 各自独立的 JS 状态 / 独立请求 |
| C3 | 脚本、curl、第三方集成直接打 API | 绕开一切 UI |
| C4 | 多 Pod 部署 | 任何进程内状态都无法跨 Pod 生效 |

结论：**服务端的正确性不能建立在前端"会锁按钮"这个假设上**。本方案给服务端加上自证正确的能力。

---

## 2. 现状事实（已核实，非假设）

以下均基于 `main` 分支代码与 AgentScope 2.0.5 字节码核对，附证据位置。

### 2.1 应用层链路（改动前）

`ConversationServiceImpl.ask()` 是一条**纯串行假设**的链路，全程无锁、无版本校验、无幂等键：

```
ask()
  createRunningTurn()            // 插入 RUNNING 轮次
  restoreStateIfMissing()        // check-then-act
  agent.call()                   // 模型调用
  completeTurn()                 // 条件更新 status=RUNNING → SUCCEEDED
  compactHistory()               // read-modify-write
```

### 2.2 三处具体缺陷

**D1 — `restoreStateIfMissing` 是 check-then-act**
先 `get(...)` 判断 Redis 有没有，没有就从 MySQL 重建并 `save`。两个请求可同时判定"不存在"，各自重建、各自写回。

**D2 — `compactHistory` 是 read-modify-write**
`get` → `context.subList(...).clear()` → `save`，中间无版本比对。请求 A 的压缩可以覆盖请求 B 刚写入的轮次。

**D3 — `insertRunning` 无幂等键**
直接 `save`，无唯一约束保护。`turn` 表的唯一键是 `uk_turn_session_turn_id (session_id, turn_id)`，而 `turn_id` 是服务端每次 `UUID.randomUUID()` 生成的，**重试请求会生成新的 turn_id，唯一键形同虚设**，直接插出两条 RUNNING。

### 2.3 乐观锁被静默关闭（关键）

改动前的 `TtlAgentStateStore` 只实现了 `save` / `get` / `getList` / `exists` / `delete` / `listSessionIds` / `close`，**没有覆盖** `supportsVersioning()`、`getVersioned()`、`saveIfVersion()`。

而 AgentScope 的接口默认实现是（字节码已核对）：

```java
default boolean supportsVersioning() { return false; }
default <T> VersionedState<T> getVersioned(...) { return new VersionedState<>(get(...).orElse(null), -1L); }
default long saveIfVersion(..., long expected) { save(...); return -1L; }   // 无条件覆盖
```

后果链：

1. `ReActAgent.loadOrCreateAgentStateForSlot` 调 `getVersioned`，拿到 `version = -1`
2. `persistAgentStateCas` 判断 `version == -1` → 走 `save()` **无条件覆盖**分支
3. `ConflictPolicy` 完全不生效，默认 `OVERWRITE`

而底层 `RedisAgentStateStore` **本来是支持版本的**：`supportsVersioning()` 字节码 `iconst_1 / ireturn`（返回 true），`saveVersioned` 用 Lua 脚本做 `current ~= expected → return -1` 的真 CAS。**是我们自己的装饰器把这条路关掉了。**

版本键布局：V0 布局下状态键 = `prefix + userId + "/" + sessionId + ":" + stateName`，版本键 = 状态键 + `:ver`，索引键 = `prefix + slot + ":_keys"`。`refresh()` 已经硬编码续期这三类键，与 V0 一致 —— **只要不开 V1 布局，补齐版本方法不会破坏现有续期逻辑**。

### 2.4 框架已经提供的保护（及其边界）

`AgentBase` 有 `callGates`（`ConcurrentHashMap<Object, Mono<Void>>`），`runInContext` 中先算 `callSerializationKey(ctx)`，非 null 则走 `serializeOnKey`，把上一个 gate `then` 新 gate 串起来。

`ReActAgent.callSerializationKey` 返回 `slotKey(userId, sessionId)`。`streamEvents` 走 `buildAgentStream` → `runLifecycle`，**同样经过这个 gate**。

**即：单 JVM、单 Agent bean 内，同 session 的并发 `call()` / `streamEvents()` 已被框架排队串行。**

三个边界（决定了它不能替代分布式锁）：

| 边界 | 说明 |
|---|---|
| 进程内 | `callGates` 是 `AgentBase` 的实例字段，跨 Pod 无效 |
| 单 bean 内 | 每个 `ReActAgent` 实例有独立的 `callGates` 与 `stateCache` |
| 只包住 `agent.call()` | `restoreStateIfMissing`、`compactHistory`、`insertRunning`、`completeTurn` 全部在 gate 之外 |

### 2.5 唯一做对的地方

`TurnRepository.complete()` 和 `fail()` 都用 `eq(Turn::getStatus, "RUNNING")` 做条件更新，重复收口是幂等的。**这部分不要动。**

---

## 3. 方案总览

四项改动，按依赖顺序：

| 编号 | 改动 | 解决的缺陷 | 必要性 |
|---|---|---|---|
| A | 补齐 `TtlAgentStateStore` 的版本方法，启用 `ConflictPolicy` | D2、§2.3 | 必做 |
| B | 会话级 Redis 分布式锁 | C1-C4 全覆盖 | 必做 |
| C | `requestId` 幂等键 + 唯一索引 | D3、C1 | 必做 |
| D | 孤儿 RUNNING 回收 | 进程崩溃遗留 | 建议做 |

A 是"让框架的乐观锁真正生效"，B 是"让同 session 排队"，C 是"让重试不产生重复轮次"。三者互补，缺一不可：

- 只有 A：跨 Pod 的请求会 CAS 冲突失败，但冲突后要重试还是报错需要策略
- 只有 B：锁 TTL 过期或 Redis 抖动时仍可能重叠
- 只有 C：能防重复轮次，但防不住状态互相覆盖

**分层的意义**：B 让冲突在正常路径上不发生（事前防御），A 只是最后兜底（事后检测）。不能因为"有 CAS 兜底"就省略 B——商用级要求冲突在正常路径上不发生，而不是每次都靠 FAIL 报错再重试。

---

## 4. 改动 A：补齐版本方法

### 4.1 精确改动

`TtlAgentStateStore` 新增三个方法，全部委托给 `delegate`：

```java
@Override public boolean supportsVersioning() { return delegate.supportsVersioning(); }

@Override public <T extends State> VersionedState<T> getVersioned(...) {
    VersionedState<T> value = delegate.getVersioned(userId, sessionId, stateName, type);
    if (value != null && value.isPresent()) refresh(userId, sessionId, stateName);   // 只在命中时续期
    return value;
}

@Override public long saveIfVersion(..., long expectedVersion) {
    long newVersion = delegate.saveIfVersion(userId, sessionId, stateName, state, expectedVersion);
    if (newVersion != AgentStateStore.UNVERSIONED) {   // 只有 CAS 成功才续期
        refresh(userId, sessionId, stateName);
    }
    return newVersion;
}
```

**为什么 `saveIfVersion` 要判 `UNVERSIONED` 才续期**：CAS 失败说明有别的写入者刚改过并续过期，此处再续期虽无害，但会让"冲突"这个信号在 TTL 层面被抹平。保持"只在成功路径续期"语义更干净。

### 4.1.1 顺带修掉的一个隐患：续期改为原子

改动前的 `refresh()` 逐个调用 `EXPIRE`，三类键分三次往返。**这有一个真实故障模式**：状态键、版本键、索引键是三个独立的 Redis 键，如果分三次 EXPIRE，进程恰好在中间被杀，就会留下「状态键已过期、版本键还在」的组合。此时 AgentScope 读到状态不存在、期望版本为 0，而 Redis 里的 Lua 脚本 `current_version()` 仍返回旧版本号，CAS 必然失败；配合 `ConflictPolicy.FAIL` 会让这个会话此后每一轮都 409，**永久写不进去**。

改成一段 Lua 脚本一次 EVAL 续期全部三个键。Redis 单线程执行整个脚本，且脚本内的时间取自脚本开始时的缓存值，因此三个键拿到的过期时刻一致，不存在先后偏差。

### 4.2 ConflictPolicy 选型

框架三个取值（字节码已核对行为）：

| 策略 | 冲突后行为 | 适用性 |
|---|---|---|
| `OVERWRITE`（默认） | 读最新版本再无条件写回 + `log.warn` | **不选** —— 静默丢数据正是现在的问题 |
| `FAIL` | 抛 `ConcurrentSessionModificationException` | **采用** —— 暴露冲突并把处理责任交给调用方 |
| `APPEND_MERGE` | `getVersioned` 读回最新，再合并 context | 语义最接近"两个请求都算数"，但合并逻辑复杂、易产生重复消息 |

**选 `FAIL` 的理由**：有改动 B 的分布式锁兜底，CAS 冲突应当是极罕见的异常事件，此时**快速失败并暴露问题**比静默合并更符合工业级做法 —— 合并策略一旦有 bug，产生的脏上下文会污染后续所有轮次且难以排查。

### 4.3 边界：不做什么

- **不开 V1 键布局**。V1 会改变键结构，破坏 `refresh()` 硬编码的续期键（见 §2.3）。
- **不改 `RedisAgentStateStore`**。它是框架 jar 里的类，我们只在装饰器层补齐委托。
- **不在 `AgentRuntime` 里手写版本号**。框架已经提供了 CAS 通道，手写会形成两套并发控制。

---

## 5. 改动 B：会话级 Redis 分布式锁

### 5.1 锁的定义

| 项 | 值 |
|---|---|
| 键 | `agent-learning:lock:session:{sessionId}` |
| 获取 | `SET key {token} NX PX {ttlMs}`，token = `UUID.randomUUID()` |
| 释放 | Lua：`if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) else return 0 end` |
| 租约 | 默认 15s（`agent.concurrency.session-lock-ttl`），到期后锁自动释放 |
| 续期 | 看门狗，周期 = 租约 / 3；累计超过 `session-lock-max-hold`（默认 5m）后停止续期 |
| 拿不到 | 立即返回 HTTP 409，**不排队、不自旋等待** |

**为什么必须用 Lua 校验 token 再删**：如果直接 `DEL`，A 的锁因 TTL 到期被 B 抢到后，A 的 `finally` 会误删 B 的锁，导致两个请求同时持锁。这是分布式锁最经典的坑。

**为什么拿不到就 409 而不是排队等待**：

1. 前端已经有 `disabled` + 排队语义，重复排队只会让请求堆积
2. 明确拒绝能让调用方（尤其是渠道回调、脚本）立刻知道"上一条还没完"
3. 排队会占住 Tomcat 线程，SSE 场景下一次请求可能挂 60s

**为什么租约只有 15s 却要续期**：租约的作用是「防止进程崩溃后永久占死会话」，不是「假设一次问答一定能在租约内跑完」。流式调用挂 60s 以上是常态，如果把租约直接设成 5 分钟，进程崩溃后这个会话就要卡 5 分钟。

**为什么要设最长持有时长上限**：业务卡死（例如模型服务挂住不返回）时，看门狗会无限续期，把这个会话永久锁死。到点后停止续期让锁自然过期，是比"永远持有"更安全的默认。

### 5.2 锁的粒度：锁整轮，不分段

分段锁（只在"读 Redis 状态 → 写 Redis 状态"这几段加锁，模型调用放锁）看起来吞吐更好，但**不采用**：

- `agent.call()` 内部框架自己会多次读写状态（`activateSlotForContext` 加载、每轮迭代后 `persistAgentStateCas`），分段锁无法覆盖这些
- 模型调用期间状态已经"加载到进程内"，此时另一个请求压缩状态会导致两边内存快照不一致
- 对话场景本来语义就是"一问一答"，同 session 串行是产品预期，不是性能缺陷

**代价要写明**：同 session 吞吐降为 1。这是产品语义决定的，不是技术妥协。

### 5.3 锁的覆盖范围

```
askStream()
 ├─ tryAcquire(sessionId)              ← 加锁，失败 → 409
 ├─ try {
 │    幂等检查                          ← 改动 C
 │    createRunningTurn()
 │    restoreStateIfMissing()
 │  } catch { markTurnFailed(); lock.release(); throw }   ← 前置失败立即释放
 └─ return Flux(... doFinally(lock.release))
      ├─ 模型调用
      ├─ completeTurn()
      ├─ compactSafely()                ← doOnComplete
      └─ lock.release()                 ← doFinally，最外层
```

**释放顺序是刻意的**：锁必须在最外层的 `doFinally` 释放，保证 `compactSafely` 先跑完。顺序反了会让压缩变成无锁的 read-modify-write。

**为什么 `finally` 而不是正常路径释放**：模型异常、落库异常、压缩异常、客户端断开都要释放，否则锁会挂到租约到期。

### 5.4 边界：不做什么

- **不加 Redisson**。当前项目已引入 `JedisPooled`（`MemoryConfiguration`），为一把锁引入新依赖不划算。Lua + `JedisPooled.eval` 足够。
  - Redisson 的 `RLock` 绑定线程，而流式场景下加锁在 Tomcat 线程、解锁在 Reactor 事件线程，不是同一个线程，线程绑定的锁实现会在解锁时报「当前线程不持有该锁」。这是自研实现的直接原因。
- **不锁 `listSessions` / `getHistory`**。两者是只读，不涉及状态写入。
- **`deleteSession` 要加同一把锁**。否则删除可能与进行中的轮次交错，出现「turn 被外键级联删掉，但 Redis 状态还在」的组合。

### 5.5 多实例语义

- 锁在 Redis，**跨 Pod 有效**，这是它相对框架 `callGates` 的核心价值
- Redis 不可用时：`tryAcquire` 抛 `LockUnavailableException` → 503。**不做"降级为无锁"** —— 无锁降级等于把并发保护悄悄关掉，比直接失败更危险
- 锁租约到期后另一 Pod 抢到锁 → 两个请求短暂重叠 → 改动 A 的 CAS 会拦住第二个写入

---

## 6. 改动 C：requestId 幂等键

### 6.1 定义

**幂等键**：客户端为"一次用户意图"生成的唯一标识。同一 `requestId` 重复提交多次，服务端只执行一次并返回相同结果。

与 `turnId` 的区别（易混淆，必须分清）：

| 项 | `turnId` | `requestId` |
|---|---|---|
| 谁生成 | 服务端，`UUID.randomUUID()` | 客户端 |
| 作用 | 轮次的对外标识、历史游标 | 幂等去重 |
| 重试时 | **会变**（每次请求新生成） | **不变**（同一次意图） |
| 唯一索引 | `uk_turn_session_turn_id` | 新增 `uk_turn_session_request_id` |

### 6.2 改动清单

**C1 — `QuestionRequest` 新增可选字段**

```java
@Size(max = 64, message = "requestId 长度无效")
@Pattern(regexp = "^[A-Za-z0-9_-]{1,64}$", message = "requestId 只能包含字母、数字、连字符和下划线")
String requestId
```

可选，未传时退化为"无幂等保护"，但不影响现有调用方。字符白名单是因为该值会进唯一索引与日志，避免控制字符污染日志与 SQL 语义。

**C2 — `turn` 表新增列 + 唯一索引（Flyway V3）**

```sql
ALTER TABLE turn ADD COLUMN request_id VARCHAR(64) NULL AFTER turn_id;
CREATE UNIQUE INDEX uk_turn_session_request_id ON turn (session_id, request_id);
```

`NULL` 允许重复（MySQL 唯一索引不约束 NULL），所以历史数据不受影响。

**C3 — 幂等判定放在锁内**

在持有会话锁的前提下先查 `findBySessionAndRequestId`：

| 已有轮次状态 | 行为 | 理由 |
|---|---|---|
| `SUCCEEDED` | 直接返回它的 `answer`，不调用模型 | 真正幂等 |
| `RUNNING` | 409（"同一请求正在处理"） | 正常情况下持锁者就是它，走到这里的唯一可能是锁租约过期后被重试抢到 |
| `FAILED` / `INTERRUPTED` | 允许重试 | 收口时已把 `request_id` 置 NULL 释放槽位 |

**为什么幂等检查必须在锁内**：否则两个相同 `requestId` 的重试会同时判定"不存在"，各自插入一行，靠唯一索引兜底虽然不会写坏数据，但会多出一次无效的模型调用。

**C4 — `insertRunning` 捕获 `DuplicateKeyException`** → 转 409。这是唯一索引作为最后一道防线被触发。

**C5 — 失败/中断时释放 `request_id` 槽位**：`fail()` 和 `interrupt()` 都把 `request_id` 置 NULL。成功完成的轮次**不**释放 —— 重试应该拿到同一个回答。

### 6.3 边界：不做什么

- **不引入 Redis 做幂等**。DB 唯一索引是幂等的唯一真相来源；Redis 幂等键会引入"Redis 丢了 → 重复执行"的漏洞。
- **不做幂等键过期清理**。`turn` 表本来就长期保留，`request_id` 跟着行一起留存即可。

---

## 7. stage1 的问题（不在本次范围）

`stage1` 分支 `AgentConfiguration` 没有设置 `stateStore`，`activateSlotForContext` 走 `stateCache.computeIfAbsent` 分支，状态纯在 JVM 内存，pom 里没有 Redis/MySQL。

所以 stage1 的并发问题**不是**丢失更新，而是：

1. **`agent` 与 `streamingAgent` 是两个独立 `ReActAgent` bean**，各有一份 `callGates` 和 `stateCache`。同一 `sessionId` 分别打 `/api/ask` 和 `/api/ask/stream` → **不互相串行，且上下文完全隔离**。这是 stage1 真实存在的缺陷，与短期记忆无关。
2. **多 Pod 下每个 Pod 一份内存状态**，同会话打到不同 Pod → 上下文各自为政。这是"状态不共享"，不是"并发写坏"。
3. stage1 无 turn 表，**没有**重复 RUNNING、孤儿 RUNNING 问题。

**结论：stage1 的问题是"状态隔离/不共享"（功能缺陷），stage2 才是"状态互相覆盖"（数据损坏）。** 本方案只解决后者。

stage1 已在 `408a8f6` 修复第 1 点（统一为单 Agent + Flux 流式），并已推送。

---

## 8. 改动 D：孤儿 RUNNING 回收

### 8.1 问题

进程在 `agent.call()` 中途崩溃（OOM、Pod 被驱逐），`turn` 行永远停在 `RUNNING`，锁靠租约自动释放，但那一轮请求的收口动作永远不会执行，历史页上会留下一个永远"处理中"的轮次。

### 8.2 方案

`TurnSweeper` 定时扫描 `status = 'RUNNING' AND created_at < NOW() - INTERVAL {超时}` 的行，置为 `INTERRUPTED`（`turn` 表的 CHECK 约束已允许这个值），同时释放 `request_id` 槽位。

**多实例要求（强制）**：扫描任务必须先抢分布式锁 `agent-learning:lock:turn-sweep`，保证多 Pod 下只有一个实例执行。抢不到锁直接跳过——这是多实例下的正常现象，只计数不打日志，避免噪音。

**调度注册方式**：用 `SchedulingConfigurer` 显式注册而不是 `@Scheduled` 注解。`@Scheduled(fixedDelayString = "1m")` 只接受毫秒数或 ISO-8601 时长字符串，写 `1m` 会在启动时抛 `NumberFormatException`；显式注册可以直接把 `Duration` 交给调度器。

**边界**：

- 超时阈值必须 > 锁的最长持有时长，否则会把正常进行中的轮次误杀。由 `ConcurrencyProperties` 的启动校验强制为至少 1.5 倍。
- 扫描锁的租约（60s）刻意远大于扫描动作本身的耗时（秒级）：作用是「某个 Pod 抢到锁后立刻崩溃，一分钟内其他 Pod 就能接手」。
- 不做"自动重跑失败轮次"。只标记状态，重试由客户端决定。

---

## 9. 错误码映射

| 异常 | HTTP | 语义 |
|---|---|---|
| `ConversationNotFoundException` | 404 | 会话不存在或不属于当前用户 |
| `IllegalArgumentException` / 校验失败 | 400 | 参数非法 |
| `SessionBusyException` | 409 | 同会话已有轮次在处理，或同一 requestId 正在处理 |
| `ConcurrentSessionModificationException` | 409 | 乐观锁冲突（最后防线被触发） |
| `LockUnavailableException` | 503 | Redis 不可用，fail-closed |

**为什么 409 而不是 503**：409 是业务上的正常状态冲突，调用方应等上一条完成后再试；503 是可恢复的临时故障，调用方应退避重试。

**流内 `error` 事件带 `retryable` 标记**：乐观锁冲突（`true`）可以原样重试，模型故障（`false`）重试也可能失败。混成同一句文案，调用方无法判断该不该重试，只能盲目退避。

---

## 10. 实测结果（多实例 E2E）

起 4 个实例共享同一 MySQL + Redis，端口 8081/8082（直连）、8084（经 TCP 代理连 Redis，用于模拟 Redis 故障）。

| 编号 | 场景 | 预期 | 实测 |
|---|---|---|---|
| V1 | 单实例正常问答 + 多轮上下文 | 与改动前一致 | ✅ `start` → 6×`delta` → `done`，第二轮正确引用上一轮 |
| V2 | **跨 Pod** 同 session 并发（8081 + 8082 同时发） | 一个 200，一个 409 | ✅ 8081 拿到 200 并流式完成，8082 返回 409 |
| V3 | 同 `requestId` 重试 2 次 | 返回同一 answer，`turn` 表只有一行 | ✅ 两次都返回 `好的，我记住了：蓝色大象42。`，表中仅 1 行，日志记录「命中幂等键」 |
| V4 | 同 `requestId` **跨 Pod 并发** | 一个 200，一个 409，一行记录 | ✅ 8081 完成，8082 409，表中 1 行 |
| V5 | 绕过锁制造 CAS 冲突（外部篡改版本号） | 抛冲突 → `error` 事件 | ✅ 返回 `{"retryable":true,"message":"会话状态已被其他请求修改，请重试"}`，轮次落 FAILED、request_id 已释放、Redis 状态已清除 |
| V6 | 手动 `SET` 锁键不删，再发请求 | 409；删除会话也 409；释放后恢复 | ✅ 8081/8082 均 409，DELETE 返回 409，DEL 锁键后恢复 200 |
| V7 | Redis 挂掉（切断 TCP 代理） | 问答与删除 503，**不降级为无锁** | ✅ 问答 503、删除 503；只读历史接口仍 200（不依赖锁） |
| V8 | 孤儿 RUNNING 回收 | 置 INTERRUPTED；多 Pod 只有一个执行 | ✅ 9 秒内回收，`request_id` 已释放；仅 Pod A 执行，Pod B 抢不到锁跳过，Pod D 因 Redis 断开失败 |
| V9 | 回归：前置错误路径 | 404/400 保持 | ✅ 会话不存在 404、非 UUID 400、空 question 400、非法 requestId 400、不传 requestId 正常 |
| V10 | 跨 Pod 上下文 | 8081 提问，8082 能引用 | ✅ 「暗号是：蓝色大象42。」 |
| V11 | 客户端断开 | 锁立即释放 | ✅ `doOnCancel` → `doFinally` 链路正常，锁 PTTL = -2 |
| V12 | 锁最长持有时长兜底 | 到点停止续期，锁自然过期 | ✅ 12:28:19 加锁 → 12:33:19 停止续期（5 分钟整），锁已过期 |

**观测指标实测**（`/actuator/metrics`）：

- `agent.session.lock{result=acquired}` = 23
- `agent.session.lock{result=busy}` = 2
- `agent.state.conflicts` = 1
- `agent.turn.orphan{result=expired}` = 1

---

## 11. 已知边界（不修，如实记录）

| 项 | 说明 |
|---|---|
| 模型服务挂住不返回 | 客户端断开后，Tomcat 不一定能立刻感知（模型请求阻塞在 HTTP 读），锁会一直持有到 `session-lock-max-hold` 到期。这是有意的兜底：主动放锁会让另一个请求进来重叠执行。**实测已验证兜底按设计生效（V12）** |
| 同 session 吞吐降为 1 | 产品语义决定，见 §5.2 |
| 409 是新增对外行为 | 前端已适配：409/503 显示为提示而非错误，`error` 事件按 `retryable` 区分文案 |
| Redis 成为硬依赖 | 已经是了（`MemoryConfiguration` 启动时 `jedis.ping()`，Redis 挂了应用起不来） |

---

## 12. 变更清单

### 新增

| 文件 | 职责 |
|---|---|
| `concurrency/RedisLockService.java` | 分布式锁服务：`tryAcquire` / `releaseKey`，Lua 校验 token 释放。**关键设计点：token 校验、fail-closed、指标计数** |
| `concurrency/SessionLock.java` | 持有凭证。**关键设计点：不绑定线程（加解锁跨线程）、释放幂等、先停续期再删键** |
| `concurrency/LockRenewal.java` | 看门狗续期任务。**关键设计点：任务能自己停自己、吞掉全部异常（否则 `scheduleAtFixedRate` 会静默停止调度）** |
| `concurrency/StateConflictMetrics.java` | 把框架的 `getStateConflictCount()` 暴露成 Gauge。**关键设计点：用 Gauge 而非 Counter，因为计数所有权在框架手里** |
| `exception/SessionBusyException.java` | 拿不到锁时抛出 → 409 |
| `exception/LockUnavailableException.java` | Redis 不可用 → 503 |
| `config/ConcurrencyProperties.java` | 锁租约 / 最长持有 / 孤儿阈值 / 扫描间隔 + 启动校验。**关键设计点：强制孤儿阈值 ≥ 1.5 倍最长持有时长** |
| `config/SchedulingConfiguration.java` | 显式注册孤儿回收任务。**关键设计点：用 `SchedulingConfigurer` 而非 `@Scheduled`（后者不接受 `1m` 写法）** |
| `service/impl/TurnSweeper.java` | 孤儿回收任务。**关键设计点：扫描器自身的分布式锁** |
| `db/migration/V3__add_turn_request_id.sql` | `turn` 表加 `request_id` 列 + 唯一索引 |

### 修改

| 文件 | 改动 |
|---|---|
| `config/TtlAgentStateStore.java` | 新增 `supportsVersioning` / `getVersioned` / `saveIfVersion` 三个委托方法；`refresh()` 改为 Lua 原子续期。**关键设计点：打通被关掉的乐观锁、消除「状态键过期而版本键仍在」的永久 409 组合** |
| `config/AgentConfiguration.java` | `ReActAgent.builder()` 显式设置 `conflictPolicy(ConflictPolicy.FAIL)` |
| `config/MemoryConfiguration.java` | 注册 `ConcurrencyProperties` |
| `agent/AgentRuntime.java` | `restoreStateIfMissing` / `compactHistory` 改用 `getVersioned` + `saveIfVersion`，冲突时抛 `ConcurrentSessionModificationException`。**关键设计点：把两处 read-modify-write 收成 CAS** |
| `service/impl/ConversationServiceImpl.java` | `askStream` 加锁 + 锁内幂等检查；前置失败立即释放锁；`doFinally` 释放锁；`deleteSession` 加同一把锁；`onErrorResume` 区分乐观锁冲突与模型故障 |
| `repository/TurnRepository.java` | `insertRunning` 加 `requestId`；`fail` / `interrupt` 释放 `request_id` 槽位；新增 `findBySessionAndRequestId`、`expireOrphans` |
| `entity/Turn.java` | 新增 `requestId` 字段 |
| `dto/QuestionRequest.java` | 新增可选 `requestId`（带字符白名单校验） |
| `controller/ApiExceptionHandler.java` | 新增 `SessionBusyException` → 409、`ConcurrentSessionModificationException` → 409、`LockUnavailableException` → 503 |
| `resources/application.yml` | 新增 `agent.concurrency.*` 与 actuator 暴露配置 |
| `resources/static/index.html` | 提交时带 `requestId`；409/503 显示为提示；`error` 事件按 `retryable` 区分文案 |
| `pom.xml` | 新增 `spring-boot-starter-actuator` |

### 明确不动

- `TurnRepository.complete()` —— 已有 `status=RUNNING` 条件更新，幂等正确
- `RedisAgentStateStore` —— 框架 jar 内，只在装饰器层补齐
- `stage1` 分支 —— 见 §7
