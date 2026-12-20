# 用工单追查关联订单 · Manager Pattern 团队走读

在 `feature/multi-agent` 上用同一个 `POST /api/ask` 就能演示三种协作方式。对照起点是 `feature/mcp-client-integration` 的 `580b20d`。旧的补槽分支和双模式实验均未合入。

## 先看主助手，再进领域

| 断点 | 观察什么 |
|---|---|
| `agent.main.MainAgentConfiguration.agent` | 主助手接收 Spring 注入的委派入口。主模型拿到 `order_agent` 和 `ticket_agent` 的说明，受保护的查询工具只开放给子助手 |
| `agent.sub.SubAgentConfiguration` | orderAgentTool 和 ticketAgentTool 分别读取自己的服务 ID，从共享目录选择查询工具，再构造委派入口 |
| `agent.AgentRuntime.streamEvents` | 每轮新建预算，延用已认证身份、记忆与会话。主 Agent 是唯一连接用户 SSE 和会话存储的实例 |
| `agent.delegation.ManagedSubAgentTool.callAsync` | 每次模型委派只提供 message。服务端生成 taskId，沿用 turnId，并检查名额和编号来源 |
| `agent.sub.DomainAgentFactory.create` | 共享模型客户端，每次委派新建 ReActAgent，不继承主会话。领域契约见 `agent.sub.order.OrderAgent` 和 `agent.sub.ticket.TicketAgent` |
| `agent.delegation.DelegatedQuery.callAsync` | 子模型自行选择列表或详情工具。一个子任务只处理一个查询目标，多个目标分开委派 |
| `agent.delegation.DomainResult.read` | 核对返回编号、必要字段和错误状态。只允许指定字段进入结果。子模型自由文本不能决定查询是否成功 |
| `agent.delegation.AgentResponse.asToolResult` | 主模型读到 JSON，可以继续委派、追问或生成回答。这里使用 SDK 的 AgentTool 适配层，以便服务端控制子会话和结果协议 |
| `ConversationServiceImpl.commitAnswer` | 沿用原来的会话锁、幂等和事务机制，每轮只提交一份主助手回答 |

## 子助手只选择 MCP 服务

在 `application.yml` 中，各子助手通过 `agent.sub-agents.<角色>.mcp-client` 引用 `agent.mcp.clients` 中已配置的服务 ID。主助手只接收委派入口，不读取子助手的服务配置。

```yaml
agent:
  sub-agents:
    order:
      mcp-client: orders
    ticket:
      mcp-client: support
```

也可以直接设置环境变量 AGENT_ORDER_CLIENT 和 AGENT_TICKET_CLIENT。只有一个服务时可留空。多个服务时必须为每个助手明确选择来源。

例如把订单助手指向 orders，工单助手指向 support。启动时，两个助手从各自的服务目录获得经过全局排除规则、需要用户身份且声明为只读的工具。工具描述和参数来自 MCP。工具改名或新增同类查询后重启应用即可重新发现，无需在 Agent 工程登记工具名。

两个助手指向同一服务时共享查询目录，提示词引导各自的任务范围。需要实际隔离时，应让两个服务分别提供各自的业务能力。模型选择工具，执行层继续按各领域的结果契约裁剪返回字段。当前两类详情查询的非枚举文本参数是业务编号，必须有用户输入或已验证的上游结果作为依据。如果新接口使用自由文本、不同的编号语义或返回新业务结构，仍需适配领域校验。

## 课堂演示

### 串行与条件

用已映射到测试用户 6 的账号发送“查询工单 TKT-20261110-0001 的进度。如果有关联订单，再查订单状态”。

```mermaid
sequenceDiagram
    participant M as 主助手
    participant T as 工单 Agent
    participant O as 订单 Agent
    participant S as MCP
    M->>T: 传入工单查询任务
    T->>S: get_ticket
    S-->>T: 工单详情
    T-->>M: PROCESSING 与 ORD-202611-0014
    opt 有明确关联且用户要求查询
        M->>O: 下一次模型推理发起委派
        O->>S: get_order
        S-->>O: 订单详情
        O-->>M: 待发货
    end
    M->>M: 核对用户目标，统一答复
```

换成 `TKT-20261111-0002` 后，这张演示工单没有关联订单，主助手应停在第一步。只有用户原话中的完整编号和已校验的工具结果字段可作为详情查询依据。若清理缓存后历史只剩问答，无法核验的编号需重新确认。编号来源校验不能替代服务端按用户验权。

### 并行

发送“同时查最近的订单和工单”。同一条模型响应发出两个 Tool Calls 时，AgentScope 的 `Toolkit.callTools → ToolExecutor.executeAll` 并发执行，分别创建独立子会话。主模型拿到两个结果再汇总。如果实际模型分两轮发出调用，执行就会串行。没有硬编码查询顺序，也没有独立的分类模型。

### 追问与失败隔离

发送“查询指定订单详情”，再用同一 sessionId 和新的 requestId 补订单号。缺参时子助手返回 `NEED_INPUT`，主助手追问，下一轮根据主会话重新委派。没有跨轮保存整个子 Agent。已知业务结果来自本次 MCP，子助手的内部文字不直接发往 SSE。

| 状态 | 主助手的处理原则 |
|---|---|
| COMPLETED | 读取 data，判断是否还需查询 |
| NEED_INPUT | 追问或确认编号 |
| NOT_FOUND | 本人名下未找到，不推测是否属于其他账号 |
| DENIED | 提示当前账号没有授权 |
| TIMEOUT / UNAVAILABLE / FAILED | 说明查询受限，保留其他分支的有效结果 |

## 环境与验证

1. 使用 JDK 21、MySQL 8 和 Redis，按 [README](../README.md) 配置模型和测试账户。使用独立会话库，本分支沿用 MCP 基线的 Flyway V1–V9，不对补槽实验库执行降级操作。
2. 普通对话可以不开 MCP。演示查询时启用 `AGENT_MCP_ENABLED=true`，配置 `AGENT_MCP_URL`、`AGENT_MCP_CALLER_SECRET` 和 `agent.mcp.user-ids`。工单需在独立测试库初始化配套 mcp-test-server 工程的 `demo-setup/cs_ticket_demo.sql`，并配置其 CS_DB 连接。
3. 多来源时指定 `AGENT_ORDER_CLIENT` 与 `AGENT_TICKET_CLIENT`。来源可相同，绑定和签名按各自配置生效。`AGENT_MAIN_MCP_TOOLS` 只填主助手获准使用的通用工具完整名，默认空。排除工具后应重新核对可用能力。
4. `mvn clean package` 后运行 `python3 -B scripts/verify_mcp_e2e.py`。脚本启动本地模拟模型和真实应用，连接已启动的 MCP、MySQL、Redis。要求 MCP 的用户 6 具有上述演示数据。不要指向生产库。测试将写入会话和轮次。

测试使用两个子请求都到达才放行的同步屏障验证并发，还覆盖普通聊天、单次委派、关联与无关联、工单超时、跨轮补号、伪造编号和成功请求重放。模拟模型用于固定调用路径，不能据此判断真实模型的意图识别准确率。真实模型需支持 OpenAI 兼容流式工具调用，演示并发还需同一响应多工具调用能力。

## 运行边界与观测

| 默认值 | 范围 |
|---|---|
| 主助手 8 次迭代、子助手 3 次迭代 | SDK ReAct 循环上限 |
| 6 次委派、2 个并发名额 | 每轮独立，重复的同领域同任务文本会被拒绝，超并发返回 PARALLEL_LIMIT |
| 子任务 35 秒、整轮 2 分钟 | 子任务超时后主助手仍可汇总。整轮取消会传播到在执行的子任务 |
| 单次 32,000、整轮 96,000 输入 Token | 启用 Token 预算时，对主子推理输入估算并共享扣减，不含摘要、输出和服务商内部重试 |

用日志的 `turnId` 查整轮，再按 `taskId` 看各分支和工具名。`agent.manager.model.calls` 统计模型调用，`agent.delegation.duration` 记录委派耗时和状态。用户标识和单号不作为指标标签。对比串并行时先核对实际模型调用，再看耗时。
