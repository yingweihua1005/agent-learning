"""验证 MCP Streamable HTTP 客户端接入：本地 mock 模型 + 真实 mcp-test-server + 真实订单库。

覆盖单端点兼容配置的三个关键契约：
1. tools/list 动态发现：服务端工具自动注册进 Toolkit，代码无工具名硬编码。
2. 运行时按用户签名：受保护工具的 callerToken 按 RuntimeContext 的 ltm-<账号> 查映射后签发，
   模型可见的工具 schema 中不含 callerToken（服务端注入、模型不可伪造）。
3. 记忆关闭时 MCP 工具仍可用：TokenBudgetMiddleware 只移除 memory_save，不清空其它工具。

流程：起本地 OpenAI 协议 mock 模型 → 以 AGENT_MCP_ENABLED=true 启动 agent-learning jar →
POST /api/ask 发问 → 解析 SSE 与模型收到的工具定义，逐项断言。
"""
import base64
import hashlib
import hmac
import http.client
import json
import os
import pathlib
import re
import subprocess
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT = pathlib.Path(__file__).resolve().parents[1]
SECRET = os.environ["AGENT_MCP_CALLER_SECRET"]
CLIENT_ID = os.environ.get("AGENT_MCP_NAME", "mcp-test-server")
MODEL_TOOL = CLIENT_ID + "__list_orders"
MCP_URL = os.environ.get("AGENT_MCP_URL", "http://127.0.0.1:8081/mcp")
USER = "6"  # mcp-test-server 中 userId=6 的演示账号，名下已有订单
# 动态测试账号：默认未开启长期记忆，用于验证"记忆关闭时 MCP 工具仍可用"。
# 不写 agent_memory_settings，避免污染已有账户，也无需 sql_exec 改库。
LTM_ACCOUNT = f"demo.mcp-{time.time_ns()}"
LTM_SECRET = "a-very-long-demo-access-key-1234567890"

model_calls = {"tool_schemas_seen": [], "got_tool_result": False}


class MockModel(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, obj):
        """非流式响应：蒸馏任务（stream=false）用普通 JSON。"""
        body = json.dumps(obj).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def sse(self, chunks):
        """按 OpenAI 流式协议输出 SSE；模型配置 stream=true，必须回 text/event-stream。"""
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        for delta, reason in chunks:
            data = {"id": "chatcmpl-mock", "object": "chat.completion.chunk", "model": "mock",
                    "created": 1,
                    "choices": [{"index": 0, "delta": delta, "finish_reason": reason}]}
            self.wfile.write(("data: " + json.dumps(data) + "\n\n").encode())
        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        msgs = body.get("messages", [])
        tools = body.get("tools", [])
        # 蒸馏任务是非流式且无 tools，返回空记忆数组即可（避免 JsonParseException 干扰日志）。
        if not body.get("stream") and not tools:
            self.reply({"choices": [{"message": {"content": '{"memories":[]}'},
                        "finish_reason": "stop"}]})
            return
        # 收集每一轮模型看到的工具定义（首轮工具列表 + 工具结果回灌轮）。
        if tools:
            model_calls["tool_schemas_seen"].extend(tools)
        last = msgs[-1] if msgs else {}
        # 工具结果回灌：最后一条是 role=tool
        if last.get("role") == "tool":
            model_calls["got_tool_result"] = True
            model_calls["tool_result_content"] = str(last.get("content", ""))
            text = "已查询到你的订单，见工具返回的订单列表。"
            self.sse([({"role": "assistant", "content": text}, None), ({}, "stop")])
            return
        # 首轮：识别到"订单"就调用 list_orders
        content = str(last.get("content", ""))
        if "订单" in content and tools:
            tool = {"index": 0, "id": "call_mcp_1", "type": "function",
                    "function": {"name": MODEL_TOOL, "arguments": "{}"}}
            self.sse([({"role": "assistant", "tool_calls": [tool]}, None),
                      ({}, "tool_calls")])
            return
        self.sse([({"role": "assistant", "content": "你好，我是问答助手。"}, None),
                  ({}, "stop")])


def free_port():
    import socket
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def wait_http(port, path="/actuator/health", timeout=90):
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2)
            conn.request("GET", path)
            if conn.getresponse().status == 200:
                conn.close()
                return True
            conn.close()
        except Exception:
            pass
        time.sleep(0.5)
    return False


def basic_header():
    cred = f"{LTM_ACCOUNT}:{LTM_SECRET}"
    return "Basic " + base64.b64encode(cred.encode()).decode()


def ask(app_port, question, req_id):
    conn = http.client.HTTPConnection("127.0.0.1", app_port, timeout=90)
    payload = json.dumps({"question": question, "requestId": req_id})
    headers = {"Content-Type": "application/json", "Authorization": basic_header(),
               "X-Agent-Request": "1"}
    conn.request("POST", "/api/ask", payload, headers)
    res = conn.getresponse()
    raw = res.read().decode()
    conn.close()
    assert res.status == 200, (res.status, raw[:400])
    return raw


def main():
    jar = next((ROOT / "target").glob("agent-learning-*.jar"))
    mock = ThreadingHTTPServer(("127.0.0.1", 0), MockModel)
    threading.Thread(target=mock.serve_forever, daemon=True).start()
    model_port = mock.server_address[1]
    app_port = free_port()

    # 从 .env 读取 DB/Redis 凭据（仅本地演示），覆盖到子进程环境。
    env = dict(os.environ)
    env_file = ROOT / ".env"
    if env_file.exists():
        for line in env_file.read_text().splitlines():
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, _, v = line.partition("=")
            env.setdefault(k.strip(), v.strip().strip('"').strip("'"))
    account_hash = hashlib.sha256(LTM_SECRET.encode()).hexdigest()
    env.update({
        "AGENT_MEMORY_ACCOUNTS": f"{LTM_ACCOUNT}:{account_hash}",
        "AGENT_MODEL_BASE_URL": f"http://127.0.0.1:{model_port}/v1",
        "AGENT_MODEL_API_KEY": "test",
        "AGENT_MODEL_NAME": "mock",
        "AGENT_MCP_ENABLED": os.environ.get("VERIFY_MCP_ENABLED", "true"),
        "AGENT_MCP_URL": MCP_URL,
        "AGENT_MCP_NAME": CLIENT_ID,
        "AGENT_MCP_CALLER_SECRET": SECRET,
        # 带点的 key 用 SPRING_APPLICATION_JSON 传，避免环境变量的点号绑定歧义。
        "SPRING_APPLICATION_JSON": json.dumps({
            "agent.mcp.user-ids[" + LTM_ACCOUNT + "]": int(USER)
        }),
        "SERVER_PORT": str(app_port),
        "SERVER_ADDRESS": "127.0.0.1",
        # 覆盖 .env 里为压测设的极小 token 预算（200），否则 max-history 校验失败。
        "AGENT_MAX_INPUT_TOKENS": "32000",
        "AGENT_MAX_HISTORY_TOKENS": "24000",
    })
    print(f"PASS 使用动态认证账号 {LTM_ACCOUNT}（未开启长期记忆）", flush=True)

    with tempfile.NamedTemporaryFile(prefix="agent-learning-mcp-", suffix=".log", delete=False) as out:
        log = pathlib.Path(out.name)
    with open(log, "w") as out:
        proc = subprocess.Popen(["java", "-jar", str(jar)], env=env,
                                stdout=out, stderr=subprocess.STDOUT)
    try:
        assert wait_http(app_port), "app 启动超时，日志:\n" + log.read_text()[-3000:]
        print("PASS app 启动并就绪")

        # requestId 必须唯一：agent_learning 是持久库，固定键会命中幂等重放、跳过真实模型调用。
        req_id = "mcp-e2e-" + str(int(time.time() * 1000))
        raw = ask(app_port, "查一下我的订单", req_id)
        assert "event:done" in raw, raw[:600]
        print("PASS /api/ask 返回完整 SSE")

        functions = [item["function"] for item in model_calls["tool_schemas_seen"]]
        names = {fn["name"] for fn in functions}
        schema_text = json.dumps(functions, ensure_ascii=False)

        # 断言 1：记忆关闭时 MCP 工具仍下发，memory_save 被隐藏（新版 withoutMemorySave 修复点）。
        assert MODEL_TOOL in names and "list_orders" not in names, "list_orders 未注册为工具: " + schema_text[:600]
        assert "memory_save" not in names, "未开启记忆时不应下发 memory_save"
        print("PASS 未启用长期记忆：MCP 工具可用且 memory_save 已隐藏")

        # 断言 2：凭据既不以密钥也不以签名值出现在模型工具定义；schema 无 callerToken 字段。
        token = USER + ":" + hmac.new(SECRET.encode(), USER.encode(), "sha256").hexdigest()
        assert SECRET not in schema_text and token not in schema_text, "凭据泄露到模型工具定义"
        for fn in functions:
            params = fn.get("parameters", {})
            assert "callerToken" not in params.get("properties", {}), fn["name"]
            assert "callerToken" not in params.get("required", []), fn["name"]
            assert "traceId" not in params.get("properties", {}), fn["name"]
            assert "traceId" not in params.get("required", []), fn["name"]
        print("PASS 工具参数未暴露 callerToken 或签名密钥")

        # 断言 3：工具结果回灌模型，且含真实订单数据（证明运行时签名有效、越权过滤通过）。
        assert model_calls["got_tool_result"], "工具结果未回灌模型"
        tool_result = model_calls.get("tool_result_content", "")
        assert "ORD-" in tool_result or "orderId" in tool_result or "amount" in tool_result, \
            "工具结果不含真实订单数据: " + tool_result[:400]
        print("PASS 运行时签名有效，真实订单数据返回并回灌模型")

        # 断言 4：应用日志显示动态发现建连成功（listTools 拉回的工具数 > 0）。
        logs = log.read_text()
        assert "MCP 接入完成" in logs, "未见建连成功日志:\n" + logs[-2000:]
        m = re.search(r"MCP 接入完成:.*tools=(\d+)", logs)
        assert m and int(m.group(1)) > 0, "注册工具数为 0: " + logs[-2000:]
        print("PASS 动态发现建连成功, 注册工具数=" + m.group(1))

        print("\nALL MCP E2E CHECKS PASSED")
    finally:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(10)
            except subprocess.TimeoutExpired:
                proc.kill()
        mock.shutdown()
        mock.server_close()
        log.unlink(missing_ok=True)


if __name__ == "__main__":
    main()
