# AgentScope Java 2 · 多轮对话入门

最小多轮对话工程：用户第一次提问时由后端按需创建 `sessionId` 并随回答返回；同一会话中的后续提问复用该 ID，AgentScope 根据它恢复对话上下文。

## 本阶段包含

- JDK 21、Spring Boot 3.5
- AgentScope Java 2 的 `ReActAgent`
- OpenAI 兼容模型接口
- `POST /api/ask`
- 一个使用 HTML、CSS 和 jQuery 的提问测试页面

AgentScope 按 `sessionId` 隔离对话上下文。第一次提问时不传 ID，后端生成 ID 并在回答中返回；前端保存后，在该聊天窗口的后续请求中重复提交。点击“新建对话”会清空前端保存的 ID，下一次提问再创建新会话。此工程没有数据库或用户认证，Agent 状态保存在当前应用进程内存中，服务重启后会丢失。它仍然不包含工具、流式响应或长期记忆。

## 配置并启动

需要一个支持 OpenAI Chat Completions 协议的模型服务。先在 `.env` 中填写模型端点、密钥和模型名称，再加载环境变量并启动：

```bash
set -a
source .env
set +a
mvn spring-boot:run
```

`AGENT_MODEL_BASE_URL` 要填写模型服务提供商要求的 API 根地址；不同服务商的地址和模型名称不同。`.env` 已加入 `.gitignore`，不会被 Git 提交；不要把真实密钥写入版本库。

## 使用网页对话

启动应用后打开 [http://localhost:8080](http://localhost:8080)。页面初始没有会话 ID；第一次提问后，后端会返回新 ID。同一页面里连续提问时，Agent 可以参考前面的问答。点击“新建对话”后，下一条提问会开启全新会话。jQuery 通过本地 WebJar 加载，不需要浏览器访问 CDN。

## 用 curl 发起一次提问

```bash
FIRST_REPLY=$(curl -s -X POST http://localhost:8080/api/ask \
  -H 'Content-Type: application/json' \
  -d '{"question":"我叫小王，请记住我的名字"}')
echo "$FIRST_REPLY"
SESSION_ID=$(printf '%s' "$FIRST_REPLY" | python3 -c 'import json,sys; print(json.load(sys.stdin)["sessionId"])')

curl -X POST http://localhost:8080/api/ask \
  -H 'Content-Type: application/json' \
  -d "{\"sessionId\":\"$SESSION_ID\",\"question\":\"我叫什么名字？\"}"
```

返回示例：

```json
{"sessionId":"8db45d8e-8a47-4c99-b6b4-f43fcf090452","answer":"你好，小王，我会在当前会话中记住这个名字。"}
```

## 阅读调用链

```text
POST /api/ask（首次不带 sessionId）
    ↓
后端生成 sessionId
    ↓
RuntimeContext(sessionId)
    ↓
ReActAgent.call(question, context)
    ↓
OpenAIChatModel 请求模型服务
    ↓
Msg → AnswerResponse(sessionId, answer)
    ↓
前端保存 sessionId，后续提问继续携带
```

先读 `AgentConfiguration` 看模型和 Agent 如何装配，再读 `QuestionController` 看一次问答如何执行。`block()` 在本示例中用于等待异步模型调用完成，后续阶段可以再讨论异步和流式输出。
