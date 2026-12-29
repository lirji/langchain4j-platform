"""仅在授权后运行一次固定的合成校准。单进程串行计数，首个上游故障即停止外发。"""
import argparse
import http.server
import json
import os
import secrets
import subprocess
import threading
import urllib.error
import urllib.request
from pathlib import Path


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


class FixtureProxy(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        if (self.path != "/v1/chat/completions"
                or self.headers.get("Authorization") != "Bearer " + self.server.token):
            return self.send_error(403)
        if self.server.stopped or self.server.calls >= self.server.limit:
            return self.send_error(429)
        size = int(self.headers.get("Content-Length", 0))
        if not 0 < size <= 4096:
            return self.send_error(400)
        body = json.loads(self.rfile.read(size))
        messages = body["messages"]
        if (body["model"] != "judge-fixture" or len(messages) != 1
                or messages[0]["role"] != "user" or body["temperature"] != 0):
            return self.send_error(400)
        payload = dict(model="gpt-4o-mini", temperature=0, max_tokens=128 if self.server.citation else 64,
                       messages=[dict(role="user", content=messages[0]["content"])])
        request = urllib.request.Request("https://api.openai.com/v1/chat/completions",
                                         json.dumps(payload).encode(),
                                         {"Authorization": "Bearer " + self.server.key,
                                          "Content-Type": "application/json"})
        self.server.calls += 1
        try:
            with urllib.request.build_opener(NoRedirect()).open(request, timeout=40) as response:
                result = response.read()
            data = json.loads(result)
            print("attempt", self.server.calls, data["model"], data["usage"]["total_tokens"], flush=True)
        except (OSError, ValueError, KeyError) as exc:
            self.server.stopped = True
            print("upstream failure", type(exc).__name__, getattr(exc, "code", ""), flush=True)
            return self.send_error(502)
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(result)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--allow-paid-synthetic", action="store_true", required=True)
    parser.add_argument("--citation", action="store_true",
                        help="仅运行一次固定合成退货条款的引用验证")
    args = parser.parse_args()
    with http.server.HTTPServer(("127.0.0.1", 0), FixtureProxy) as server:
        server.key = os.environ.pop("OPENAI_API_KEY")
        server.token = "sk-" + secrets.token_hex(24)
        server.calls = 0
        server.citation = args.citation
        server.limit = 1 if args.citation else 10
        server.stopped = False
        threading.Thread(target=server.serve_forever, daemon=True).start()
        env = {k: os.environ[k] for k in ("HOME", "PATH", "JAVA_HOME", "LANG", "TMPDIR") if k in os.environ}
        env.update(JUDGE_FIXTURE_PORT=str(server.server_port), JUDGE_FIXTURE_TOKEN=server.token)
        module, test = "eval-service", "JudgeCalibrationTest"
        if args.citation:
            env["V9_CITATION_FIXTURE"] = "true"
            module, test = "conversation-service", "VerifiedCitationStreamV9Test#splitTokensAndOnlyPublicLocations"
        result = subprocess.run(["mvn", "-B", "-pl", module, "-am", "test",
                                 "-Dtest=" + test, "-Dsurefire.failIfNoSpecifiedTests=false"],
                                cwd=Path(__file__).resolve().parents[1], env=env)
        server.shutdown()
        print("upstream attempts", server.calls)
        return result.returncode or int(server.stopped or server.calls != server.limit)


if __name__ == "__main__":
    raise SystemExit(main())
