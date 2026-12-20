"""Manager 集成测试。模型仅按脚本产生工具调用，真实执行由 AgentScope、应用、MySQL、Redis 和 MCP 完成。
必须使用带订单和 cs_ticket_demo.sql 的独立测试库。并行用屏障验证，不根据总耗时猜测。
"""
import base64
import hashlib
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
PREFIX = CLIENT_ID + "__"
ORDER = "ORD-202611-0014"
TICKET = "TKT-20261110-0001"
UNLINKED = "TKT-20261111-0002"
# 只在两路都已发起、均未收到响应时放行，串行执行将导致 BrokenBarrierError。
barrier = threading.Barrier(2, timeout=6)
errors = []
trace = []

MCP_URL = os.environ.get("AGENT_MCP_URL", "http://127.0.0.1:8081/mcp")
USER = "6"  # mcp-test-server 中 userId=6 的演示账号，名下已有订单
# 动态测试账号：默认未开启长期记忆，用于验证"记忆关闭时 MCP 工具仍可用"。
# 不写 agent_memory_settings，避免污染已有账户，也无需 sql_exec 改库。
LTM_ACCOUNT = f"demo.mcp-{time.time_ns()}"
LTM_SECRET = "a-very-long-demo-access-key-1234567890"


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
        try:
            self.respond(msgs, tools)
        except Exception as error:
            errors.append(repr(error))
            self.say("验收失败")

    def say(self, text):
        self.sse([({"role": "assistant", "content": text}, None), ({}, "stop")])

    def call(self, *calls):
        items = [{"index": i, "type": "function", "id": f"call_{len(trace)}_{i}",
                  "function": {"name": name, "arguments": json.dumps(args, ensure_ascii=False)}}
                 for i, (name, args) in enumerate(calls)]
        self.sse([({"role": "assistant", "tool_calls": items}, None), ({}, "tool_calls")])

    def respond(self, msgs, tools):
        schemas = json.dumps(tools)
        assert all(x not in schemas for x in (SECRET, "callerToken", "traceId", "memory_save"))
        names = {item["function"]["name"] for item in tools}
        q = next(m["content"] for m in reversed(msgs) if m["role"] == "user")
        # 历史可能包含上一轮的 tool 消息，只处理最近一条用户原话之后的结果。
        last_user = max(i for i, m in enumerate(msgs) if m["role"] == "user")
        results = [m["content"] for m in msgs[last_user + 1:] if m["role"] == "tool"]
        if names == {"order_agent", "ticket_agent"}:
            trace.append("manager")
            assert "session_id" not in schemas and "userId" not in schemas
            if q == "你好":
                return self.say("直接回答")
            if not results:
                if q == "查订单详情":
                    return self.call(("order_agent", {"message": "查指定详情，缺单号"}))
                if q == ORDER:
                    assert "请补充订单号" in str(msgs[:last_user])
                    return self.call(("order_agent", {"message": "查订单 " + ORDER}))
                if q == "编造编号测试":
                    return self.call(("order_agent", {"message": "查订单 " + ORDER}))
                if q == "工单超时测试":
                    return self.call(("order_agent", {"message": "并发查询我的订单"}),
                                     ("ticket_agent", {"message": "并发查询我的工单，延迟响应"}))
                if "同时" in q:
                    return self.call(("order_agent", {"message": "并发查询我的订单"}),
                                     ("ticket_agent", {"message": "并发查询我的工单"}))
                if "工单" in q:
                    return self.call(("ticket_agent", {"message": "查工单 " + (UNLINKED if "无关联" in q else TICKET)}))
                return self.call(("order_agent", {"message": "查我的订单"}))
            by_agent = {v["agentId"]: v for v in map(json.loads, results)}
            assert "子任务内部文字" not in str(results)
            assert "[mcp-timing]" not in str(results) and "maskedPhone" not in str(results)
            if q in ("查订单详情", "编造编号测试"):
                assert by_agent["order_agent"]["status"] == "NEED_INPUT", by_agent
                return self.say("请补充订单号")
            if q == "工单超时测试":
                assert by_agent["ticket_agent"]["status"] == "TIMEOUT", by_agent
                assert ORDER in str(by_agent["order_agent"]["data"])
                return self.say("主助手汇总完成，工单超时")
            if "ticket_agent" in by_agent:
                t = by_agent["ticket_agent"]
                if q == "查订单详情":
                    return self.call(("order_agent", {"message": "查指定详情，缺单号"}))
                if q == ORDER:
                    assert "请补充订单号" in str(msgs[:last_user])
                    return self.call(("order_agent", {"message": "查订单 " + ORDER}))
                if q == "编造编号测试":
                    return self.call(("order_agent", {"message": "查订单 " + ORDER}))
                if q == "工单超时测试":
                    return self.call(("order_agent", {"message": "并发查询我的订单"}),
                                     ("ticket_agent", {"message": "并发查询我的工单，延迟响应"}))
                if "同时" in q:
                    assert len(results) == 2 and TICKET in str(t["data"])
                else:
                    if "无关联" in q:
                        assert t["status"] == "COMPLETED" and not t["data"].get("orderNo")
                        assert len(results) == 1
                        return self.say("主助手汇总完成，无关联订单")
                    assert t["data"]["orderNo"] == ORDER and t["data"]["status"] == "PROCESSING", t
                    if len(results) == 1:
                        return self.call(("order_agent", {"message": "查订单 " + t["data"]["orderNo"]}))
            o = by_agent["order_agent"]
            assert o["status"] == "COMPLETED" and ORDER in str(o["data"]), o
            return self.say("主助手汇总完成")

        # 这个用例的两个子助手共用同一台测试服务器，工具目录相同。按实际角色提示词识别子助手。
        assert {PREFIX + name for name in ("list_orders", "get_order", "list_tickets", "get_ticket")} <= names, names
        system = " ".join(str(m["content"]) for m in msgs if m["role"] == "system")
        order = "只读订单助手" in system
        assert order != ("只读工单助手" in system), "子助手角色不明确"
        trace.append("order" if order else "ticket")
        assert "仅限主助手" not in str(msgs)
        if "缺单号" in q:
            return self.say("子任务内部文字")
        if "延迟响应" in q:
            barrier.wait()
            time.sleep(5)
            self.close_connection = True
            return
        if results:
            if "NEED_INPUT" in str(results):
                return self.say("子任务内部文字")
            assert (ORDER if order else (UNLINKED if UNLINKED in q else TICKET)) in str(results), str(results)[:240]
            return self.say("子任务内部文字")
        if "并发" in q:
            barrier.wait()
        if order and ORDER in q:
            return self.call((PREFIX + "get_order", {"orderId": ORDER}))
        if not order and UNLINKED in q:
            return self.call((PREFIX + "get_ticket", {"ticketNo": UNLINKED}))
        if not order and TICKET in q:
            return self.call((PREFIX + "get_ticket", {"ticketNo": TICKET}))
        return self.call((PREFIX + ("list_orders" if order else "list_tickets"), {}))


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


def ask(app_port, question, req_id, session=None):
    conn = http.client.HTTPConnection("127.0.0.1", app_port, timeout=90)
    payload = json.dumps({"question": question, "requestId": req_id, "sessionId": session})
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
        "AGENT_TASK_TIMEOUT": "3s",
        "AGENT_MCP_ENABLED": "true",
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

        for i, (question, expected) in enumerate([
            ("你好", ["manager"]),
            ("查我的订单", ["manager", "order", "order", "manager"]),
            ("仅限主助手：查工单 " + TICKET + " 及关联订单",
             ["manager", "ticket", "ticket", "manager", "order", "order", "manager"]),
            ("同时查我的订单和工单", None),
            ("若有关联再查订单，无关联工单 " + UNLINKED, ["manager", "ticket", "ticket", "manager"]),
            ("工单超时测试", ["manager", "order", "ticket", "order", "manager"]),
        ]):
            trace.clear()
            req_id = f"manager-{time.time_ns()}"
            raw = ask(app_port, question, req_id)
            assert not errors, errors
            assert "event:done" in raw and "子任务内部文字" not in raw, raw[:500]
            assert ("主助手汇总完成" if i else "直接回答") in raw, raw[:500]
            if question == "工单超时测试":
                assert "工单超时" in raw and sorted(trace) == sorted(expected), trace
            elif expected:
                assert trace == expected, trace
            else:
                assert trace[0] == trace[-1] == "manager" and sorted(trace[1:-1]) == ["order"]*2+["ticket"]*2
                assert not barrier.broken
            count = len(trace)
            assert "event:done" in ask(app_port, question, req_id) and count == len(trace)
            print("PASS", question, trace, "成功重放未重复调用")
        first = ask(app_port, "查订单详情", f"missing-{time.time_ns()}")
        assert "请补充订单号" in first, (errors, first[:300])
        session = re.search(r'"sessionId"\s*:\s*"([^"]+)"', first).group(1)
        second = ask(app_port, ORDER, f"filled-{time.time_ns()}", session)
        assert "主助手汇总完成" in second and not errors, (errors, second[:300])
        print("PASS 同一主会话补号后重新委派")
        forged = ask(app_port, "编造编号测试", f"fake-{time.time_ns()}")
        assert "请补充订单号" in forged and not errors, (errors, forged[:300])
        print("PASS 主子模型自行编造的合法订单号不能触发查询")
        logs = log.read_text()
        assert "agent=ticket_agent status=TIMEOUT" in logs, "没有子任务超时轨迹"
        assert "agent=order_agent status=COMPLETED" in logs
        assert "模型调用 turnId=" in logs and "工具调用 turnId=" in logs
        print("PASS 主子模型、委派和 MCP 工具均可按 turnId 追踪")
        print("ALL MANAGER MCP E2E CHECKS PASSED")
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
