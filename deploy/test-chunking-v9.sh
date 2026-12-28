#!/usr/bin/env bash
# 隔离回归。仅使用本地镜像，随机回环端口，无挂载，不读取业务 Redis 配置。
set -euo pipefail
cd "$(dirname "$0")/.."
unset V9_MINIO_PORT V9_MINIO_USER V9_MINIO_PASSWORD
[[ $# == 0 || ( $# == 1 && "$1" == --with-objects ) ]] || exit 2
objects=""
marker=""
export V9_RECOVERY_PREFIX="v9-restart-$(openssl rand -hex 16):"
container=$(docker run --pull never -d -p 127.0.0.1::6379 redis:7-alpine redis-server --save "" --appendonly yes --appendfsync always)
cleanup() {
    (docker stop "$container" >/dev/null && docker rm -v "$container" >/dev/null) &
    local stopping=$!
    if [[ -n "${marker:-}" ]]; then rm -f "$marker"; fi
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
marker=$(mktemp)
if [[ "${V9_COLD_PHASE:-}" == restore ]]; then
    # 新进程只持有新业务存储和新授权服务的地址、凭据。恢复用例不参加常规单元测试。
    test -n "${V9_COLD_DIR:-}" && test -s "$V9_COLD_DIR/witness" || exit 2
    mvn -B -Dv9.export.synthetic=true -pl knowledge-service -am -Dtest=ColdRestoreDrillIT -Dsurefire.failIfNoSpecifiedTests=false test
    exit 0
fi
if [[ "${V9_STORES_ONLY:-}" == --stores-only ]]; then
    test -n "${V9_QDRANT_PORT:-}" && test -n "${V9_AUTH_URL:-}" && test -n "${V9_GRAPH_TEST_DB_URL:-}" || exit 2
    mvn -B -Dv9.export.synthetic=true -pl knowledge-service -am -Dtest=KnowledgeAuthzIntegrationTest,ManagedStoresV9Test,PhysicalDrillV9Test,GenerationGraphV9Test,PhysicalGcV9Test,ManagedWithdrawalV9Test -Dsurefire.failIfNoSpecifiedTests=false test
    test "${V9_COLD_PHASE:-}" = capture
    exit 0
fi
mvn -B -Dv9.export.synthetic=true -pl knowledge-service -am \
    '-Dtest=*V9*Test,!PhysicalDrillV9Test,KnowledgeResourceIdsTest,CheckAccessShareTest,KnowledgeAuthzIntegrationTest,ProjectionRestartTest,KnowledgeRuntimeBoundaryConfigTest,ParsedDocumentCodecTest,StructuredDocumentParsingTest,JdbcIngestionContentDedupTest,PreparedIngestionRecoveryTest,ObjectStorageIngestionPreparedStoreTest,DefaultIngestionSinkProcessorTest,IngestionRecoveryTest,KnowledgeVersionGarbageCollectorTest,IngestionAdmissionTest,IngestionWorkerLoopTest,KnowledgeRoleRequestFilterTest' \
    -Dsurefire.failIfNoSpecifiedTests=false test
if [[ "${V9_COLD_PHASE:-}" == capture ]]; then
    # 本组最后写入任务库，避免其他独立测试的库初始化影响待备份样例。
    mvn -B -Dv9.export.synthetic=true -pl knowledge-service -am -Dtest=PhysicalDrillV9Test -Dsurefire.failIfNoSpecifiedTests=false test
fi
python3 - "$container" <<'PY'
from pathlib import Path
from xml.etree import ElementTree
reports = Path("knowledge-service/target/surefire-reports")
suite = ElementTree.parse(reports / "TEST-com.lrj.platform.knowledge.generation.ProjectionCatalogV9Test.xml")
for case in ("memory", "redis"):
    found = suite.find(f".//testcase[@name='{case}']")
    if found is None or any(found.find(tag) is not None for tag in ("failure","error","skipped")):
        raise SystemExit("目录回归未通过")
print("PASS 内存和独立 Redis 目录往返")
import json, os, subprocess, sys, time
suite = ElementTree.parse(reports / "TEST-com.lrj.platform.knowledge.generation.TableTemplateRegistryV9Test.xml")
for case in ("memory", "redis", "lostReplyDoesNotDuplicateOrReplaceApproval"):
    found = suite.find(f".//testcase[@name='{case}']")
    if found is None or any(found.find(tag) is not None for tag in ("failure","error","skipped")):
        raise SystemExit("模板审批回归未通过")

# 只重启本次临时容器。用 Redis 的 JSON 输出比对全部目录字段，避免哈希遍历顺序影响。
container = sys.argv[1]
key = os.environ["V9_RECOVERY_PREFIX"] + "rag:v9:{QQ}:catalog"
def snapshot():
    raw = subprocess.check_output(["docker", "exec", container, "redis-cli", "--json", "HGETALL", key])
    return json.loads(raw)
before = snapshot()
pin = json.loads(Path("knowledge-service/target/v9-template-pin.json").read_text())["pin"]
if [json.loads(v) for k,v in before.items() if k.startswith("templates:job:")] != [pin]:
    raise SystemExit("缺少任务绑定")
for suffix in ("", ":review", ":revoked"):
    if json.loads(before["templates:version:orders:1" + suffix])["digest"] != pin["digest"]:
        raise SystemExit("审批审计记录与任务不一致")
subprocess.run(["docker", "restart", container], check=True, stdout=subprocess.DEVNULL, timeout=45)
for _ in range(40):
    if subprocess.run(["docker","exec",container,"redis-cli","ping"], capture_output=True).stdout.strip() == b"PONG":
        break
    time.sleep(.25)
if before != snapshot():
    raise SystemExit("重启后模板或任务绑定变化")
print("PASS Redis AOF 重启后审批、撤销、任务绑定与回执一致")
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

# 容器重启后宿主随机端口可能改变。第二个 JVM 不沿用旧连接或内存状态。
V9_REDIS_PORT=$(docker port "$container" 6379/tcp | cut -d: -f2)
[[ "$V9_REDIS_PORT" =~ ^[0-9]+$ ]]
mvn -B -pl knowledge-service -am -Dtest=ProjectionRestartTest -Dv9.restart.resume=true \
    -Dsurefire.failIfNoSpecifiedTests=false test
grep -Eq 'errors="0"[^>]*skipped="0"[^>]*failures="0"' \
    knowledge-service/target/surefire-reports/TEST-com.lrj.platform.knowledge.generation.ProjectionRestartTest.xml
echo "PASS Redis AOF 重启和新 JVM 接续扫描、租约与删除增量"
if [[ -n "${V9_MINIO_PORT:-}" ]]; then
    # 将真实归档映射出的合成样例交给会话端，回执已在导出前替换为占位符。
    mvn -B -pl conversation-service -am -Dtest=VerifiedCitationStreamV9Test,SentenceChatV9Test \
        -Dv9.stream.fixture="$PWD/knowledge-service/target/v9-stream.json" \
        -Dsurefire.failIfNoSpecifiedTests=false test
    echo 'PASS 知识服务导出与会话端严格流契约'
fi
if [[ -n "${V9_MINIO_PORT:-}" && -z "${V9_COLD_PHASE:-}" ]]; then
    python3 -B deploy/check-v9-migration.py "$marker"
fi
