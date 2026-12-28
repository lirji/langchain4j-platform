#!/usr/bin/env bash
# 隔离回归。仅使用本地镜像，随机回环端口，无挂载，不读取业务 Redis 配置。
set -euo pipefail
cd "$(dirname "$0")/.."
unset V9_MINIO_PORT V9_MINIO_USER V9_MINIO_PASSWORD
[[ $# == 0 || ( $# == 1 && "$1" == --with-objects ) ]] || exit 2
objects=""
container=$(docker run --pull never --rm -d -p 127.0.0.1::6379 redis:7-alpine redis-server --save "" --appendonly no)
cleanup() {
    docker stop "$container" >/dev/null &
    local stopping=$!
    if [[ -n "$objects" ]]; then docker stop "$objects" >/dev/null; fi
    wait "$stopping"
}
trap cleanup EXIT
if [[ "${1:-}" == --with-objects ]]; then
    export MINIO_ROOT_USER=localtest
    MINIO_ROOT_PASSWORD=$(openssl rand -hex 24)
    export MINIO_ROOT_PASSWORD
    objects=$(docker run --pull never --rm -d -p 127.0.0.1::9000 -e MINIO_ROOT_USER -e MINIO_ROOT_PASSWORD \
        quay.io/minio/minio:latest server /data)
    V9_MINIO_PORT=$(docker port "$objects" 9000/tcp | cut -d: -f2)
    [[ "$V9_MINIO_PORT" =~ ^[0-9]+$ ]]
    export V9_MINIO_PORT V9_MINIO_USER="$MINIO_ROOT_USER" V9_MINIO_PASSWORD="$MINIO_ROOT_PASSWORD"
    unset MINIO_ROOT_USER MINIO_ROOT_PASSWORD
    ready="http://127.0.0.1:$V9_MINIO_PORT/minio/health/ready"
    for attempt in {1..40}; do
        if curl --noproxy '*' --max-time 2 -fs "$ready" >/dev/null; then break; fi
        sleep .25
    done
    curl --noproxy '*' --max-time 2 -fsS "$ready" >/dev/null
fi
V9_REDIS_PORT=$(docker port "$container" 6379/tcp | cut -d: -f2)
export V9_REDIS_PORT
[[ "$V9_REDIS_PORT" =~ ^[0-9]+$ ]]
for attempt in {1..40}; do
    if docker exec "$container" redis-cli ping 2>/dev/null | grep -q PONG; then break; fi
    sleep .25
done
docker exec "$container" redis-cli ping | grep -q PONG
mvn -B -Dv9.export.synthetic=true -pl knowledge-service -am \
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
import os
if os.getenv("V9_MINIO_PORT"):
    suite = ElementTree.parse(reports / "TEST-com.lrj.platform.knowledge.lifecycle.EvidenceArchiveV9Test.xml")
    case = suite.find(".//testcase[@name='isolatedS3ConditionalCreation']")
    if case is None or any(case.find(tag) is not None for tag in ("failure","error","skipped")):
        raise SystemExit("证据对象回归未通过")
    suite = ElementTree.parse(reports / "TEST-com.lrj.platform.knowledge.generation.PublishedEvidenceV9Test.xml")
    case = suite.find(".//testcase[@name='redisAndObjects']")
    if case is None or any(case.find(tag) is not None for tag in ("failure","error","skipped")):
        raise SystemExit("目录与证据联合回归未通过")
    print("PASS 独立 MinIO 条件写入、重放、Redis 登记和逐句回读")
PY
