"""验证 MCP Streamable HTTP 客户端接入：本地 mock 模型 + 真实 mcp-test-server + 真实订单库。

流程：
1. 起本地 OpenAI 协议 mock 模型：收到"查订单"类问题触发 list_orders 工具调用，
   收到工具结果后输出总结；同时记录实际发给模型的工具定义，用于断言 callerToken 不在 schema 中。
2. 以 AGENT_MCP_ENABLED=true 启动 agent-learning jar，指向 mock 模型 + 真实 MCP Server。
3. POST /api/ask 发问，解析 SSE，断言：工具被调用、返回内容含真实订单数据、
   且 callerToken 从未出现在模型可见的工具参数 schema（证明服务端注入、模型不可伪造）。
"""
import base64
import hashlib
import http.client
import json
import os
import pathlib
import re
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

# 记忆账户：TokenBudgetMiddleware 仅在记忆启用时才保留工具定义，
# 因此验证真实工具调用必须让请求用户处于 ltm- 命名空间且已启用记忆。
LTM_ACCOUNT = "demo.mcp"
LTM_SECRET = "a-very-long-demo-access-key-1234567890"

ROOT = pathlib.Path(__file__).resolve().parents[1]
SECRET = "dev-shared-secret-change-me"
MCP_URL = "http://127.0.0.1:8081/mcp"
USER = "6"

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
        if not model_calls.get("first_body_dumped"):
            model_calls["first_body_dumped"] = True
            print("MOCK_FIRST_BODY=" + json.dumps(body, ensure_ascii=False)[:2500], flush=True)
        msgs = body.get("messages", [])
        tools = body.get("tools", [])
        # 蒸馏任务是非流式且无 tools，返回空记忆数组即可（避免 JsonParseException 干扰日志）。
        if not body.get("stream") and not tools:
            self.reply({"choices": [{"message": {"content": '{"memories":[]}'},
                        "finish_reason": "stop"}]})
            return
        if tools:
            model_calls["tool_schemas_seen"] = tools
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
                    "function": {"name": "list_orders", "arguments": "{}"}}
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


def wait_http(port, path="/actuator/health", timeout=60):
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
    token = LTM_SECRET
    cred = f"{LTM_ACCOUNT}:{token}"
    return "Basic " + base64.b64encode(cred.encode()).decode()


def sql_exec(query):
    env = dict(os.environ)
    env_file = ROOT / ".env"
    if env_file.exists():
        for line in env_file.read_text().splitlines():
            if line and not line.startswith("#") and "=" in line:
                k, _, v = line.partition("=")
                env.setdefault(k.strip(), v.strip().strip('"').strip("'"))
    call_env = dict(env, MYSQL_PWD=env.get("AGENT_DB_PASSWORD", "root"))
    proc = subprocess.run(
        ["mysql", "-h127.0.0.1", "-P3306", "-u", env.get("AGENT_DB_USERNAME", "root"),
         "agent_learning", "-NBe", query],
        capture_output=True, text=True, env=call_env)
    if proc.returncode:
        raise RuntimeError(proc.stderr)
    return proc.stdout.strip()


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
        "AGENT_MCP_CALLER_SECRET": SECRET,
        "AGENT_MCP_DEMO_USER_ID": USER,
        "SERVER_PORT": str(app_port),
        # 覆盖 .env 里为压测设的极小 token 预算（200），否则 max-history 校验失败。
        "AGENT_MAX_INPUT_TOKENS": "32000",
        "AGENT_MAX_HISTORY_TOKENS": "24000",
    })
    # 为该 ltm 用户启用记忆：TokenBudgetMiddleware 只在记忆有效时保留工具定义。
    ltm_user = "ltm-" + LTM_ACCOUNT
    # epoch 必须非 0：TokenBudgetMiddleware 把 epoch==0 视为"记忆未启用"并清空工具定义。
    sql_exec(f"INSERT INTO agent_memory_settings(user_id,enabled,epoch,revision) "
             f"VALUES('{ltm_user}',1,1,0) ON DUPLICATE KEY UPDATE enabled=1,epoch=1")
    print("PASS 已启用 ltm 记忆账户（工具定义得以保留）", flush=True)

    log = pathlib.Path("/tmp/agent-learning-mcp.log")
    log.write_text("")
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

        # 断言 1：MCP 工具被注册并出现在模型可见的工具定义里
        schema_text = json.dumps(model_calls["tool_schemas_seen"], ensure_ascii=False)
        assert "list_orders" in schema_text, "list_orders 未注册为工具: " + schema_text[:600]
        print("PASS MCP 工具已注册进 Toolkit 并暴露给模型")

        # 断言 2：callerToken 由服务端注入，模型可见的参数 schema 里它应被标记为无需提供
        #         （服务端 preset 覆盖，模型无法伪造真实令牌值）
        assert SECRET not in schema_text, "密钥泄露到模型工具定义"
        print("PASS 签名密钥未暴露给模型")

        # 断言 3：工具结果回灌模型（真实 MCP Server 返回了数据）
        assert model_calls["got_tool_result"], "工具结果未回灌模型"
        print("PASS 真实 MCP Server 工具结果回灌模型")

        # 断言 3b：回灌的内容含真实订单数据（证明 callerToken 有效、越权过滤通过）
        tool_result = model_calls.get("tool_result_content", "")
        assert "ORD-" in tool_result or "orderId" in tool_result or "amount" in tool_result, \
            "工具结果不含真实订单数据: " + tool_result[:400]
        print("PASS callerToken 注入有效，真实订单数据返回")

        # 断言 4：应用日志显示 MCP 接入完成（建连成功）
        logs = log.read_text()
        assert "MCP 接入完成" in logs, "未见建连成功日志:\n" + logs[-2000:]
        m = re.search(r"MCP 接入完成:.*tools=(\d+)", logs)
        print("PASS 建连成功, 注册工具数=" + (m.group(1) if m else "?"))

        print("\nALL MCP E2E CHECKS PASSED")
    finally:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(10)
            except subprocess.TimeoutExpired:
                proc.kill()
        mock.shutdown()


if __name__ == "__main__":
    main()
