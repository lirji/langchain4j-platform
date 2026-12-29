#!/usr/bin/env bash
# 无宿主卷的临时 MySQL。只有随机回环端口与本轮生成的普通测试账号。
set -euo pipefail
cd "$(dirname "$0")/.."
[[ $# == 0 || ( $# == 1 && "$1" == --stores-only ) ]] || exit 2
export V9_STORES_ONLY="${1:-}"
umask 077
V9_COLD_DIR=$(mktemp -d)
export V9_COLD_DIR V9_COLD_PHASE=capture
touch "$V9_COLD_DIR/start"
export MYSQL_DATABASE="lc4j_mp_it_$(openssl rand -hex 6)"
export MYSQL_USER="audit_$(openssl rand -hex 6)"
export MYSQL_PASSWORD="$(openssl rand -hex 24)"
start_mysql() {
    docker run --pull never -d --rm -p 127.0.0.1::3306 -e MYSQL_RANDOM_ROOT_PASSWORD=yes \
    -e MYSQL_DATABASE -e MYSQL_USER -e MYSQL_PASSWORD mysql:8.4
}
mysql=""
graph_mysql=""
es=""
qdrant=""
cleanup_stores() {
    for id in "$mysql" "$graph_mysql" "$es" "$qdrant"; do
        if [[ -n "$id" ]]; then docker stop "$id" >/dev/null & fi
    done
    wait
    # 只移除本轮创建的合成备份。保留任何未知文件以供核查。
    rm -f "$V9_COLD_DIR/start" "$V9_COLD_DIR/snapshot.json" "$V9_COLD_DIR/ingestion.sql" "$V9_COLD_DIR/witness"
    rmdir "$V9_COLD_DIR"
}
trap cleanup_stores EXIT
mysql=$(start_mysql)
# 图谱与入库的 Flyway 历史独立，临时实例无宿主卷，复用同一镜像和本轮随机普通账号。
graph_mysql=$(docker run --pull never -d --rm -p 127.0.0.1::3306 -e MYSQL_RANDOM_ROOT_PASSWORD=yes \
    -e MYSQL_DATABASE="${MYSQL_DATABASE}_graph" -e MYSQL_USER -e MYSQL_PASSWORD mysql:8.4)
qdrant=$(docker run --pull never --rm -d -p 127.0.0.1::6334 qdrant/qdrant:v1.19.2)
es=$(docker run --pull never --rm -d -p 127.0.0.1::9200 -e discovery.type=single-node \
    -e xpack.security.enabled=false -e "ES_JAVA_OPTS=-Xms512m -Xmx512m" dev-infra/lc4j-elasticsearch:8.15.3-smartcn)
V9_ES_PORT=$(docker port "$es" 9200/tcp | cut -d: -f2)
V9_QDRANT_PORT=$(docker port "$qdrant" 6334/tcp | cut -d: -f2)
export V9_ES_PORT V9_QDRANT_PORT
[[ "$V9_ES_PORT" =~ ^[0-9]+$ && "$V9_QDRANT_PORT" =~ ^[0-9]+$ ]]
curl --noproxy '*' -fsS --retry 180 --retry-connrefused --retry-delay 1 --retry-all-errors \
    --max-time 20 "http://127.0.0.1:$V9_ES_PORT/_cluster/health?wait_for_status=yellow&timeout=15s" >/dev/null 2>&1
probe() {
    docker exec "$1" sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --protocol=tcp -h127.0.0.1 -u"$MYSQL_USER" "$MYSQL_DATABASE" -e "SELECT 1"' >/dev/null
}
for attempt in {1..90}; do
    if probe "$mysql" 2>/dev/null && probe "$graph_mysql" 2>/dev/null; then break; fi
    sleep 1
done
probe "$mysql"
probe "$graph_mysql"
graph_port=$(docker port "$graph_mysql" 3306/tcp | cut -d: -f2)
[[ "$graph_port" =~ ^[0-9]+$ ]]
export V9_GRAPH_TEST_DB_URL="jdbc:mysql://127.0.0.1:$graph_port/${MYSQL_DATABASE}_graph?useSSL=false&allowPublicKeyRetrieval=true&nullCatalogMeansCurrent=true"
bind_mysql() {
    local port
    port=$(docker port "$mysql" 3306/tcp | cut -d: -f2)
    [[ "$port" =~ ^[0-9]+$ ]]
    export MP_INGEST_TEST_DB_URL="jdbc:mysql://127.0.0.1:$port/$MYSQL_DATABASE?useSSL=false&allowPublicKeyRetrieval=true&nullCatalogMeansCurrent=true"
}
export MP_TEST_DB_USER="$MYSQL_USER" MP_TEST_DB_PASSWORD="$MYSQL_PASSWORD"
bind_mysql
bash deploy/test-v9-iam.sh --with-objects

# 此时第一组 JVM、Redis、MinIO 和授权服务均已退出。仅保留物理检索目标，不复用业务真值。
test -s "$V9_COLD_DIR/snapshot.json" && test -s "$V9_COLD_DIR/witness" || exit 1
docker exec "$mysql" sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysqldump -h127.0.0.1 -u"$MYSQL_USER" \
    --single-transaction --no-tablespaces --skip-add-drop-table --skip-add-locks --skip-triggers \
    --set-gtid-purged=OFF --hex-blob "$MYSQL_DATABASE"' >"$V9_COLD_DIR/ingestion.sql"
test -s "$V9_COLD_DIR/ingestion.sql"
original="$mysql"
docker stop "$original" >/dev/null
mysql=""
mysql=$(start_mysql)
[[ "$mysql" != "$original" ]]
for attempt in {1..90}; do
    if probe "$mysql" 2>/dev/null; then break; fi
    sleep 1
done
probe "$mysql"
docker exec -i "$mysql" sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -h127.0.0.1 -u"$MYSQL_USER" "$MYSQL_DATABASE"' \
    <"$V9_COLD_DIR/ingestion.sql"
bind_mysql
export V9_COLD_PHASE=restore
bash deploy/test-v9-iam.sh --with-objects
python3 -B deploy/check-v9-migration.py "$V9_COLD_DIR/start" "$@"
if [[ -n "$V9_STORES_ONLY" ]]; then echo "PASS 存储专项"; exit 0; fi
python3 -B deploy/test-generation-cli.py
echo "PASS 隔离 MySQL、Qdrant、Elasticsearch、Redis、MinIO 和授权服务迁移回归"
