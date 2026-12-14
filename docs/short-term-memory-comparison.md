# ai-cs-platform 与 agent-learning 短期记忆实现对比

**结论**：`ai-cs-platform` 的主客服 Agent 更擅长延续长会话，并具备真实租户隔离和历史双实例测试证据。`agent-learning` 的最近问答恢复和并发提交保护更加明确，适合继续作为纯问答工程的现有基础。两边各有需要验证的商用边界。

| 核查项目 | ai-cs-platform | agent-learning |
| --- | --- | --- |
| 案例版本 | `fix/m2-memory-correctness`，`43d8c59`，AgentScope Java 2.0.4 | `stage3` 与 `stage2` 同为 `ae8ec02`，AgentScope Java 2.0.5 |
| Agent 与身份 | 主链使用 `HarnessAgent`，以真实 `tenantId:userId` 和会话键定位状态，混合路由给并发领域分支子会话键 | 使用 `ReActAgent`，分会话保存状态，用户目前固定为 `agent-learning-user` |
| 平时如何读取 | AgentScope 从共享 Redis 加载该会话的 `AgentState`，将历史与新问题一起提供给模型 | 同样优先加载 Redis 状态，应用在调用前检查是否需要恢复 |
| MySQL 历史的作用 | `turn` 存储业务问答。输入审核会取近期轮次。生成主链没有将历史 `turn` 重建为 `AgentState` 的路径 | `turn` 存储业务问答。Redis 状态缺失或上次写入未确认时，从最近成功轮次恢复模型上下文 |
| 控制上下文长度 | 主 Harness 路径在推理前估算对话 token。默认 32,000 触发摘要，保留约 8,000 token 的近期原文。摘要质量有守卫，但估算阈值和压缩结果仍有限制 | 成功落库后裁剪 Redis 状态，默认保留 20 条历史消息，纯问答时通常为最近 10 轮。保留原文，早期内容直接退出上下文 |
| 状态生命周期 | 所读主链未配置短期 `AgentState` 的应用级 TTL。24 小时配置属于摘要失败计数 | 滑动 TTL 默认 48 小时。读取或写入可续期，过期后下次可从 MySQL 恢复近期成功对话 |
| 跨实例同会话并发 | Redis 会话租约默认 60 秒，按令牌解锁。`turn` 状态条件更新保护同一轮次的收口 | Redis 续租和所有权检查，MySQL `active_turn_id` 校验当前执行轮次，AgentScope 显式启用版本冲突失败，应用恢复与裁剪也使用版本条件写入 |
| 流式断开 | 客户端断开后停止向连接写数据，后台仍可继续生成并保存。显式取消是另一条路径 | 正文流已订阅时，断开会尝试取消生成并记为 `INTERRUPTED`，保留待恢复标记。首帧阶段另有清理缺口 |
| 已有验证 | 仓库有压缩守卫单测和历史 M4 真实模型、共享后端、双实例测试报告，记录了跨实例接续通过及摘要后细节丢失 | 核查版本没有找到受版本控制的自动化测试用例或可核验的同等双实例报告 |

## 1. 正常请求如何记住上一轮

两个项目都传入本轮用户问题和 `RuntimeContext`。AgentScope 根据用户与会话定位 Redis 中的 `AgentState`，把会话历史与本轮问题一起组装成模型输入，然后保存更新的运行状态。测试页面读取的 MySQL 聊天记录和模型实际使用的上下文各有用途。客服平台还会从 MySQL 给输入审核取近期内容，该路径用于审核。 [AgentScope Java 文档](https://github.com/agentscope-ai/agentscope-java/blob/main/docs/v2/en/docs/building-blocks/agent.md)

`ai-cs-platform` 的客服身份贯穿业务会话与 Agent 运行时。主客服和单领域路径可共享主会话键，混合请求给子 Agent 使用独立键。摘要守卫明确挂在主 Harness，领域 Agent 共享状态存储，现有装配未给每个领域 Agent 注册同一守卫。 [HarnessAgentRuntime.java](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/agent/HarnessAgentRuntime.java:498) [DomainAgentRegistry.java](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/agent/DomainAgentRegistry.java:175)

`agent-learning` 的 Redis 状态命中时复用快照。状态缺失或发现未确认的写入时，从 MySQL 取最近的 `SUCCEEDED` 轮次，按时间顺序恢复用户和助手原文，然后执行本轮。这样即使 Redis 里的单个会话键过期，刷新后的用户也能继续问最近话题。整个 Redis 服务不可用时，会话锁也无法取得，现有实现无法借 MySQL 继续对话。 [ConversationServiceImpl.java](/Users/yingweihua/WorkBuddy/agent-learning/src/main/java/com/ai/agentlearning/service/impl/ConversationServiceImpl.java:169) [AgentRuntime.java](/Users/yingweihua/WorkBuddy/agent-learning/src/main/java/com/ai/agentlearning/agent/AgentRuntime.java:77)

## 2. 长会话的控制方式

`ai-cs-platform` 的主 Harness 在推理前对较老的内容做模型摘要，保留近期原文。应用检查摘要是否有效及压缩是否达到约 30%，不通过时保留原上下文。默认连续 3 次失败后暂停自动压缩，失败计数键有效期默认 24 小时。这个机制有额外模型调用成本，收缩率只能判断大小。历史测试就记录了一次压缩通过后丢失产品型号和价格。压缩阈值基于估算，系统消息、工具和输出空间仍需纳入完整预算。 [GuardedCompactionMiddleware.java](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/agent/memory/GuardedCompactionMiddleware.java:112) [压缩配置](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/resources/application.yml:243) [M4 测试记录](/Users/yingweihua/WorkBuddy/ai-cs-platform/openspec/changes/r1-core-agent-loop/test-report-m4.md:99)

`agent-learning` 在业务轮次成功后，按历史消息数量在完整问答边界裁剪 Redis。10 轮很长的问答仍可能超出模型输入预算，而且本轮新问题在上轮裁剪完成后才进入模型。`maxCompletionTokens` 限制输出，输入仍需要单独按模型预算控制。 [AgentRuntime.java](/Users/yingweihua/WorkBuddy/agent-learning/src/main/java/com/ai/agentlearning/agent/AgentRuntime.java:126) [AgentConfiguration.java](/Users/yingweihua/WorkBuddy/agent-learning/src/main/java/com/ai/agentlearning/config/AgentConfiguration.java:32)

## 3. 多实例和故障边界

- **客服平台的同会话租约**。正常时两个实例共享 Redis 状态，同一个会话的任务通过租约串行。租约固定时长，超过 60 秒的生成若尚未结束，另一实例可能重新取得租约并开始新轮次。令牌校验能避免旧请求删除新锁，单轮状态条件更新保护该行数据库记录。两者都无法阻止旧轮在会话已被接管后提交旧状态。 [SessionLease.java](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/service/SessionLease.java:41) [TurnRepository.java](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/repository/TurnRepository.java:99)
- **客服平台的 MySQL 和模型状态**。Agent 调用和业务结果落库分属两个阶段。以合并 SSE 主链为例，模型输出返回后还可能经过输出审核或脱敏，MySQL 保存的是业务最终答复，Redis 中的 Agent 状态可能保留不同文字。所读主链中也未发现 Redis 会话状态缺失时使用旧 `turn` 重建的机制。部署层 Redis 持久化及驱逐配置未纳入本次核查。 [TurnChatServiceImpl.java](/Users/yingweihua/WorkBuddy/ai-cs-platform/src/main/java/com/ai/service/impl/TurnChatServiceImpl.java:350)
- **学习工程的提交与恢复**。租约可以续期，失权后停止正文流。提交时应用校验租约与 MySQL `active_turn_id`。MySQL 成功、裁剪完成后才清除 Redis 写入标记。Redis 状态、TTL 和标记分多步更新，仍有独立驱逐或进程中断造成状态与标记分离的窗口。Redis 版本冲突保护了同一版本上的竞争写，MySQL 当前执行轮次的约束只直接保护 SQL 提交。 [TurnTransactionServiceImpl.java](/Users/yingweihua/WorkBuddy/agent-learning/src/main/java/com/ai/agentlearning/service/impl/TurnTransactionServiceImpl.java:139) [ConversationServiceImpl.java](/Users/yingweihua/WorkBuddy/agent-learning/src/main/java/com/ai/agentlearning/service/impl/ConversationServiceImpl.java:342) [TtlAgentStateStore.java](/Users/yingweihua/WorkBuddy/agent-learning/src/main/java/com/ai/agentlearning/config/TtlAgentStateStore.java:158)
- **学习工程的 SSE 首帧边界**。获取租约与插入 `RUNNING` 轮次发生在返回 SSE 前。正常取消的收口和释放仅绑定在正文流上。如果在正文订阅前就取消，正文的取消和释放回调无法接管，可能需要等待租约相关保护与超时清理。该路径来自静态检查，应通过断开连接用例复现。 [ConversationServiceImpl.java](/Users/yingweihua/WorkBuddy/agent-learning/src/main/java/com/ai/agentlearning/service/impl/ConversationServiceImpl.java:148) [正文取消回调](/Users/yingweihua/WorkBuddy/agent-learning/src/main/java/com/ai/agentlearning/service/impl/ConversationServiceImpl.java:264)

## 4. 对当前工程的结论

保留 `agent-learning` 的 **Redis 热状态 + MySQL 成功轮次恢复**。它能满足当前纯问答产品对近期原文和状态冷启动的要求。上线前优先补齐真实用户隔离、推理前输入 token 预算、完整 SSE 生命周期清理，并验证同一会话跨实例接续、并发续租与失权、Redis 单键丢失、失败恢复和断开首帧这些路径。两实例能顺序接话和失权后的旧执行无法污染新状态，应分别验收。

需要支持很长的客服会话、跨多轮追踪订单或工单时，再用线上样本给摘要设验收标准。订单号、价格、时间和未解决事项的保留率比单看摘要体积更符合这个目标。客服平台的历史 M4 报告证明了双实例顺序接话，也给出了摘要通过后丢失关键细节的反例。 [M4 双实例记录](/Users/yingweihua/WorkBuddy/ai-cs-platform/openspec/changes/r1-core-agent-loop/test-report-m4.md:40)

本次为源码和仓库已有测试材料核查，未重新运行两个应用、压测或模拟 Redis 及网络故障。只能对本次核查的代码和记录下结论。
