"""使用本次真实导出验证本机 CLI 协议、错误码与凭据边界。"""
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import subprocess
import threading

report = json.loads(Path("knowledge-service/target/v9-inventory.json").read_text())
preview, staged = json.loads(Path("knowledge-service/target/v9-bootstrap.json").read_text())
calls = []
receipt = dict(snapshot="1"*64, epoch=7, readFence=5, sequence=9,
               gate="SUSPENDED", receipt="MATCH", submitEnabled=False)


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):

        assert self.headers["X-Internal-Token"] == "test-auth-token"
        assert self.headers["X-Evidence-Admin"] == "test-admin-token"
        action = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if isinstance(action, dict):
            assert self.path == "/internal/knowledge/generation/bootstrap"
            assert set(action) == {"apply", "digest"}
            assert action["apply"] is (action["digest"] is not None)
            self.send_response(200)
            self.end_headers()
            self.wfile.write(json.dumps(staged if action["apply"] else preview).encode())
            calls.append(action)
            return
        assert self.path == "/internal/knowledge/generation/inspect"
        calls.append(action)
        if action in ("PREVIEW", "RESULT"):
            self.send_response(200)
            self.end_headers()
            self.wfile.write(json.dumps(receipt).encode())
            return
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
        if action in ("preview", "result") and expected in (0, 4):
            assert json.loads(result.stdout) == receipt
        elif expected == 0:
            assert json.loads(result.stdout) == (report["status"] if action == "status" else report)

    try:
        run("status", 0)
        run("inventory", 0)
        report["brokenSources"] = 1
        run("inventory", 4)
        run("inventory", 3)
        run("activate", 2)
        assert calls == ["STATUS", "INVENTORY", "INVENTORY", "INVENTORY"]
        for args, code in [
            ([], 0), (["--dry-run"], 0), (["--apply", staged["digest"]], 0),
            (["--apply", "0"*64], 1), (["--apply", "bad"], 2),
            (["--apply", staged["digest"], "--dry-run"], 2)
        ]:
            result = subprocess.run(["deploy/knowledge-generation", "bootstrap", *args],
                                    env=env, capture_output=True, timeout=10, text=True)
            assert result.returncode == code, result.stderr
            if code == 0:
                assert json.loads(result.stdout) == (staged if "--apply" in args else preview)
        assert len(calls) == 8
        run("submit", 2)
        run("preview", 0)
        receipt["receipt"] = "UNKNOWN"
        run("result", 4)
        receipt["receipt"] = "MISMATCH"
        run("result", 4)
        receipt["submitEnabled"] = True
        run("preview", 1)
        assert calls[8:] == ["PREVIEW", "RESULT", "RESULT", "PREVIEW"]
    finally:
        server.shutdown()
        thread.join()
print("PASS 管理端只读协议、原件缺口、拒绝访问、候选登记与禁用切换")
