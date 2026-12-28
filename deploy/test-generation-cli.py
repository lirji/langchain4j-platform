"""使用本次真实导出验证本机 CLI 协议、错误码与凭据边界。"""
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import subprocess
import threading

report = json.loads(Path("knowledge-service/target/v9-inventory.json").read_text())
calls = []


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        assert self.path == "/internal/knowledge/generation/inspect"
        assert self.headers["X-Internal-Token"] == "test-auth-token"
        assert self.headers["X-Evidence-Admin"] == "test-admin-token"
        action = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        calls.append(action)
        code = 403 if len(calls) == 4 else 200
        self.send_response(code)
        self.end_headers()
        self.wfile.write(json.dumps(report["status"] if action == "STATUS" else report).encode())

    def log_message(self, *args):
        pass


with HTTPServer(("127.0.0.1", 0), Handler) as server:
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    env = dict(os.environ, V9_ADMIN_ORIGIN=f"http://127.0.0.1:{server.server_port}",
               V9_ADMIN_TOKEN="test-admin-token", V9_INTERNAL_TOKEN="test-auth-token")

    def run(action, expected):
        result = subprocess.run(["deploy/knowledge-generation", action, "--dry-run"], env=env,
                                timeout=10, capture_output=True, text=True)
        assert result.returncode == expected, result.stderr
        assert "test-auth-token" not in str(result) and "test-admin-token" not in str(result)
        if expected == 0:
            assert json.loads(result.stdout) == (report["status"] if action == "status" else report)

    try:
        run("status", 0)
        run("inventory", 0)
        report["brokenSources"] = 1
        run("inventory", 4)
        run("inventory", 3)
        run("activate", 2)
        assert calls == ["STATUS", "INVENTORY", "INVENTORY", "INVENTORY"]
    finally:
        server.shutdown()
        thread.join()
print("PASS 管理端只读协议、原件缺口、拒绝访问与禁用写入")
