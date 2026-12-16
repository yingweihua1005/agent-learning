# MCP 客户端接入：Streamable HTTP 实战与两个真实的坑

> 团队分享底稿 · 分支 `feature/mcp-client-integration` · 2026-12-16
>
> 目标：让本工程的 ReActAgent 通过 MCP 协议调用外部工具。本阶段**只做客户端**，
> 接入实际的 `mcp-test-server`（Streamable HTTP 传输），分享重点放在 Streamable HTTP 与身份注入。

## 1. 一句话结论

AgentScope Java 2.0.5 原生支持 MCP 客户端，接入本身只需十几行配置；但**真正让它跑通**，
卡在两个不写在文档显眼处的点：**Bean 创建顺序**（工具集快照）与**推理中间件对工具列表的处理**。
这两个坑正是本次分享的核心价值——它们不是"配个 URL 就能用"的教程能覆盖的。

## 2. 背景与概念归属

| 术语 | 定义 | 归属 |
|---|---|---|
| MCP | 模型与外部工具/数据源之间的开放协议 | 外部协议，SDK 0.17.2 传递依赖 |
| MCP Server | 提供工具的一方 | `mcp-test-server`（独立工程，8081） |
| MCP Client | 本工程连到 Server、拉工具注册进 Toolkit | 新增 `config/McpClientConfig` |
| McpTool | SDK 把远端工具包装成本地工具 | SDK core |
| Toolkit | AgentScope 工具注册表 | 已有，`AgentConfiguration` |

**与本地工具（memory_save）的关系**：两者最终都进同一张 Toolkit、对模型透明地呈现为 function calling。
区别是本地工具在 JVM 内执行，MCP 工具走 HTTP 到外部进程。接入不改问答链路，只往 Toolkit 多注册工具。

**为什么选 Streamable HTTP 作为分享重点**：它是 MCP 最新的无状态 HTTP 传输（替代旧的 SSE），
单次 POST 完成"初始化→调用"，天然适配多副本部署和负载均衡，是生产环境首选。
对比：stdio 适合本地进程、SSE 有状态且需要长连接粘性。

## 3. 实际服务：mcp-test-server

- 端点：`http://127.0.0.1:8081/mcp`（`HttpServletStreamableServerTransportProvider`）
- 10 个工具：`get_order` / `list_orders` / `get_ticket` / `list_tickets`（需身份）、
  4 个天气地理工具、`sum_amounts`、`echo_ping`
- 身份模型：`callerToken = userId:HMAC-SHA256(userId, secret)`，**由服务端注入、模型不可伪造**，
  防越权读取他人订单（IDOR）

## 4. 接入实现（四块）

1. **`McpProperties`**：绑定 `agent.mcp.*`（开关、端点、超时、演示 userId、共享密钥）
2. **`McpCallerToken`**：签发 callerToken，算法与 Server 端逐字节对齐，单测交叉验证
3. **`McpClientConfig`**：
   - `McpClientBuilder.create(name).streamableHttpTransport(url).buildSync()` 建连
   - `toolkit.registration().mcpClient(client).presetParameters(preset).apply()` 注册工具
     + 服务端注入 callerToken（**preset 覆盖模型传值，模型看不到也改不了令牌**）
   - 启动失败降级：try/catch 包住建连，失败只记指标和 warn，应用照常启动（无 MCP 工具）
   - `@PreDestroy` 关闭客户端，释放 HTTP 连接
4. **`AgentConfiguration`**：Toolkit 从方法内局部变量提升为 Bean；`agent()` 显式依赖 `McpClientConfig`

## 5. 两个真实的坑（分享重点）

### 坑一：Bean 创建顺序决定工具是否进入推理

- **现象**：工具注册日志齐全（11 个），`getToolSchemas()` 也全有，但模型请求的 `tools` 里只有 memory_save。
- **根因**：`agent()` 构造 ReActAgent 时会**快照工具集**。若 `McpClientConfig.@PostConstruct` 尚未执行
  （MCP 工具还没注册），agent 就已固化了"只有 memory_save"的工具视图，后续注册的 MCP 工具永远不进推理。
- **修复**：让 `agent()` 显式注入 `McpClientConfig`，制造 Bean 依赖，强制"先注册 MCP 工具，再构造 Agent"。

### 坑二：TokenBudgetMiddleware 在特定条件下清空整个工具列表

- **现象**：记忆未启用时（`MemoryRun.epoch == 0`），`TokenBudgetMiddleware.prepare()` 执行
  `input = new ReasoningInput(input.messages(), List.of(), input.options())`，把 tools 换成空列表。
- **影响**：不只 MCP 工具，**连 memory_save 也不下发**。即"关掉长期记忆 = 所有工具失效"。
- **定位**：在 `onReasoning` 打印 `input.tools()` 发现进中间件时已是 `[memory_save]`（坑一），
  再读中间件源码确认 `List.of()` 清空分支（坑二）。
- **评价**：这是原工程既有行为（为无记忆问答省 token 的设计副作用），不是 MCP 接入引入的。
  但对工具型应用是隐患，建议后续修复为"只裁剪历史、保留 tools"。本次为跑通验证，在 E2E 里启用记忆账户规避。

## 6. 身份注入的关键设计

`presetParameters` 是把 callerToken 从模型视野里彻底隔离的正规路径：

```java
Map<String, Map<String,Object>> preset = Map.of(
    "get_order",   Map.of("callerToken", token),
    "list_orders", Map.of("callerToken", token), /* ... */);
toolkit.registration().mcpClient(client).presetParameters(preset).apply();
```

实测证据：模型收到的工具 schema 里 `get_order` 只有 `orderId` 和 `traceId` 参数，**没有 callerToken**；
而工具调用成功返回了 userId=6 名下的真实订单——证明 token 由服务端注入、模型无法伪造。

**演示简化**：本阶段按配置里的固定 `demoUserId=6` 在启动时签一次 token。
生产应按当前登录用户逐请求签发（每轮 `updateToolPresetParameters` 或 per-request 注入）。

## 7. 验证结果

- 单元测试：47 项全过（新增 `McpCallerTokenTest` 3 项 + `McpClientConfigTest` 1 项）
- E2E（`scripts/verify_mcp_e2e.py`，本地 mock 模型 + 真实 mcp-test-server + 真实 MySQL）：
  8 项全 PASS——建连、工具下发、密钥不泄露、真实订单数据回灌、降级不崩等
- 真实服务协议：MCP 2025-06-18，10 个工具注册，`@PreDestroy` 正常关闭

运行方式：

```sh
# 1. 启动 mcp-test-server（见其 README，需 order-service 库）
# 2. 启动本应用
AGENT_MCP_ENABLED=true java -jar target/agent-learning-0.1.0-SNAPSHOT.jar
# 3. 跑 E2E 验证
python3 -B scripts/verify_mcp_e2e.py
```

## 8. 观测与降级

- 指标：`agent.mcp.connect.failure`（建连失败）、`agent.mcp.registered.tools`（注册工具数）
- 降级：Server 不可达 → 应用照常启动，仅无 MCP 工具；工具调用异常不会污染问答链路（远端调用在事务外）
- 超时：`timeout`（单次调用）/ `init-timeout`（建连）独立配置

## 9. 边界与后续

- **不做**：本阶段不把本应用暴露为 MCP Server；不做 per-request 身份注入；不鉴权透传
- **后续演进**：多 Server（改配置为列表循环注册）、Streamable HTTP  Production 鉴权（mTLS/OAuth）、
  修复坑二的中间件工具清空、per-request callerToken
