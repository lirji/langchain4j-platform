#!/usr/bin/env bash
# 使用本机已有的 pgvector 镜像，临时库仅绑定回环地址，退出时连同匿名卷一起清理。
set -euo pipefail
cd "$(dirname "$0")/.."
HARNESS_PGVECTOR_PASSWORD=$(openssl rand -hex 24)
export HARNESS_PGVECTOR_PASSWORD
container=$(POSTGRES_PASSWORD="$HARNESS_PGVECTOR_PASSWORD" docker run -d --pull=never \
    -e POSTGRES_PASSWORD -p 127.0.0.1::5432 pgvector/pgvector:pg16)
trap 'docker rm -fv "$container" >/dev/null' EXIT
for attempt in {1..60}; do
    if docker exec "$container" pg_isready -h 127.0.0.1 -U postgres >/dev/null; then
        break
    fi
    sleep 1
done
docker exec "$container" pg_isready -h 127.0.0.1 -U postgres
binding=$(docker port "$container" 5432/tcp)
export HARNESS_PGVECTOR_PORT="${binding##*:}"
[[ "$HARNESS_PGVECTOR_PORT" =~ ^[0-9]+$ ]]
mvn -B -pl knowledge-service -am test -Dtest=PgVectorCompatibilityTest -Dsurefire.failIfNoSpecifiedTests=false
# 上游模块没有同名测试，允许其空跑后仍须证明目标测试实际执行。
python3 - <<'CHECK'
from xml.etree import ElementTree
suite = ElementTree.parse("knowledge-service/target/surefire-reports/TEST-com.lrj.platform.knowledge.store.PgVectorCompatibilityTest.xml")
if not any(case.find("skipped") is None for case in suite.findall("testcase")):
    raise SystemExit("pgvector compatibility test did not run")
CHECK
