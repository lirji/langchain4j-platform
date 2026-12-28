#!/usr/bin/env bash
# 只向本次创建的本机内存 SpiceDB 写入样例授权，外部服务配置不得覆盖测试地址。
set -euo pipefail
cd "$(dirname "$0")/.."
auth=${V9_AUTH_ROOT:-../auth-platform}
jar="$auth/auth-platform-server/target/auth-platform-server-0.1.0-SNAPSHOT.jar"
schema="$auth/auth-platform-core/src/main/resources/schemas/knowledge.zed"
test -f "$jar" && test -f "$schema" || { echo "缺少本地授权服务制品或 schema"; exit 1; }
export SPICEDB_KEY=$(openssl rand -hex 32)
export AUTHZ_SERVER_TOKEN=$(openssl rand -hex 32)
export SPICEDB_GRPC_PRESHARED_KEY="$SPICEDB_KEY"
tmp=$(mktemp -d)
pid=""
id=""
cleanup() {
    if [[ -n "$pid" ]]; then kill "$pid" 2>/dev/null || true; wait "$pid" || true; fi
    if [[ -n "$id" ]]; then docker stop "$id" >/dev/null; fi
    rm -f "$tmp/server.log"
    rmdir "$tmp"
}
trap cleanup EXIT
id=$(docker run --rm --pull never -d -p 127.0.0.1::8443 -e SPICEDB_GRPC_PRESHARED_KEY authzed/spicedb:v1.56.2 \
    serve --datastore-engine memory --http-enabled --http-addr=:8443 --telemetry-endpoint="")
export SPICEDB_HTTP="http://127.0.0.1:$(docker port "$id" 8443/tcp | cut -d: -f2)"
python3 - "$schema" <<'PY'
from pathlib import Path
import json,os,time,sys,urllib.request
request=urllib.request.Request(os.environ["SPICEDB_HTTP"]+"/v1/schema/write",
        json.dumps({"schema":Path(sys.argv[1]).read_text()}).encode(),
        {"Authorization":"Bearer "+os.environ["SPICEDB_KEY"],"Content-Type":"application/json"})
client=urllib.request.build_opener(urllib.request.ProxyHandler({}))
for i in range(40):
    try:
        with client.open(request,timeout=3) as result:
            assert result.status==200
        break
    except OSError:
        if i==39:raise
        time.sleep(.25)
PY
AUTHZ_SERVER_SECURITY_ENABLED=true java -jar "$jar" --server.address=127.0.0.1 --server.port=0 >"$tmp/server.log" 2>&1 &
pid=$!
for i in {1..150};do
    port=$(sed -nE 's/.*Tomcat started on port ([0-9]+).*/\1/p' "$tmp/server.log"|tail -1)
    if [[ -n "$port" ]];then break;fi
    kill -0 "$pid" || exit 1
    sleep .25
done
[[ "$port" =~ ^[0-9]+$ ]]
export V9_AUTH_URL="http://127.0.0.1:$port"
curl --noproxy '*' --fail -sS --max-time 10 "$V9_AUTH_URL/actuator/health" >/dev/null
echo "PASS 本机 SpiceDB schema 与带服务身份校验的授权服务已就绪"
if [[ "${1:-}" == --with-objects ]];then
    bash deploy/test-chunking-v9.sh --with-objects
else
    mvn -B -pl knowledge-service -am -Dtest=PublishedEvidenceV9Test -Dsurefire.failIfNoSpecifiedTests=false test
fi
