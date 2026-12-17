"""演示两个真实 MCP 服务的启动、同名工具路由和验签。只连接受信任的本地测试库。"""
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def main():
    jar = Path(os.environ["MCP_SERVER_JAR"]).expanduser().resolve(strict=True)
    env = os.environ.copy()
    ports = {"FIRST": free_port(), "SECOND": free_port()}
    while ports["FIRST"] == ports["SECOND"]:
        ports["SECOND"] = free_port()
    for key, port in ports.items():
        env[f"AGENT_IT_{key}_URL"] = f"http://127.0.0.1:{port}/mcp"
        env[f"AGENT_IT_{key}_SECRET"] = secrets.token_hex(32)
    servers = {}
    with tempfile.TemporaryDirectory() as directory:
        def launch(key):
            print("启动", key, flush=True)
            server_env = dict(os.environ, CALLER_SECRET=env[f"AGENT_IT_{key}_SECRET"])
            with open(Path(directory) / key, "w") as out:
                servers[key] = subprocess.Popen([
                    "java", "-jar", str(jar), "--server.address=127.0.0.1",
                    f"--server.port={ports[key]}", "--spring.flyway.enabled=false",
                    "--spring.sql.init.mode=never", "--spring.datasource.hikari.read-only=true"
                ], env=server_env, cwd=jar.parent, stdout=out, stderr=subprocess.STDOUT)

        try:
            launch("SECOND")
            # 故意延迟 FIRST，观察 SDK 第一次握手失败与 Resilience4j 重试。
            with subprocess.Popen(["mvn", "-Dtest=McpRegistrationIT", "test"], cwd=ROOT, env=env,
                                  stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True) as mvn:
                try:
                    for line in mvn.stdout:
                        if "MCP 启动连接失败" in line and "FIRST" not in servers:
                            launch("FIRST")
                        if any(tag in line for tag in ("MCP 启动连接失败", "MCP 接入完成", "PASS ",
                                                      "Tests run:", "BUILD ", "[ERROR]")):
                            print(line.rstrip(), flush=True)
                    if mvn.wait() or len(servers) != 2:
                        raise SystemExit("演示失败，请检查 JDK、Maven、测试库与 MCP 服务版本")
                finally:
                    if mvn.poll() is None:
                        mvn.terminate()
            for key in ports:
                logs = (Path(directory) / key).read_text()
                expected = f"traceId=demo-{key.lower()} tool=list_orders"
                if sum(expected in line for line in logs.splitlines() if "TEST_MCP_TIMING" in line) != 1:
                    raise SystemExit(f"{key} 端收到的请求与轮次不符")
                print("PASS 服务端日志", expected, "× 1")
        finally:
            for server in servers.values():
                if server.poll() is None:
                    server.terminate()
            for server in servers.values():
                try:
                    server.wait(timeout=12)
                except subprocess.TimeoutExpired:
                    server.kill()
                    server.wait()


if __name__ == "__main__":
    main()
