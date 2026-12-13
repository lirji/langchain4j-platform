#!/usr/bin/env bash
# 只在本机临时 Redis 上测量，退出时仅关闭本次创建的容器。
set -euo pipefail
cd "$(dirname "$0")/../.."
case "$(docker context inspect --format '{{.Endpoints.docker.Host}}')" in
  unix://*) ;;
  *) echo "需要本机 Docker Unix socket" >&2; exit 1 ;;
esac
case "${DOCKER_HOST:-}" in ''|unix://*) ;; *) exit 1 ;; esac
log=$(mktemp)
trap 'rm -f "$log"' EXIT
id=$(docker run --pull=never --rm -d -p 127.0.0.1::6379 redis:7-alpine redis-server --save '' --appendonly no)
trap 'rm -f "$log"; docker stop "$id" >/dev/null' EXIT
export PERF_REDIS_PORT
PERF_REDIS_PORT=$(docker port "$id" 6379/tcp | cut -d: -f2)
[[ "$PERF_REDIS_PORT" =~ ^[0-9]+$ ]]
for attempt in {1..30}; do
    if docker exec "$id" redis-cli ping | grep -q PONG; then break; fi
    sleep 1
done
docker exec "$id" redis-cli ping | grep -q PONG
# 真实 Redis 共享目录，发现端为固定延迟测试桩。
if [[ "${PERF_CAPABILITY_ONLY:-0}" == 1 ]]; then
    mvn -B -pl interop-service -am "$@" \
        -Dtest=CapabilityCacheBenchmark -Dsurefire.failIfNoSpecifiedTests=false test | tee "$log"
    grep -q '^CAPABILITY cold=32 discovery=1 hot=1000 additional=0$' "$log"
    exit 0
fi
# 独立测网关，避免文档造数与事件循环探针相互干扰。
if [[ "${PERF_GATEWAY_ONLY:-0}" == 1 ]]; then
    mvn -B -pl edge-gateway -am "$@" \
        -Dtest=EdgeRedisRateLimitBenchmark -Dsurefire.failIfNoSpecifiedTests=false test | tee "$log"
    grep -q '^GATEWAY mode=sync n=512 passed=512 ' "$log"
    grep -q '^GATEWAY mode=reactive n=512 passed=512 ' "$log"
    grep -q '^GATEWAY mode=reactive n=64 passed=5 ' "$log"
    exit 0
fi
mvn -B -pl conversation-service,knowledge-service -am "$@" \
    -Dtest=RedisBaselineBenchmark,RedisDocumentPageTest -Dsurefire.failIfNoSpecifiedTests=false test | tee "$log"
for scenario in semantic-scan documents-first-page documents-indexed-page; do
    [[ $(grep -c "^PERF scenario=$scenario " "$log") == 3 ]] || {
        echo "缺少 $scenario 基线结果" >&2
        exit 1
    }
done
