"""Local-only knowledge-base-service verification and startup. Never write or print the client credentials."""
import argparse
import os
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[1]
CUSTOMER_CONFIG = ROOT.parent / "customer-service-agent/src/main/resources/application.yml"


def local_environment():
    env = os.environ.copy()
    # 仅本机联调用。优先使用完整的环境变量对，不混合两套凭据。
    names = ("KB_CS_KEY", "KB_CS_SECRET")
    if not any(env.get(name) for name in names) and CUSTOMER_CONFIG.is_file():
        config = CUSTOMER_CONFIG.read_text(encoding="utf-8")
        for name in names:
            match = re.search(r"\$\{" + name + r":([^}]+)\}", config)
            if match:
                env[name] = match.group(1)
    if not all(env.get(name) for name in names):
        raise SystemExit("请在环境中提供 KB_CS_KEY 和 KB_CS_SECRET，或准备相邻的 customer-service-agent 工程。")
    # 限定为本机服务，避免误将开发凭据发向其他环境。正式部署直接使用应用的配置项。
    env["AGENT_KNOWLEDGE_ENABLED"] = "true"
    env["AGENT_KNOWLEDGE_URL"] = "http://127.0.0.1:8083/api/v1/knowledge/search"
    return env


def main():
    parser = argparse.ArgumentParser(description="在本机 8083 验证 RAG 检索或运行问答应用")
    parser.add_argument("action", choices=["verify", "run"])
    action = parser.parse_args().action
    os.chdir(ROOT)
    if action == "verify":
        command = ["mvn", "-Dtest=KnowledgeBaseServiceIT", "test"]
    else:
        jar = next((ROOT / "target").glob("agent-learning-*.jar"), None)
        if not jar:
            raise SystemExit("请先执行 mvn package")
        command = ["java", "-jar", str(jar), "--server.address=127.0.0.1"]
    os.execvpe(command[0], command, local_environment())


if __name__ == "__main__":
    main()
