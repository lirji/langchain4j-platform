#!/usr/bin/env bash
# 隔离回归。仅使用本地镜像，随机回环端口，无挂载，不读取业务 Redis 配置。
set -euo pipefail
cd "$(dirname "$0")/.."
container=$(docker run --pull never --rm -d -p 127.0.0.1::6379 redis:7-alpine redis-server --save "" --appendonly no)
trap 'docker stop "$container" >/dev/null' EXIT
V9_REDIS_PORT=$(docker port "$container" 6379/tcp | cut -d: -f2)
export V9_REDIS_PORT
[[ "$V9_REDIS_PORT" =~ ^[0-9]+$ ]]
for attempt in {1..40}; do
    if docker exec "$container" redis-cli ping 2>/dev/null | grep -q PONG; then break; fi
    sleep .25
done
docker exec "$container" redis-cli ping | grep -q PONG
mvn -B -pl knowledge-service -am \
    '-Dtest=*V9*Test,KnowledgeRuntimeBoundaryConfigTest,ParsedDocumentCodecTest,StructuredDocumentParsingTest' \
    -Dsurefire.failIfNoSpecifiedTests=false test
python3 - <<'PY'
from pathlib import Path
from xml.etree import ElementTree
reports = Path("knowledge-service/target/surefire-reports")
suite = ElementTree.parse(reports / "TEST-com.lrj.platform.knowledge.generation.ProjectionCatalogV9Test.xml")
for case in ("memory", "redis"):
    found = suite.find(f".//testcase[@name='{case}']")
    if found is None or any(found.find(tag) is not None for tag in ("failure","error","skipped")):
        raise SystemExit("目录回归未通过")
print("PASS 内存和独立 Redis 目录往返")
PY
