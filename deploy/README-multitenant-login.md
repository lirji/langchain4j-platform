# Casdoor 多租户登录与验收

[项目首页](../README.md) · [English](../README_EN.md) · [文档索引](../docs/README.md)

每个租户对应一个 Casdoor 组织。多个组织共用一个 Shared Application，前端按组织派生客户端 ID。网关验证身份后，将 `owner` 映射到租户，将 `sub` 映射到用户。

## 配置共享应用

1. 在外部 Casdoor 创建组织、用户和共享应用。共享应用由 built-in 持有，设置 `isShared=true`、`orgChoiceMode=Input`。授予测试账号所需的上传和检索权限。
2. 将门户实际来源加入 CORS 白名单，逐一登记回调地址。本地门户使用 `http://localhost:8093/callback`、`http://localhost:8093/login` 和 `http://localhost:8093/oidc-silent`。Vite 开发环境另行登记 5173 端口。
3. 在本地 `deploy/.env` 配置下表变量。前端构建参数会进入浏览器产物，切勿填写客户端密钥。

| 变量 | 配置要求 |
| --- | --- |
| `SHOWCASE_CASDOOR_CLIENT_ID`、`CASDOOR_AUDIENCES` | 使用相同的共享应用基础客户端 ID，单租户后缀由前端生成 |
| `SHOWCASE_CASDOOR_TENANTS` | 允许登录的组织名，以逗号分隔。双租户验收使用 `acme,beta` |
| `SHOWCASE_CASDOOR_ISSUER`、`CASDOOR_ISSUER` | 与令牌签发方一致，浏览器可以访问 |
| `CASDOOR_JWKS` | 网关容器可访问的签名公钥地址 |

登录时，客户端 ID 为 `<base>-org-<tenant>`。网关根据 `CASDOOR_AUDIENCES` 校验受众家族和组织绑定。新增组织沿用同一基础 ID 时，更新前端白名单并重新构建即可。参见[门户登录说明](../capability-showcase-frontend/README.md#登录)和[网关配置](../edge-gateway/src/main/resources/application.yml)。

## 准备隔离测试环境

已有两个测试组织时可跳过创建步骤。使用 [auth-platform](https://github.com/lirji/auth-platform) 本地栈时，先启动 Casdoor。若要同时验证文档级授权，还需要 SpiceDB 和 auth-platform-server，并启用服务认证。

以下命令在 **auth-platform 仓库**执行，会创建或更新本地测试身份并配置授权关系。通过本地安全渠道设置两个测试密码。脚本可能输出凭据，请勿共享终端记录。

```bash
TENANT=acme USER=alice PASSWORD="${ACME_PASSWORD:?Set ACME_PASSWORD}" WIRE_SPICEDB=1 bash deploy/casdoor-tenant-provision.sh
TENANT=beta USER=carol PASSWORD="${BETA_PASSWORD:?Set BETA_PASSWORD}" WIRE_SPICEDB=1 bash deploy/casdoor-tenant-provision.sh
```

## 启动与重建

回到本项目根目录，完成[整栈准备](../README.md#运行完整平台)。默认使用 `SHOWCASE_AUTH_MODE=oidc`、`EDGE_CASDOOR_ENABLED=true` 和 `EDGE_CASDOOR_MODE=only`。文档级授权默认关闭，验证登录无需开启。

```bash
bash deploy/start-all.sh
```

仅在需要同步验证文档授权时，改用以下命令。先设置知识服务容器可访问的授权服务地址，并通过环境注入服务令牌。为测试用户准备好文档的 `view` 关系。

```bash
export AUTHZ_SERVER_URL="${AUTHZ_SERVER_URL:?Set AUTHZ_SERVER_URL}"
export AUTHZ_SERVER_TOKEN="${AUTHZ_SERVER_TOKEN:?Set AUTHZ_SERVER_TOKEN}"
RAG_AUTHZ_MODE=enforce bash deploy/start-all.sh
```

<details>
<summary>排查旧镜像与登录失败</summary>

- 网关镜像复制已打包的 JAR，前端镜像在构建期读取 Vite 参数。更改代码或登录配置后请重新构建，避免使用 `--no-build`。
- 仅构建镜像时，在根目录执行以下命令。需重新创建容器才会使用新镜像，保持原部署的端口、签名密钥和 Compose 参数一致。

```bash
mvn -pl edge-gateway -am -DskipTests package
SHOWCASE_EDGE_BASE_URL=http://localhost:18080 docker compose -f deploy/docker-compose.yml build edge-gateway capability-showcase-frontend
```

- 看不到组织时检查前端白名单。回调失败时核对地址、CORS 与浏览器缓存。持续返回 401 时检查签发方、公钥可达性、令牌有效期及 `owner` 与 `aud` 的对应关系。

</details>

## 验证租户隔离

使用两个独立浏览器会话访问[工作台](http://localhost:8093)，分别选择 `acme` 和 `beta`，通过授权码和 PKCE 登录。在 acme 的私有知识库上传包含独特句子 `Acme receipt test 4729` 的文件，等待 **READY**。不要共享这份文件。

通过安全渠道将两个会话的有效访问令牌分别注入本地环境变量 `ACME_TOKEN`、`BETA_TOKEN`。不要把令牌写入命令历史或提交到仓库。

```bash
EDGE="http://localhost:${EDGE_HOST_PORT:-18080}"
BODY='{"query":"Acme receipt test 4729","topK":5}'
for token in "${ACME_TOKEN:?Set ACME_TOKEN}" "${BETA_TOKEN:?Set BETA_TOKEN}"; do
  curl -fsS "$EDGE/rag/query" -H "Authorization: Bearer $token" \
    -H 'Content-Type: application/json' -d "$BODY"
  printf '\n'
done
unset token
curl -sS -o /dev/null -w '%{http_code}\n' "$EDGE/rag/query" \
  -H 'Content-Type: application/json' -d "$BODY"
```

- 第一次响应的 `tenantId` 应为 `acme`，在 `hits` 中找到上传文档的 `docId`。
- 第二次应为 `beta`，结果中不得包含该文档。两次查询均为空时，先检查入库状态和授权关系，尚不能证明隔离有效。
- 第三次没有令牌，默认严格模式应返回 **401**。

进一步验证可参考[租户授权冒烟脚本](smoke-rag-tenant-authz.sh)。运行前检查其环境变量、身份夹具和共享操作范围。

## 恢复测试前配置

恢复原有认证模式、组织白名单和 `RAG_AUTHZ_MODE`，按原部署方式重建受影响的服务。切回旧登录方式涉及网关和前端两端配置，参见[登录模式切换](../capability-showcase-frontend/README.md#casdoor-oidc-单点登录)。应用配置回滚不会删除外部组织或授权关系。
