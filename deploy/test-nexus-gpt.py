"""只展开隔离配置，检查所有文本服务的模型与凭据边界，不启动服务。"""
import json
import os
from pathlib import Path
import subprocess

root = Path(__file__).resolve().parent
services = {
    "conversation-service": "chat",
    "workflow-service": "workflow",
    "analytics-service": "analytics",
    "knowledge-service": "knowledge_text",
    "agentscope-orchestrator": "agent",
    "eval-service": "eval",
    "agent-service": "legacy",
}
url = "http://gateway.invalid:19120/v1"
env = {key: os.environ[key] for key in ("PATH", "HOME")}
env["NEXUS_CHAT_URL"] = url
for role in services.values():
    env[f"NEXUS_{role.upper()}_FILE"] = f"/tmp/test-{role}.tsv"
cmd = ["docker", "compose", "--env-file", "/dev/null", "--profile", "*"]
for file in ("docker-compose.yml", "docker-compose.nexus.yml", "docker-compose.nexus-gpt.yml"):
    cmd.extend(["-f", str(root / file)])
cmd.extend(["config", "--format", "json"])
for pin in ("gpt-4.1", "gpt-4.1-mini"):
    if pin != "gpt-4.1":
        env["NEXUS_PINNED_MODEL"] = pin
    config = json.loads(subprocess.check_output(cmd, env=env))
    for service, role in services.items():
        definition = config["services"][service]
        values = definition["environment"]
        secret = f"nexus_{role}"
        assert [item["source"] for item in definition["secrets"]] == [secret]
        assert config["secrets"][secret]["file"] == env[f"NEXUS_{role.upper()}_FILE"]
        if role == "agent":
            assert values["NEXUS_PINNED_MODEL"] == pin
            assert values["NEXUS_BASE_URL"] == url
            assert values["NEXUS_BINDINGS"] == f"/run/secrets/{secret}"
            assert not values["GATEWAY_STANDBY_MODEL"]
        else:
            assert values["PLATFORM_GATEWAY_NEXUSPINNEDMODEL"] == pin
            assert values.get("PLATFORM_GATEWAY_NEXUSBASEURL", values.get("PLATFORM_GATEWAY_NEXUS_BASE_URL")) == url
            assert values.get("PLATFORM_GATEWAY_NEXUSBINDINGS", values.get("PLATFORM_GATEWAY_NEXUS_BINDINGS")) == f"/run/secrets/{secret}"
    for service in ("vision-service", "voice-service"):
        assert not any("PINNED" in k for k in config["services"][service]["environment"])
print("PASS GPT 型号、七个应用的独立项目映射和专用模型隔离")
