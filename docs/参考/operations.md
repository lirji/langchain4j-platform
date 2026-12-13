# 运行与配置手册

本手册面向本地起栈、部署与排障，覆盖前置依赖、启动命令、按能力分组的环境变量，以及常见问题。
所有配置项均以各服务 `src/main/resources/application.yml` 和 `deploy/docker-compose.yml` 源码为准；表格里的“默认值”就是 yml 里 `${ENV:default}` 的 default，未显式给出 `${ENV}` 包装的项会标注为「属性」（只能经 config-server 或 JVM 参数设置）。

平台由 **7 个共享库**（`platform-security` / `platform-observability` / `platform-gateway-client` / `platform-protocol` / `platform-audit` / `platform-metering` / `platform-eventbus`，无主类，靠自动装配自注册）加 **一批微服务**（`edge-gateway` / `config-server` / `auth` / `conversation` / `workflow` / `analytics` / `knowledge` / `agent` / `async-task` / `channel` / `interop` / `eval` / `vision` / `voice` / `order`）组成。另有前后端分离的 **`capability-showcase-frontend`**（:8093，Vue3 静态 SPA / nginx，独立部署，不属于 Maven 构建）。

两层网关：

- **`edge-gateway`（:8080）** —— 唯一对外入口。按入站凭据换发短时内部 JWT（`X-Internal-Token`），按路径路由到各服务。三条签发路径按 order 排列：`CasdoorTokenExchangeFilter`（Casdoor Bearer，order -120，**默认开 + `only`**，严格 Casdoor-only）→ `SessionBearerAuthFilter`（会话 Bearer，order -110）→ `ApiKeyToInternalTokenFilter`（校验 `X-Api-Key`，order -100）。`only` 档下后两条遗留凭据被拒（401），本地无 Casdoor 时切 `EDGE_CASDOOR_MODE=dual` 或 `EDGE_CASDOOR_ENABLED=false` 回退。
- **LiteLLM（:4000，外部，非 Java 模块）** —— LLM 网关。所有模型调用走一个 OpenAI 兼容端点，provider 路由/failover/模型名映射都在 `deploy/litellm/config.yaml` 里。

---

## 1. 本地前置条件

| 依赖 | 版本 / 说明 |
|---|---|
| JDK | 21（Spring Boot 3.3.5，Java 21） |
| Maven | 系统 `mvn`（无 wrapper） |
| Docker / Docker Compose | 起本地整网基础设施与服务镜像 |
| Ollama | 可选本机后端；当前仅保留 `llama3.1` 作为 `chat-default` 的故障回退。embedding、rerank 和视觉分别已切到百炼 `text-embedding-v4`、`qwen3-rerank`、`qwen3-vl-plus` |
| LiteLLM | 由 compose 提供；不用 compose 时需自行准备一个可达的 OpenAI 兼容端点，并把 `GATEWAY_BASE_URL` 指过去。compose 的 `chat-default` 默认映射 DeepSeek，需宿主环境 `DEEPSEEK_API_KEY` |

> **单测零外部依赖**：测试是纯 POJO（不加载 Spring context），`mvn test` 无需任何基础设施。
> **两套「默认」需分清**：① application.yml 裸跑层多数行为增强已开启，但 embedding 仍默认
> `hash`；knowledge-service 单跑仍期望 qdrant/redis/mysql/ES。② Docker/Helm 部署层叠加真实基础设施，
> 并将模型覆盖为百炼 `text-embedding-v4` + `qwen3-rerank`；Docker 的
> `vision-default` 再映射到百炼 `qwen3-vl-plus`。真正零依赖单跑需显式切
> `in-memory` + `hash` 并关闭 ES/外部增强。

---

## 2. 起栈命令

```bash
# 1. 构建全部（platform-* 共享库必须先构建，package 会一并处理）
mvn -DskipTests package

# 2. 起整套本地栈（LiteLLM + Redis + MySQL + Kafka + Qdrant + Elasticsearch/Kibana
#    + config-server + 各服务含 auth + edge-gateway + 前端 nginx）
docker compose -f deploy/docker-compose.yml up --build

# 校验 compose 展开后的最终配置
docker compose -f deploy/docker-compose.yml config

# 验证 Compose/Helm 的 non-root、只读根文件系统、Secret 最小注入、NetworkPolicy、PDB/HPA
bash deploy/test-runtime-hardening-config.sh

# —— 推荐用一键脚本（自动本机端口重映射避开 apollo 占用的 8080/8090/3306）——
bash deploy/start-all.sh      # 全 docker（后端 + 基础设施 + 前端 nginx :8093）；网关落 :18080
bash deploy/start-dev.sh      # 后端 docker + 前端 vite dev(:5173, HMR)；日常改前端用
bash deploy/start-local.sh    # 仅后端应用服务（基础设施保持运行）；加 --all 连基础设施、--build 先打 jar

# 3. 不用 Docker 单跑某个服务（需本机有 LiteLLM 或把 base-url 指向可用 OpenAI-compat 端点）
mvn -pl conversation-service spring-boot:run   # :8081
mvn -pl edge-gateway spring-boot:run           # :8080

# 4. 演示 / 冒烟脚本
bash deploy/seed-kb.sh             # 灌 sample-docs 示例知识库并跑检索验证（--purge 先删 / --public 灌公共库）
bash deploy/rag-demo.sh            # RAG 单文档闭环演示（上传→列表→检索→查单，--with-llm 打 /chat /agent）
bash deploy/smoke-qdrant-rag.sh    # 纯向量 RAG 冒烟（断言 source 全为 vector）
bash deploy/smoke-es-hybrid-rag.sh # ES 全文混排冒烟（断言 hits 含 source∈{es,hybrid}）
bash deploy/smoke-rag-tenant-authz.sh # 跨服务 RAG 租户/文档级 ReBAC required E2E（断言租户隔离 + enforce 下只返回有 view 权限的文档；需全栈 enforce + edge Casdoor only + auth-platform 全栈，不可 skip）
bash deploy/smoke-rbac.sh          # 登录→角色展开→边缘换发内部 JWT→role-admin 门→409/403 护栏
bash deploy/smoke-a2a.sh           # A2A 对外冒烟（agent-card / message/send / deep-research 异步 Task）
bash deploy/smoke-nl2sql.sh        # NL2SQL / ChatBI 冒烟（走 edge-gateway 打 /chat/sql、/analytics/sql）
bash deploy/smoke-failover.sh      # LiteLLM 双上游故障转移冒烟（用 deploy/docker-compose.failover.yml，独立栈）
```

> `smoke-a2a.sh` / `smoke-nl2sql.sh` 不自起栈、默认打 `:18080`（对齐 `start-*.sh` 的网关端口约定）；若你的网关在别处，传 `BASE_URL=http://localhost:8080 bash deploy/smoke-a2a.sh` 覆盖。

测试命令：

```bash
mvn test                                    # 全量测试
mvn -pl knowledge-service test              # 单模块
mvn -pl agent-service -am test              # 模块 + 上游共享库
mvn -pl platform-security -Dtest=InternalTokenTest test   # 单类（务必带 -pl）
```

---

## 3. 服务端口一览

| 服务 / 组件 | 端口 | 经网关暴露的路径前缀 | 说明 |
|---|---:|---|---|
| edge-gateway | 8080（`start-all.sh` 宿主重映射 18080） | —（对外入口本身） | 校验入站凭证（默认 Casdoor Bearer），换发内部 JWT |
| conversation-service | 8081 | `/chat`、`/chat/**` | Chat + 可选 RAG 增强、语义缓存、级联 |
| workflow-service | 8082 | `/workflow`、`/workflow/**` | Flowable 退款审批流 + outbox |
| analytics-service | 8083 | `/chat/sql`、`/analytics`、`/analytics/**` | NL2SQL / ChatBI |
| knowledge-service | 8084 | `/rag`、`/rag/**`、`/knowledge`、`/knowledge/**` | 混合 RAG + GraphRAG |
| agentscope-orchestrator | 8085（宿主 18085） | `/agent`、`/agent/**` | AgentScope 权威编排 |
| agent-service | 8085 | 默认不路由 | 旧 Java 整服务回滚目标 |
| async-task-service | 8086 | `/async`、`/async/**` | 通用任务中心、SSE、webhook outbox |
| channel-service | 8087 | `/channel`、`/channel/**` | 渠道出站/回调 + 可选 Kafka 事件 |
| interop-service | 8088（启动脚本宿主重映射 18089） | `/interop`、`/interop/**`、`/.well-known/agent-card.json` | A2A + MCP surface |
| eval-service | 8089 | `/eval`、`/eval/**` | 回归测试客户端 |
| vision-service | 8090（`start-all.sh` 宿主重映射 18091） | `/vision`、`/vision/**` | 多模态图像描述（caption/describe） |
| voice-service | 8091 | `/voice`、`/voice/**` | ASR + 对话 + TTS 语音闭环 |
| auth-service | 8092 | `/auth`、`/auth/**` | 账号登录 / 注册 / 刷新 / RBAC 管理 |
| order-service | 8093（宿主 8094） | `/orders`、`/orders/**` | 按订单号只读查订单（agent order_query 下游）；持久化 MySQL、按租户隔离。宿主机 8093 被展示前端占用，compose 映射 8094 |
| tax-service | 8094（宿主 8095） | `/tax`、`/tax/**` | 无状态发票一致性审查；`tax-review` scope；RAG/AI 可独立关闭并确定性降级 |
| config-server | 8888 | 不经网关 | 集中配置分发（可选） |
| capability-showcase-frontend | 8093 | 不经网关（浏览器跨域直调） | 能力展示前端（Vue3 静态 SPA / nginx） |
| LiteLLM | 4000 | 不经网关 | LLM 网关 |
| MySQL | 3306（脚本重映射 13307） | — | 本地数据库（含 auth 库） |
| Redis | 6379（启动脚本宿主重映射 16379） | — | RAG registry / metering / 限流 / 语义缓存 存储 |
| Qdrant | 6333(HTTP) / 6334(gRPC) | — | 向量库（默认向量后端） |
| Elasticsearch | 9200 | — | RAG 全文 BM25 混排索引（smartcn，默认开启） |
| Kibana | 5601 | — | ES 查询 UI（Dev Tools） |
| Kafka | 9092 | — | 事件总线 / channel 事件 broker |

> 网关路由表见 `edge-gateway/src/main/resources/application.yml` 的 `spring.cloud.gateway.routes`。`/.well-known/agent-card.json` 是 A2A 发现别名，在 `ApiKeyToInternalTokenFilter` 里免鉴权放行，其余 `/interop/**` 仍需鉴权。

---

## 4. 鉴权与租户

**当前默认 = Casdoor SSO ONLY**（`EDGE_CASDOOR_ENABLED=true` + `EDGE_CASDOOR_MODE=only`）：非 open-path 请求须带**外部 Casdoor 签发的 `Authorization: Bearer <Casdoor JWT>`**，网关 JWKS 验签后换发内部 JWT（见第 4.2 节），tenant 恒取 token 的 `owner`。此档下 api-key / 登录会话 Bearer 会被拒（401）。

要用下面两种**遗留凭据**（本地无 Casdoor 时的常用路径），须先把边缘切到 `EDGE_CASDOOR_MODE=dual`（验不过再回退旧凭据）或 `EDGE_CASDOOR_ENABLED=false`（经网关 :8080，任选其一）：

1. **`X-Api-Key`**：网关按 api-key 查租户绑定，签发短时内部 JWT。
2. **`Authorization: Bearer <会话 accessToken>`**：先 `POST /auth/login` 拿会话令牌，网关 `SessionBearerAuthFilter`（order -110，早于 api-key filter -100）验签会话令牌后换发内部 JWT。

三条路径产出同形状的 `X-Internal-Token`，下游只认它、对 Casdoor / 登录 / api-key 无感知（详见第 4.1 / 4.2 节）。

```bash
# 方式一：api-key
curl -s -X POST 'http://localhost:8080/chat?chatId=u1' \
  -H 'X-Api-Key: dev-key-acme' \
  -H 'Content-Type: application/json' \
  -d '{"message":"用一句话介绍你自己"}'
# 期望：{"reply":"...","tenantId":"acme","userId":"alice",...}

# 方式二：登录换会话令牌，再带 Bearer 调业务接口
TOKEN=$(curl -s -X POST 'http://localhost:8080/auth/login' \
  -H 'Content-Type: application/json' \
  -d '{"username":"alice","password":"demo12345"}' | python3 -c 'import sys,json;print(json.load(sys.stdin)["accessToken"])')
curl -s -X POST 'http://localhost:8080/chat?chatId=u1' \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"message":"用一句话介绍你自己"}'
```

### 内置开发 api-key（以 `edge-gateway` 的 `platform.security.api-keys` 为准）

| api-key | 租户 | 用户 | scopes |
|---|---|---|---|
| `dev-key-acme` | acme | alice | chat, ingest, approve, agent, channel, eval, vision, voice |
| `dev-key-globex` | globex | bob | chat |
| `dev-key-tenantA-admin` | tenantA | analyst-a | chat, analytics |
| `dev-key-acme-ingest` | acme | alice | chat, ingest |

> 下游业务端点默认 `authentication-required: true` 且 `allow-api-key-fallback: false`，没有有效内部 JWT 即 401；仅 health/info 探针开放。需要直连调试时才显式开启 `INTERNAL_API_KEY_FALLBACK=true`，不要用于生产。

### 登录账号（auth-service demo 种子，口令 `AUTH_DEMO_PASSWORD`，默认 `demo12345`）

| 用户名 | 租户 | 角色 | 有效 scopes 要点 |
|---|---|---|---|
| `alice` | acme | admin | 全量 + `role-admin` + `public-ingest`（可调后端 `/auth/admin/**` API；前端 RBAC 控制台已移除） |
| `bob` | globex | viewer | chat |
| `analyst-a` | tenantA | analyst | chat, analytics |

> 登录账号与上表 api-key 的租户/scope 镜像对齐——「登录」与「手输 api-key」拿到一致身份。

### 4.1 登录、会话与 RBAC（auth-service，:8092）

- **会话令牌**：`SESSION_JWT_SECRET`（auth 签发 / edge 验签共用，≥32 字节，与内部密钥分离）。会话 accessToken 默认 60min（`SESSION_ACCESS_TTL`），刷新令牌默认 7d（`SESSION_REFRESH_TTL`，仅哈希存库，经 httpOnly cookie 收发）。
- **刷新/登出**：`POST /auth/refresh`（用刷新 cookie 一次性轮转）、`POST /auth/logout`（撤销会话）。跨域直调网关时刷新 cookie 需 `AUTH_COOKIE_SAME_SITE=None` + `AUTH_COOKIE_SECURE=true`（同源 nginx 反代可用默认 Lax/false）。
- **RBAC**：`AUTH_RBAC_ENABLED`（yml 默认 false / compose demo true）开启后 `/auth/admin/**` 管理面可用，需 `role-admin` scope；写端点再受 `AUTH_RBAC_ADMIN_WRITES_ENABLED`（关→503）与 `If-Match` 乐观锁（缺失 428 / 冲突 412）约束。`AUTH_RBAC_BOOTSTRAP_ADMIN_USERS`（默认 `alice`）指定初始 admin。
- **存储**：`AUTH_STORE`（yml `in-memory` / compose `jdbc`）；jdbc 档使用独立迁移阶段预建的 `USERS`/`USER_ROLE`/`ROLES`/`ROLE_SCOPE`/`AUTH_SESSION`（`AUTH_DB_URL`/`_USER`/`_PASSWORD`），缺 schema 会启动失败。种子 `AUTH_SEED_ENABLED`（默认 true，生产建议 false）。自助注册 `AUTH_REGISTRATION_ENABLED`（默认 false，须与 RBAC 同开）。

### 4.2 Casdoor SSO Bearer（边缘身份切换，`edge.casdoor.*`，**默认开 + `only`**）

边缘接**外部 Casdoor（OIDC/SSO 身份，非本仓库模块）**签发的 JWT 作**默认凭据**：`CasdoorTokenExchangeFilter`（order **-120**，早于会话 -110 / api-key -100）用 **JWKS 验签** Casdoor JWT，通过后**剥掉入站 `X-Internal-Token`/`Authorization`/`X-Api-Key`**（防伪造、Casdoor token 不进内网），从 claims 取 `owner`（租户）/`sub`（用户）/scope/`groups`→部门，重新签发内部 JWT。**总开关默认开**——`EDGE_CASDOOR_ENABLED=true`（默认）装配此 filter/decoder；置 `false` 则全不装配、回到 api-key/会话双凭据。入站 `X-Internal-Token` 的剥离**不依赖**此开关：常驻 `InboundInternalHeaderStripFilter`（order **-140**）对每个请求无条件剥离；api-key filter 只按 exchange 属性（`EdgeAuthenticatedTenant`，仅由验签成功的 filter 写入）判断「已认证」，不按内部头是否存在——关闭 Casdoor 后客户端自带内部头一律 401。

- **`only`（默认，最终态）**：无 Bearer 或验签失败 → 直接 **401**，**不回退**旧凭据；且要求 `tenant-claim=owner`（启动即校验，否则 fail-fast）。
- **`dual`（灰度回滚）**：有合法 Casdoor Bearer 就用它换发；无 Bearer 或验签失败 → **透传**给会话 / api-key filter 兜底（本地无 Casdoor 或过渡期用）。
- **audience 绑定**：接受 `aud == <base>`（传统单 app）或 `aud == <base>-org-<org>`（Casdoor Shared Application，且已验签 `owner` 必须 == `<org>`），否则 401。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `EDGE_CASDOOR_ENABLED` | `true` | 总开关；默认开、装配 Casdoor filter/decoder；关时回到 api-key/会话双凭据 |
| `EDGE_CASDOOR_MODE` | `only` | `only`（默认，仅 Casdoor，失败 401、无回退）或 `dual`（Casdoor 优先、失败回退旧凭据）；仅此二值 |
| `CASDOOR_ISSUER` | `http://localhost:8000` | Casdoor issuer（校验 `iss`） |
| `CASDOOR_JWKS` | `http://localhost:8000/.well-known/jwks`（compose `http://host.docker.internal:8000/.well-known/jwks`） | JWKS 端点（RS256 验签公钥，自动缓存/轮转） |
| `CASDOOR_AUDIENCES` | `ragshared0client00000001`（compose `ragshared0client00000001,ea46d9a8033b0be2d8ed`） | 允许的 audience 基名（逗号分隔），须与 Casdoor 应用 client_id 一致 |
| `CASDOOR_SCOPE_CLAIM` / `CASDOOR_SCOPE_NAME_FIELD` | `permissions` / `name` | 从 Casdoor JWT 提取 scope 的 claim 名与对象内字段名 |

> 默认 `only` 已启用，需先起外部 Casdoor 并配好 org/应用/组；本地无 Casdoor 时先 `EDGE_CASDOOR_MODE=dual`（回退旧凭据）或 `EDGE_CASDOOR_ENABLED=false`。灰度上线可先 `dual` 再切 `only`；`enabled=true` 但 `jwk-set-uri`/`issuer`/`audiences` 缺失将启动即失败。部门来自 Casdoor 嵌套 group（`<org>/<group>` 且同 org 前缀，唯一命中才生效，0 个或多个 → 空、不阻断登录），随内部 JWT 的可选 `dept` claim 传给下游做部门级知识隔离。

### 内部 JWT 签名（`platform.security.*`）

| 属性 / 变量 | 默认值 | 说明 |
|---|---|---|
| `INTERNAL_JWT_SECRET`（→ `platform.security.jwt-secret`） | `dev-only-internal-secret-change-me-please-32b` | HS256 对称密钥，**必须 ≥32 字节**；生产走 Vault / K8s Secret |
| `platform.security.jwt.algorithm` | `HS256` | `HS256`（对称，用上面的 secret）或 `RS256`（非对称） |
| `platform.security.jwt.private-key` | 空 | `RS256` 时 edge-gateway 用它签发；PEM（含头尾）或纯 base64，PKCS#8 |
| `platform.security.jwt.public-key` | 空 | `RS256` 时下游用它验签；PEM 或纯 base64，X.509 |
| `platform.security.jwt.issuer` | `langchain4j-platform` | 必须与所有签发/验签节点一致 |
| `platform.security.jwt.audience` | `platform-internal` | 内部 token 只允许这一项 audience，混合 audience 拒绝 |
| `platform.security.jwt.key-id` | `platform-internal-v1` | JOSE `kid`，用于显式轮换和拒绝退休 key |
| `platform.security.jwt.clock-skew` | `5s` | 允许的最大时钟偏差，配置上限 30 秒 |
| `platform.security.jwt-ttl` | `5m` | 内部 JWT 有效期（仅覆盖一次调用链） |
| `platform.security.internal-header` | `X-Internal-Token` | 内部 JWT 承载头名 |
| `platform.security.api-key-header` | `X-Api-Key` | 外部 api-key 头名（仅边缘识别） |

> Helm 通过 `PLATFORM_SECURITY_JWT_*` 统一注入上述非敏感安全上下文。轮换或切 RS256 时须先
> 升级全部 edge 签发副本，等待至少一个 `jwt-ttl`，再升级严格验签下游；同时给 edge 配
> `private-key`、给所有下游配 `public-key`。错 issuer/audience/kid/token-use、缺 jti/iat 或超长 TTL
> 均返回 401，不提供生产兼容降级。

### async-task worker JWT（`platform.security.async-worker.*`）

`POST .../lease`、`PATCH .../status` 与 `POST .../events` 不接受普通内部 JWT，只接受
`X-Async-Worker-Token`。令牌使用独立 HS256 key，严格绑定 service/tenant/actor/worker/task/action，
TTL 30～120 秒；状态和事件写入还要求当前未过期租约。用户侧 list/get/stream/cancel 则按
`tenant + owner user` 授权，同租户其他用户返回 404。

生产密钥 `ASYNC_TASK_WORKER_JWT_SECRET` 只能挂载到 `async-task-service` verifier 和实际 worker
（AgentScope、workflow、knowledge-ingest-worker；legacy agent 仅在回滚 profile），不得复用内部、
confirmation 或 downstream key。issuer/audience/kid/header/TTL 由 Compose/Helm 显式统一；轮换时
先同时兼容 signer/verifier，再排空旧 TTL。回滚不得重新开放普通 JWT 访问 worker API。

### 出站 HTTP 连接池、deadline 与故障隔离

`platform-security` 为 Spring `RestTemplateBuilder` 统一启用 Apache HttpClient 5 持久连接池，并给
每个由 Boot builder 创建的 `RestTemplate` 装配同一个 `OutboundHttpResilienceInterceptor`。
入站 `X-Request-Deadline-Ms` 是 Unix epoch 毫秒：服务会拒绝非法/已过期值，并把过远的 deadline
截到 `max-inbound-deadline`；出站再取父 deadline 与本地默认 deadline 的较小值传播。

| 属性 / 变量 | 默认值 | 说明 |
|---|---:|---|
| `PLATFORM_SECURITY_HTTP_RESILIENCE_ENABLED` | `true` | 全局出站隔离与 deadline filter；只用于紧急镜像兼容回滚 |
| `PLATFORM_SECURITY_HTTP_RESILIENCE_DEADLINE_HEADER` | `X-Request-Deadline-Ms` | 绝对 deadline header |
| `PLATFORM_SECURITY_HTTP_RESILIENCE_DEFAULT_DEADLINE` | `30s` | 无更短父 deadline 时的单跳上限 |
| `PLATFORM_SECURITY_HTTP_RESILIENCE_MAX_INBOUND_DEADLINE` | `5m` | 入站可声明的最大剩余时限 |
| `PLATFORM_SECURITY_HTTP_RESILIENCE_MAX_CONCURRENT_PER_ORIGIN` | `64` | 每个 `scheme://host:port` 的非阻塞 bulkhead；满时立即拒绝 |
| `PLATFORM_SECURITY_HTTP_RESILIENCE_CIRCUIT_FAILURE_THRESHOLD` | `5` | 连续传输异常/5xx 后开启熔断 |
| `PLATFORM_SECURITY_HTTP_RESILIENCE_CIRCUIT_RECOVERY` | `15s` | open 窗口；到期只允许一个 half-open 探针 |

对话请求有剩余预算时，访问知识库还会按 `CONVERSATION_RAG_READ_TIMEOUT`（默认 `3s`）缩短传播给召回任务的截止时间。该子调用结束后恢复对话预算。并行召回超时会尝试中断执行中的任务并清理排队项。绝对时间依赖服务时钟同步，不能替代客户端的连接和读取超时。

流式对话在检索后按剩余预算设置 SSE 超时，上限 120 秒。默认启用的入站过滤器在未给截止头时分配 30 秒，因此慢流可能比旧版提前关闭。需要更长时间的调用方可传明确的绝对截止时间，仍受服务端上限约束。观察 504、RAG 空上下文降级、流式连接提前关闭及下游实际在途数，确认模型客户端能响应取消。

调用方仍必须配置比业务 deadline 更紧的 connect/read timeout；拦截器不重试请求。4xx 不计入熔断，
传输异常与 5xx 计入。读取能力可返回明确 unavailable 或使用已有的空结果/原顺序降级（例如 rerank
失败保留初始检索顺序）；退款、审批、回调等副作用不得因网络错误自动重放，也不得伪造成功。
生产关闭此保护只允许作为短时兼容回滚，并应同时停止扩量；不得通过关闭 deadline 来掩盖慢依赖。

### 网关限流（`edge-gateway` 的 `app.rate-limit`）

Redis 模式由响应式客户端执行令牌桶 Lua。`EDGE_RATE_LIMIT_REDIS_TIMEOUT` 默认 `1s`，必须为正时长，仅限制等待限流判定的时间。超时、连接错误或缺失结果沿用故障放行策略，Micrometer 计数器 `edge.rate.limit.redis.fallback` 增加。限流超时不重试，服务端可能已扣减。下游错误不触发该降级。

上线时同时观察降级计数增量、429 比例、Redis 延迟和网关尾延迟。持续降级意味着配额可能失效，特别要检查登录和回调入口。先排查连接与负载，再决定是否调整等待时长。回滚可恢复上一版网关及其配套共享库，复用原桶，无需清 Redis。

默认开启（`enabled: true`，`store: redis`，`RATE_LIMIT_STORE=redis`；单机无 redis 时设 `in-memory`）。按 scope 每分钟配额：`chat=60`、`agent=20`、`stream=20`、`ingest=5`、`eval=5`、`default=120`；匿名请求乘以 `anonymous-multiplier=0.2`。

**免鉴权入口也限流**（这些路径没有租户身份，早期被整体跳过，是公网上唯一无速率保护的面）：按**客户端 IP** 限桶。

| family | 覆盖路径 | 默认 QPM | 变量 |
|---|---|---|---|
| `auth` | `/auth/login`、`/auth/register`、`/auth/refresh`、`/auth/logout`、`/auth/public-config` | 30 | `RATE_LIMIT_AUTH_QPM` |
| `channel-callback` | `/channel/feishu/events`、`/channel/dingtalk/events` | 600 | `RATE_LIMIT_CHANNEL_CALLBACK_QPM` |

`/actuator/**`、`/health`、`/.well-known/**` 仍不限流（限流探针会误伤存活检查）。

客户端 IP 默认只取 **TCP 对端地址**，不信任任何请求头——`X-Forwarded-For` 可被伪造，默认信任等于让攻击者每个请求换一个假 IP 绕开限流。边缘前面确有会**覆写**该头的可信代理/LB 时才设 `RATE_LIMIT_CLIENT_IP_HEADER=X-Forwarded-For`（取第一跳）；不设且部署在 LB 后面，则所有请求共享同一个 IP 桶，需相应放大上面两个限额。`store=in-memory` 时限单 JVM（多副本各一份桶），多副本部署必须 `redis`。

---

## 5. LLM 网关（所有调 LLM 的服务共用 `platform.gateway.*`）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `GATEWAY_BASE_URL` | `http://localhost:4000/v1` | LiteLLM / OpenAI 兼容 base-url（compose 内为 `http://litellm:4000/v1`） |
| `GATEWAY_API_KEY` | `sk-litellm-master` | 模型网关 key（compose 用 `LITELLM_MASTER_KEY`） |
| `GATEWAY_MODEL` | `chat-default` | 逻辑 chat 模型名（映射到 LiteLLM `model_list`） |

> Java 代码里没有任何 provider `switch` —— provider 路由/failover/模型名映射全在 `deploy/litellm/config.yaml`。`eval-service` 只配 `base-url` + `api-key`（judge/embedding 断言用）。

---

## 6. 集中配置（config-server，可选）

各服务通过 `spring.config.import: "optional:configserver:${CONFIG_SERVER_URI:http://localhost:8888}"` 接入。**刻意用 `optional`：config-server 不可达也不阻断启动**，各服务本地 `${ENV:default}` 兜底继续生效。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `CONFIG_SERVER_URI` | `http://localhost:8888` | 各客户端拉配置的地址 |
| `CONFIG_SERVER_PORT` | `8888` | config-server 监听端口 |
| `SPRING_PROFILES_ACTIVE` | `native` | `native`（读打包进 jar 的 `classpath:/config/`，即开即用）或 `git` |
| `CONFIG_SERVER_NATIVE_SEARCH_LOCATIONS` | `classpath:/config/` | native 后端搜索路径，也可指 `file:./config/` |
| `SPRING_CLOUD_CONFIG_SERVER_GIT_URI` | 示例占位 | 切 git 后端时的配置库地址 |
| `SPRING_CLOUD_CONFIG_SERVER_GIT_LABEL` | `main` | git 分支 |

> 密钥（如 `INTERNAL_JWT_SECRET`）不放 config-server，仍走各服务 `${ENV:default}` / Vault / K8s Secret。config-server 下发的键会被下游本地同名键覆盖（本地优先）。compose 中 config-server 不作为其他服务的 `depends_on`。

---

## 7. Conversation（`app.conversation.*` / `app.chat.*`）

### RAG 上下文增强（默认开）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `CONVERSATION_RAG_ENABLED` | `true` | `/chat` 前是否调 knowledge-service 做 RAG 增强（默认开，置 `false` 退回纯 LLM） |
| `KNOWLEDGE_BASE_URL` | `http://localhost:8084` | knowledge-service 地址 |
| `CONVERSATION_RAG_TOP_K` | `5` | 检索条数 |
| `CONVERSATION_RAG_MIN_SCORE` | `0.0` | 检索最低分 |
| `CONVERSATION_RAG_CATEGORY` | 空 | 限定知识分类 |
| `CONVERSATION_RAG_MAX_CONTEXT_CHARS` | `4000` | 注入上下文字符上限 |
| `CONVERSATION_RAG_CONNECT_TIMEOUT` / `_READ_TIMEOUT` | `1s` / `3s` | HTTP 超时 |

### 多轮记忆（Chat Memory，默认开启内存滑窗，零外部依赖）

`/chat` 按 `chatId` 维护多轮上下文。默认开启、内存滑窗；`redis` 档可多副本共享且重启不丢。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `CONVERSATION_MEMORY_STORE` | `in-memory` | `in-memory` 或 `redis`（多副本共享 + 重启不丢） |
| `CONVERSATION_MEMORY_WINDOW_MODE` | `messages` | `messages`（最近 N 条）\| `tokens`（近似 token 窗）\| `summary`（旧消息 LLM 压缩为摘要，长对话保早期要点） |
| `CONVERSATION_MEMORY_MAX_MESSAGES` | `20` | `messages` 档窗口条数 |
| `CONVERSATION_MEMORY_MAX_TOKENS` | `2000` | `tokens` 档窗口 token 上限 |
| `CONVERSATION_MEMORY_TOKEN_MODEL` | `gpt-4o-mini` | `tokens` 档 tokenizer 依据 |
| `CONVERSATION_MEMORY_REDIS_TTL` | `P7D` | `redis` 档会话 TTL（ISO-8601，如 `P7D` / `PT12H`） |

### 长期画像（用户画像记忆，默认开）

跨会话抽取用户持久事实，对话前作为 context 新鲜注入。端点：`POST /chat/memory`、`GET/DELETE /memory/profile`。开启后每轮多一次 temp=0 抽取。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `CONVERSATION_MEMORY_PROFILE_ENABLED` | `true` | 长期画像开关（默认开） |
| `CONVERSATION_MEMORY_PROFILE_STORE` | `in-memory` | 画像存储（`in-memory`；redis 变体待补） |
| `CONVERSATION_MEMORY_PROFILE_MAX_ITEMS` | `50` | 每用户画像条目上限 |
| `CONVERSATION_MEMORY_PROFILE_RECALL_LIMIT` | `12` | 每轮注入的画像条数上限 |
| `CONVERSATION_MEMORY_PROFILE_ASYNC` | `true` | 抽取是否异步（不阻塞回复） |

### 对话护栏（PII / 提示注入，默认全开）

移植自单体 `PromptInjection` / `PII`。默认全开（安全合规）；如需放行可显式关闭。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `CONVERSATION_GUARDRAIL_INJECTION_ENABLED` | `true` | 提示注入检测开关（默认开） |
| `CONVERSATION_GUARDRAIL_INJECTION_MODE` | `block` | `block`（拒答）\| `sanitize`（剥离控制 token）\| `audit`（仅记日志放行） |
| `CONVERSATION_GUARDRAIL_PII_ENABLED` | `true` | 输出里的 email / 手机号 / 身份证就地脱敏（默认开） |

### 意图路由（LLM-as-Router，默认开）

端点：`POST /chat/auto`。订单查询使用确定性 TOOL 快路径：识别订单意图、提取订单号并携带当前租户身份调用 order-service；不进入 LLM 分类，不允许模型猜订单事实。其它 query 分类为 RAG / TOOL / CHAT 后分派——RAG 走检索，其它 TOOL/CHAT 裸答；这些请求每轮多一次 temp=0 分类调用。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `CONVERSATION_ROUTER_ENABLED` | `true` | 意图路由开关（驱动 `/chat/auto`，默认开） |
| `CONVERSATION_ROUTER_ORDER_ENABLED` | `true` | `/chat/auto` 订单确定性快路径；关闭后订单问题回到普通 LLM 分类 |
| `ORDER_BASE_URL` | `http://localhost:8093` | conversation-service 访问 order-service 的地址；Compose 内为 `http://order-service:8093` |
| `CONVERSATION_ROUTER_ORDER_CONNECT_TIMEOUT` / `_READ_TIMEOUT` | `1s` / `5s` | 订单快路径连接/读取超时 |

### 视觉对话（`/chat/vision`，默认开）

`/chat/vision` 把「图片 + 问题」委托给 vision-service（视觉能力在那边）。默认开。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `CONVERSATION_VISION_ENABLED` | `true` | 视觉对话开关（驱动 `/chat/vision`，默认开） |
| `CONVERSATION_VISION_BASE_URL` | `http://localhost:8090` | vision-service 地址 |
| `CONVERSATION_VISION_CONNECT_TIMEOUT` / `_READ_TIMEOUT` | `1s` / `60s` | HTTP 超时 |

### Token 流式（`/chat/stream`）

`platform.gateway.streaming.enabled` 装配 token 级 `StreamingChatModel`，供 SSE 端点 `POST /chat/stream`。默认开；无流式需求可置 `false` 省一个 Bean。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `GATEWAY_STREAMING_ENABLED` | `true` | 流式 `StreamingChatModel` bean 开关（驱动 `/chat/stream`） |

### L1 语义缓存（保留旧桶清理）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `CONVERSATION_SEMANTIC_CACHE_ENABLED` | `true` | 控制旧缓存组件，关闭后失效接口返回清理 0 条。开关均不影响 `/chat` |
| `CONVERSATION_SEMANTIC_CACHE_THRESHOLD` | `0.95` | 命中相似度阈值 |
| `CONVERSATION_SEMANTIC_CACHE_MAX_ENTRIES` | `1000` | 每租户最大条数 |
| `CONVERSATION_SEMANTIC_CACHE_STORE` | `redis` | `redis`（默认，需可达 redis）或 `in-memory` |
| `CONVERSATION_SEMANTIC_CACHE_EMBEDDING_PROVIDER` | `hash` | 缓存向量 provider（`hash` 等） |
| `CONVERSATION_SEMANTIC_CACHE_EMBEDDING_MODEL` | `embedding-default` | 缓存 embedding 模型名 |
| `CONVERSATION_SEMANTIC_CACHE_REDIS_TTL` | `0s` | Redis 租户桶 TTL，0 表示不过期 |

### Model Cascade（便宜模型先答 → 低置信升级强模型，默认开）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `CHAT_CASCADE_ENABLED` | `true` | 开关（默认开）；关时对 `/chat` 零影响 |
| `CHAT_CASCADE_CHEAP_MODEL` | 空 | 便宜模型逻辑名（留空退化为网关默认模型） |
| `CHAT_CASCADE_STRONG_MODEL` | 空 | 强模型逻辑名 |
| `CHAT_CASCADE_CONFIDENCE_THRESHOLD` | `0.6` | 升级阈值 |
| `CHAT_CASCADE_MIN_ANSWER_CHARS` | `8` | 便宜答案最短长度 |
| `CHAT_CASCADE_SELF_RATING` | `false` | 是否让模型自评置信 |

> `token-budget` 默认开启（计数默认持久化到 `redis`，`TOKEN_BUDGET_STORE=redis`；无 redis 时设 `in-memory`，时区 `Asia/Shanghai`）；`cost` 默认关（开启后 `COST_STORE` 同样默认 `redis`）。二者经 `ChatModelListener` 挂载，指标从 `/actuator/{tokenbudget,cost,prometheus}` 暴露（在 management 端口 = 业务端口 + 1000 上，见 15 节）。

---

## 8. Knowledge / RAG（`app.rag.*`）

### 向量库与租户隔离

| 变量 | 默认值 | 说明 |
|---|---|---|
| `RAG_VECTOR_STORE_PROVIDER` | `qdrant` | `in-memory` \| `qdrant`（yml/compose 默认）\| `pgvector` \| `milvus` \| `chroma` \| `doris`；真正零依赖单跑需显式设 `in-memory` |
| `RAG_VECTOR_STORE_ISOLATION` | `collection-per-tenant` | `collection-per-tenant`（强隔离，每租户独立 collection）或 `shared`（单 store + metadata filter） |
| `RAG_VECTOR_STORE_BASE_COLLECTION` | yml `knowledge_segments`；Docker/Helm `knowledge_segments_bailian_v4` | 所有 provider 通用的 collection/表基名，实际按租户拼成 `<base>_<tenant>` |
| `QDRANT_HOST` / `QDRANT_PORT` | `localhost` / `6334` | Qdrant gRPC 地址（compose 内为 `qdrant:6334`） |
| `QDRANT_COLLECTION_NAME` | yml `knowledge_segments`；Docker/Helm `knowledge_segments_bailian_v4` | collection 基名（`RAG_VECTOR_STORE_BASE_COLLECTION` 缺省时沿用它） |
| `QDRANT_USE_TLS` / `QDRANT_API_KEY` | `false` / 空 | TLS 与鉴权 |
| `QDRANT_TIMEOUT` / `QDRANT_HEALTH_TIMEOUT` | `10s` / `3s` | 超时 |
| `RAG_PGVECTOR_HOST` / `_PORT` / `_DATABASE` | `localhost` / `5432` / `postgres` | pgvector 档 PostgreSQL 连接 |
| `RAG_PGVECTOR_USER` / `_PASSWORD` | `postgres` / `postgres` | pgvector 档账号密码 |
| `RAG_PGVECTOR_USE_INDEX` / `_INDEX_LIST_SIZE` | `true` / `100` | 是否建 IVFFlat 索引及其 list 大小 |
| `RAG_PGVECTOR_SEARCH_MODE` | `VECTOR` | `VECTOR` 或 `HYBRID`（向量 + PG 全文，RRF 融合） |
| `RAG_PGVECTOR_TEXT_SEARCH_CONFIG` / `_RRF_K` | `simple` / `60` | HYBRID 档全文配置与 RRF 常数 |
| `RAG_MILVUS_HOST` / `_PORT` | `localhost` / `19530` | Milvus 连接 |
| `RAG_MILVUS_USERNAME` / `_PASSWORD` | 空 / 空 | Milvus 账号密码（可选） |
| `RAG_MILVUS_INDEX_TYPE` / `_METRIC_TYPE` | `FLAT` / `COSINE` | 索引类型（`FLAT` \| `IVF_FLAT` \| `HNSW`）与距离度量 |
| `RAG_CHROMA_BASE_URL` | `http://localhost:8000` | Chroma HTTP 端点 |
| `RAG_CHROMA_TENANT` / `_DATABASE` | 空 / 空 | Chroma tenant/database（可选） |
| `RAG_DORIS_JDBC_URL` | `jdbc:mysql://localhost:9030/demo` | Doris FE 的 MySQL 协议地址（自研 JDBC 实现，HNSW ANN） |
| `RAG_DORIS_USER` / `_PASSWORD` | `root` / 空 | Doris 账号密码 |
| `RAG_DORIS_METRIC` | `cosine` | 距离度量（`cosine` \| `l2`） |
| `RAG_DORIS_CREATE_TABLE` / `_BUCKETS` | `true` / `4` | 是否自动建表及分桶数 |
| `RAG_REGISTRY_STORE` | `redis` | 文档 registry：`redis`（默认，需可达 redis）或 `in-memory` |
| `RAG_DOCUMENT_PAGE_INDEX_GENERATION` | 空 | 空值关闭 Redis 分页索引。仅单机 Redis，须统一所有读写实例的代号。[启停步骤](../对话与检索/rag-guide.md#文档分页索引) |

### 文档级授权（细粒度 ReBAC，接外部 auth-platform / SpiceDB，默认 `disabled`）

在 collection-per-tenant 租户隔离之上叠加**文档级 ReBAC 判权**：读路径把融合后的候选交外部 **auth-platform-server（:8200）** 的 `checkBulk(view)` 过滤。三档灰度、**默认 `disabled`**——关闭时与接入前逐字一致、**不调 auth-platform**（`NoopKnowledgeAuthz`）。**auth-platform-server（:8200）仅在 `mode != disabled` 时才成为外部依赖**。非法配置启动即失败（不静默降级）。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `RAG_AUTHZ_MODE` | `disabled` | `disabled`（默认，与接入前逐字一致，不调 auth-platform）\| `shadow`（照写关系、读路径双算记差异但**不拦截**，灰度观测，fail-open）\| `enforce`（融合后按 ReBAC `checkBulk(view)` 真过滤，**fail-closed**——判权依赖失败即返回空） |
| `RAG_AUTHZ_CANDIDATE_MULTIPLIER` | `3` | 判权候选池放大倍数；与 reranker 放大**取 max（不相乘）**，作用于 `min(topK, max-candidates)` 后再截断 |
| `RAG_AUTHZ_MAX_CANDIDATES` | `200` | 候选池绝对上限（放大后仍被此值封顶） |
| `RAG_AUTHZ_BULK_SIZE` | `100` | 单次 `checkBulk` 资源上限（超出分批）；须落在 `[1, max-candidates]`，否则启动失败 |
| `RAG_AUTHZ_STRICT_TENANT_ONLY` | `false` | 严格租户模式（身份仅取 Casdoor `owner`）；与公共库（`RAG_PUBLIC_ENABLED=true`）及 `disabled` 档互斥，冲突启动失败 |
| `AUTHZ_SERVER_URL`（→ `authz.client.server-url`） | `http://localhost:8200` | auth-platform-server 判权服务地址（compose 内为 `http://host.docker.internal:8200`） |
| `AUTHZ_SERVER_TOKEN`（→ `authz.client.token`） | 空 | service credential，须与 auth-platform-server 的 `authz.server.security.token` 一致；server 未开鉴权（默认）时留空 |

> enforce 下另有几处硬约束：① 上传**新建**（非共享）文档时若判不出上传人部门（无 `department`）→ **403**，拒绝建档（并写 `owner` + `home_dept` 关系到 auth-platform）；② `/rag/query` 命中中无 `docId` 的条目（如 GraphRAG 三元组）被 **fail-closed 丢弃**；③ 同名覆盖既有（非共享）文档需 `edit` 权限，否则 403（覆盖不夺原 owner）。shadow/disabled 均不触发上述拦截。shadow 灰度指标：`knowledge.authz.decisions{mode,operation,permission,decision}`（knowledge 的 management 端口 `:9084/actuator/metrics`，内网只读）。

### Embedding

| 变量 | 默认值 | 说明 |
|---|---|---|
| `RAG_EMBEDDING_PROVIDER` | yml `hash`；Docker/Helm `openai` | `hash`（确定性，本地/单测）、`openai`（OpenAI-compatible）或 `ollama` |
| `RAG_EMBEDDING_BASE_URL` / `_API_KEY` | 未设（复用 gateway） | 独立 embedding 入口与凭据；Docker/Helm 百炼部署必须配置 |
| `RAG_EMBEDDING_MODEL` | yml `embedding-default`；Docker/Helm `text-embedding-v4` | embedding 模型名 |
| `RAG_EMBEDDING_DIMENSIONS` | yml `0`；Docker/Helm `1024` | 0 = 由 provider 决定 |
| `RAG_EMBEDDING_MAX_SEGMENTS_PER_BATCH` | yml `0`；Docker/Helm `10` | 百炼 `text-embedding-v4` 单批上限 |
| `RAG_EMBEDDING_TIMEOUT` / `_MAX_RETRIES` | `60s` / `3` | 调用超时与重试 |
| `RAG_EMBEDDING_OLLAMA_BASE_URL` | `http://localhost:11434` | `ollama` 档 Ollama 地址 |
| `RAG_EMBEDDING_OLLAMA_MODEL` | `nomic-embed-text` | `ollama` 档 embedding 模型 |

> `openai` 档未设置独立地址时复用 `GATEWAY_BASE_URL` / `GATEWAY_API_KEY`。application.yml 默认
> `hash`（64 维）；Docker/Helm 默认百炼 `text-embedding-v4`（1024 维），使用独立
> `RAG_EMBEDDING_BASE_URL/API_KEY`。切换 provider 通常改变维度，应迁移到新 collection；不要删除旧集合，
> 可用 `deploy/migrate-qdrant-embeddings.sh` 保留回滚面。Ollama/nomic 仅为可选回滚配置。

### 混合检索与排序（四路 → RRF）

`/rag/query` 并行召回四路——vector（向量）、keyword（内存 BM25 近似）、es（Elasticsearch 真 BM25，见下）、graph（可选）——交 `HybridFusionService` 融合。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `RAG_HYBRID_ENABLED` | `true` | keyword hybrid 检索（默认开） |
| `RAG_HYBRID_TOKENIZER` | `simple` | keyword/graph 分支中文分词：`simple`（yml，bigram 零依赖）\| `hanlp`（compose 默认，更准）；不影响向量与 ES |
| `RAG_FUSION_STRATEGY` | 空 | `rrf` \| `weighted_max`；留空时——ES 参与查询则**有效默认 rrf**，否则 weighted_max |
| `RAG_FUSION_RRF_K` | `60` | RRF 常数 `1/(k+rank)` |
| `RAG_QUERY_TOP_K` / `RAG_QUERY_MIN_SCORE` | `5` / `0.0` | 查询默认条数与最低分 |
| `RAG_RANKING_VECTOR_WEIGHT` | `1.0` | vector 排序权重（weighted_max 下生效） |
| `RAG_RANKING_KEYWORD_WEIGHT` | `1.0` | keyword 排序权重 |
| `RAG_RANKING_ES_WEIGHT` | `1.0` | ES BM25 排序权重 |
| `RAG_RANKING_GRAPH_WEIGHT` | `1.0` | graph 排序权重 |

### ES 全文混排（BM25 + RRF，默认开）

Elasticsearch 真 BM25 全文分支：ingest 时把明文分块同步 upsert 进 `knowledge_segments_text`，查询时 `match+filter` 召回并入四路融合。自建 ES 镜像（`deploy/es`，8.15.x）装 `analysis-smartcn` 中文分析器。knowledge-service 用自研 `EsGateway`，故刻意排除 Spring 的 ES 自动配置/健康指示器（否则 ES 关闭时 readiness DOWN）。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `RAG_ES_ENABLED` | `true` | 总开关；false 时索引器为 Noop、不注册 ES 检索源 |
| `RAG_ES_INDEX_ENABLED` / `RAG_ES_QUERY_ENABLED` | `true` / `true` | 分别门控写索引 / 查询（均受总开关约束，可灰度「只写不查」） |
| `RAG_ES_URIS` | `http://localhost:9200`（compose `http://elasticsearch:9200`） | 逗号分隔多节点 |
| `RAG_ES_INDEX_NAME` | `knowledge_segments_text` | 全文索引名 |
| `RAG_ES_ANALYZER` | `smartcn` | 中文分析器；**不可用 `standard`**（按单字切，BM25 召回弱）；可选 `ik_smart`/`ik_max_word`（需装 analysis-ik） |
| `RAG_ES_USERNAME` / `_PASSWORD` / `RAG_ES_API_KEY` | 空 | 二选一鉴权（ApiKey 优先） |
| `RAG_ES_NORMALIZE_SCORE` | `true` | weighted_max 下归一 BM25（RRF 忽略分值只看名次） |
| `RAG_ES_FAIL_FAST` | `false` | 写失败：false=best-effort（不阻断 ingest）/ true=让上传失败 |
| `RAG_ES_CONNECT_TIMEOUT_MS` / `_SOCKET_TIMEOUT_MS` | `2000` / `5000` | ES HTTP 超时 |

> 开启 ES 后需重灌历史文档以填充 ES 索引（registry/向量库不受影响）：`bash deploy/seed-kb.sh --purge`。

### 公共/共享知识库

| 变量 | 默认值 | 说明 |
|---|---|---|
| `RAG_PUBLIC_ENABLED` | `true` | 默认开：各租户查询在隔离查自己分区基础上并入 `__public__` 公共分区（向量/keyword/ES 三路并，graph 不并），命中标 `visibility=public` |
| `RAG_PUBLIC_TENANT_ID` | `__public__` | 保留公共租户分区名（禁止真实租户/注册用户占用） |

> 写共享库 `POST /rag/documents`（`visibility=public|shared`）需 `public-ingest` scope（否则 403）；`GET /rag/config` 回显 `publicKbEnabled` 供前端决定是否展示共享库视图。详见 [RBAC 与公共知识库指南](../平台工程/rbac-and-public-kb.md)。

### RAG 检索增强（rerank / 查询扩展 / 上下文化，默认全开）

三项 LLM 检索增强默认全开，共用 `RAG_LLM_*`（缺省复用 `platform.gateway.*`）网关模型；如需零回归可显式关闭。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `RAG_RERANK_ENABLED` | `true` | 召回后重排序开关 |
| `RAG_RERANK_TYPE` | yml `llm`；Docker/Helm `bailian` | `llm`、`jina` 或 `bailian` |
| `RAG_RERANK_CANDIDATE_MULTIPLIER` | `3` | 送入重排的候选倍数（先多召回再截断到 top-k） |
| `RAG_RERANK_JINA_MODEL` | `jina-reranker-v2-base-multilingual` | `jina` 档 reranker 模型（配合 `JINA_API_KEY`） |
| `RAG_RERANK_BAILIAN_BASE_URL` / `_API_KEY` | 空 | 百炼 `compatible-api/v1` 地址与凭据 |
| `RAG_RERANK_BAILIAN_MODEL` | `qwen3-rerank` | `bailian` 档模型 |
| `RAG_RERANK_BAILIAN_TIMEOUT` / `_MAX_DOCUMENTS` | `30s` / `500` | 超时和单请求文档上限 |
| `RAG_QUERY_EXPANSION_ENABLED` | `true` | 查询扩展开关（默认开）：把 1 query 扩成 N 变体多路召回 |
| `RAG_QUERY_EXPANSION_MAX_VARIANTS` | `4` | 扩展变体上限 |
| `RAG_CONTEXTUAL_ENABLED` | `true` | Contextual Retrieval（默认开）：入库时逐 chunk 加文档级上下文前缀再嵌入（每 chunk 一次 LLM 调用） |
| `RAG_CONTEXTUAL_MAX_DOC_CHARS` | `8000` | 生成上下文前缀时读取的文档字符上限 |

> keyword hybrid 检索的中文分词可切 `RAG_HYBRID_TOKENIZER=hanlp`（默认 `simple` 零依赖；`hanlp` 更准，需 HanLP 词典，随 knowledge 依赖引入）。

### GraphRAG（默认开，确定性三元组抽取）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `RAG_GRAPH_ENABLED` | `true` | GraphRAG 抽取与 `/rag/graph/**` 接口开关（yml/compose 默认开） |
| `RAG_GRAPH_STORE` | `jdbc` | `in-memory` 或 `jdbc`（MySQL `knowledge_graph`，默认 jdbc） |
| `RAG_GRAPH_INCLUDE_IN_QUERY` | 跟随 `RAG_GRAPH_ENABLED` | graph hit 是否融合进 `/rag/query` |
| `RAG_GRAPH_REQUIRE_PROVENANCE` | `false` | true=丢弃 `sourceId` 无 `<docId>/v<version>/` 的历史三元组；`RAG_RUNTIME_ROLE=query` 开图检索时必须为 true |
| `RAG_GRAPH_QUERY_TOP_K` | `20` | graph 查询返回上限 |
| `RAG_GRAPH_MAX_HOPS` | `2` | 邻居扩展跳数 |
| `RAG_GRAPH_MAX_TRIPLES` / `_PER_CHUNK` | `20` / `12` | 三元组上限 |
| `RAG_GRAPH_RELATION_WHITELIST` | 空 | 关系白名单，逗号分隔（如 `隶属于,使用`） |
| `RAG_GRAPH_ALIASES` | 空 | 实体别名映射（如 `张三经理=张三`） |
| `RAG_GRAPH_ASYNC` | `false` | 抽取是否异步 |
| `RAG_GRAPH_DB_URL` / `_USER` / `_PASSWORD` | MySQL `knowledge_graph` 库 / `root` / 空 | `jdbc` 档数据源 |

> 关系表由 `database-migrations` 的 Flyway 版本在发布前创建/升级；关系库 store 通过 MyBatis-Plus Mapper 只验证 schema 并执行业务 DML（`store=jdbc` 配置键保持兼容）。见 `docs/平台工程/database-migrations.md`。

### 图片多模态 embedding（`RAG_MULTIMODAL_*`，源码默认关）

原生 Qwen-VL / CLIP / jina-clip 多模态 embedding：图片直接向量化，存入**独立的 image collection**，
与文本集合 `knowledge_segments` 物理/维度隔离。源码默认关闭；标准本地百炼加载器会选择
`qwen3-vl-embedding`、1024 维和独立集合 `knowledge_images_bailian_qwen3vl`。开启时必须提供
可达端点，否则启动 fail-fast。关闭时上传图片会返回
明确 400（提示需开启此开关），不再静默转文字。

> ⚠️ 破坏性变更：旧的「图 → 文字（caption/OCR）」路径（`RAG_IMAGE_TEXT_*` / `ImageTextProvider`）已整体移除，
> 上传图片不再接受 `caption` / `ocrText` 字段。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `RAG_MULTIMODAL_ENABLED` | `false` | 图片多模态开关；开启时要求配置可达端点，关闭时上传图片返回 400 |
| `RAG_MULTIMODAL_PROVIDER` | `openai` | `bailian` 原生协议或 `openai` 兼容 `/embeddings` |
| `RAG_MULTIMODAL_BASE_URL` | 空 | provider API 根；开启时必填 |
| `RAG_MULTIMODAL_API_KEY` | 空 | 端点鉴权 key（可选） |
| `RAG_MULTIMODAL_MODEL` | `jinaai/jina-clip-v2` | 多模态 embedding 模型 |
| `RAG_MULTIMODAL_DIMENSION` | `1024` | 图片向量维度 |
| `RAG_MULTIMODAL_BASE_COLLECTION` | `knowledge_images` | 图片 collection 基名（按租户拼 `<base>_<tenant>`） |
| `RAG_MULTIMODAL_IMAGE_INPUT_FORMAT` | `data-uri` | 传给端点的图片格式（`data-uri` \| `base64`） |
| `RAG_MULTIMODAL_TIMEOUT_SECONDS` / `_MAX_RETRIES` | `60` / `2` | 调用超时与重试 |
| `RAG_MULTIMODAL_MAX_IMAGE_BYTES` | `10485760`（10MB） | 单图字节上限 |
| `RAG_MULTIMODAL_TOP_K` / `_MIN_SCORE` | `5` / `0.0` | `/rag/image-search` 默认条数与最低分 |

---

## 9. Agent（`app.agent.*`）

### 核心与工具开关

| 变量 | 默认值 | 说明 |
|---|---|---|
| `AGENT_ENABLED` | `true` | Agent 服务总开关 |
| `AGENT_MAX_STEPS` | `8` | ReAct 最大步数 |
| `AGENT_MAX_WALL_CLOCK_MS` / `AGENT_MAX_TOKENS` | `0` / `0` | 0 = 不限 |
| `AGENT_ALLOW_DELEGATION` / `AGENT_MAX_DEPTH` | `true` / `1` | 子 Agent 委派与深度 |
| `AGENT_ANALYTICS_ENABLED` | `true` | 是否允许 `analytics_sql` 动作 |
| `AGENT_RAG_TOP_K` / `AGENT_RAG_CATEGORY` | `5` / 空 | `rag_search` 参数 |
| `KNOWLEDGE_BASE_URL` / `ANALYTICS_BASE_URL` | `:8084` / `:8083` | 下游动作目标 |

### code-exec（默认关，**非强隔离沙箱**，不可信输入务必保持关）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `AGENT_CODE_EXEC_ENABLED` | `false` | 开关 |
| `AGENT_CODE_EXEC_SANDBOX` | `subprocess` | 执行方式 |
| `AGENT_CODE_EXEC_TIMEOUT_MS` | `3000` | 超时 |
| `AGENT_CODE_EXEC_MAX_OUTPUT_CHARS` / `_MAX_SOURCE_CHARS` | `2000` / `4000` | 输出/源码截断 |
| `AGENT_CODE_EXEC_BLOCK_UNSAFE_APIS` / `_MAX_HEAP_MB` | `true` / `64` | denylist 与堆上限 |

### MCP client（默认关）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `AGENT_MCP_ENABLED` | `false` | `mcp_call` 动作开关 |
| `AGENT_MCP_TRANSPORT` | `stdio` | `stdio` 或 `http`（compose 覆盖为 `http`） |
| `AGENT_MCP_HTTP_URL` | `http://localhost:3001/mcp` | http transport 端点 |
| `AGENT_MCP_STDIO_COMMAND` | 空 | stdio transport 启动命令 |

### browser-use + vision（浏览器默认关 / 视觉后端默认开）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `AGENT_BROWSER_ENABLED` | `false` | Playwright 浏览器动作（`browser_open/click/type/screenshot`）；首次需装 chromium 二进制 |
| `AGENT_VISION_ENABLED` | `true` | 视觉后端（默认开）；`browser_see` 双门控仍需 browser + vision 同时 true |
| `VISION_BASE_URL` | `http://localhost:8090` | vision-service 地址 |

### DAG 重规划（Critic/Replanner，默认开）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `AGENT_DAG_MAX_TASKS` | `6` | 自动规划 DAG 最大子任务数 |
| `AGENT_DAG_REPLAN_ENABLED` | `true` | 质量闭环开关（默认开） |
| `AGENT_DAG_REPLAN_THRESHOLD` | `0.75` | 综合分阈值 |
| `AGENT_DAG_REPLAN_MAX_REPLANS` | `1` | 最大重规划轮数 |

### Reflexion / Voting / Prompt Chaining

| 变量 | 默认值 | 说明 |
|---|---|---|
| `AGENT_REFLEXION_THRESHOLD` / `AGENT_REFLEXION_MAX_ATTEMPTS` | `0.75` / `2` | 单答案自省环（`POST /agent/reflexive`） |
| `AGENT_VOTING_N` / `AGENT_VOTING_STRATEGY` / `AGENT_VOTING_MIN_AGREEMENT` | `3` / `majority` / `0.5` | 并行投票（`POST /agent/vote`；`majority` 仅适合离散题，自由文本用 `synthesis`） |
| `app.agent.chaining.steps` | `[]`（属性） | Prompt Chaining（`POST /agent/chain`）；steps 为空则端点返回 400 |

### 异步任务与 webhook

| 变量 | 默认值 | 说明 |
|---|---|---|
| `AGENT_TASK_WEBHOOK_ENABLED` | `true` | 终态本地 webhook 投递 |
| `AGENT_TASK_WEBHOOK_MAX_ATTEMPTS` / `_BACKOFF` | `3` / `250ms` | 重投参数 |
| `AGENT_TASK_WEBHOOK_CONNECT_TIMEOUT` / `_READ_TIMEOUT` | `1s` / `3s` | 超时 |
| `AGENT_ASYNC_EXTERNAL_ENABLED` | `true` | 是否镜像任务到 async-task-service（默认开） |
| `AGENT_ASYNC_EXTERNAL_AUTHORITATIVE` | `false` | 是否以 async-task-service 为权威存储 |
| `AGENT_ASYNC_EXTERNAL_MIRROR_WEBHOOK` | `false` | 权威档下是否把 webhook 交中心投递（避免重复回调） |
| `AGENT_ASYNC_WORKER_ID` / `AGENT_ASYNC_LEASE_SECONDS` | `agent-service` / `300` | worker 认领 lease |
| `ASYNC_TASK_BASE_URL` | `http://localhost:8086` | async-task-service 地址 |

---

## 10. Async Task（`app.async-task.*`）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `ASYNC_TASK_STORE` | `in-memory` | `in-memory` 或 `jdbc`（JDBC 所需表由 `async-task` migration 预建） |
| `ASYNC_TASK_DB_URL` / `_USER` / `_PASSWORD` | MySQL `async_task` 库 / `root` / 空 | `jdbc` 档数据源 |
| `ASYNC_TASK_TTL` | `PT24H` | 任务保留时长 |
| `app.async-task.webhook.transport` | `http`（属性） | `http`（HTTP outbox 直投）或 `kafka`（改发 `platform.asynctask.lifecycle` 事件，由 channel-service 消费回推；HTTP 通道自动让位） |
| `ASYNC_TASK_WEBHOOK_ENABLED` | `true` | 终态 webhook |
| `ASYNC_TASK_WEBHOOK_HMAC_SECRET` | 独立开发占位值 | v1 HMAC 密钥，至少 32 字节，只注入 async-task-service |
| `ASYNC_TASK_WEBHOOK_MAX_ATTEMPTS` / `_BACKOFF` | `3` / `250ms` | 重投参数 |
| `ASYNC_TASK_WEBHOOK_POLL_INTERVAL_MS` / `_BATCH_SIZE` | `30000` / `50` | outbox 调度 |
| `ASYNC_TASK_WEBHOOK_DELIVERED_RETENTION` | `P7D` | delivered outbox 保留期，0 或负值关闭清理 |

> `transport=kafka` 要求 store=jdbc（事务性 outbox）并开启事件总线（见第 13 节）。

---

## 11. Workflow / Analytics

### Workflow（`app.workflow.*`）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `WORKFLOW_ENABLED` | `true` | workflow 服务开关（默认开；端点恒在，需可达 MySQL） |
| `WORKFLOW_DB_URL` / `_USER` / `_PASSWORD` | MySQL `flowable` 库 / `root` / `root` | Flowable datasource |
| `WORKFLOW_AI_CLIENT_MODE` | `http` | `http`（经 tenant/trace 传播调 conversation-service，推荐 prod）或 `local`（本地 ChatModel 兜底） |
| `CONVERSATION_BASE_URL` | `http://localhost:8081` | `http` 档 conversation-service 地址 |
| `WORKFLOW_TERMINAL_NOTIFICATION_MODE` | `local` | `local`（本地 `WF_OUTBOX`）、`async-task`（交 async-task-service webhook outbox）或 `kafka`（发终态事件，由 `WorkflowTerminalEventRelay` 走事件总线） |
| `WORKFLOW_TERMINAL_ASYNC_TASK_KIND` | `workflow.terminal` | async-task 档任务 kind |
| `WORKFLOW_TERMINAL_FALLBACK_LOCAL` | `true` | 非 local 档失败时是否回退本地 outbox |
| `ASYNC_TASK_BASE_URL` | `http://localhost:8086` | async-task 档目标地址 |
| `WORKFLOW_OUTBOX_HMAC_SECRET` | 独立开发占位值 | v1 HMAC 密钥，至少 32 字节，只注入 workflow-service |
| `WORKFLOW_OUTBOX_CLAIM_TTL` | `2m` | HTTP/Kafka relay 多副本 claim TTL；必须大于单次投递超时，过期后允许其它副本恢复 |

### 统一 callback 安全策略

async-task、Workflow 与 A2A push 均设置 `PLATFORM_SECURITY_CALLBACK_REQUIRE_ALLOWED_ORIGIN=true`、`PLATFORM_SECURITY_CALLBACK_ALLOW_HTTP=false`。Compose 分别用 `ASYNC_TASK_CALLBACK_ALLOWED_ORIGINS`、`WORKFLOW_CALLBACK_ALLOWED_ORIGINS`、`INTEROP_CALLBACK_ALLOWED_ORIGINS` 提供逗号分隔的精确 HTTPS origin；Helm 对应 `config.*_CALLBACK_ALLOWED_ORIGINS`。只有 async-task-service 额外持有完整 URL `PLATFORM_SECURITY_CALLBACK_TRUSTED_INTERNAL_URLS=http://interop-service:8088/interop/a2a/push-callback`。

A2A push 的独立签名密钥是 `INTEROP_A2A_PUSH_HMAC_SECRET`。三个 HMAC key 均需至少 32 字节、互不复用，且不得复用 JWT/confirmation/downstream key。协议与 egress 网络隔离要求见 [Webhook / Callback 安全接入](../平台工程/webhook-security.md)。

### Analytics / NL2SQL（`app.nl2sql.*`）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `NL2SQL_ENABLED` | `true` | NL2SQL 开关（默认开；需可达 MySQL demo 库） |
| `NL2SQL_DB_URL` / `NL2SQL_DB_READONLY_URL` | MySQL `nl2sql_demo` 库 | admin / 只读数据源 |
| `NL2SQL_DB_READONLY_USER` / `_PASSWORD` | `nl2sql_ro` / `nl2sql-readonly-dev` | schema 内省与 SQL 执行的只读账号；建库/种子由 migration stage 负责 |
| `NL2SQL_DB_READONLY_USER` / `_PASSWORD` | `nl2sql_ro` / `nl2sql_ro` | 执行 NL2SQL 的只读账号 |
| `NL2SQL_DB_READONLY_USER/PASSWORD` | `nl2sql_ro` / `nl2sql_ro` | schema 内省与查询都使用的只读账号；demo schema/数据由独立 `analytics-demo` migration 提供 |

---

## 12. Channel（`app.channel.*` + Kafka）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `CHANNEL_OUTBOUND_ENABLED` | `false` | 是否真实 POST 出站渠道消息 |
| `CHANNEL_OUTBOUND_SIGNATURE_ENABLED` / `_SECRET` | `false` / 空 | 出站签名 |
| `CHANNEL_INBOUND_SIGNATURE_ENABLED` / `_SECRET` | `false` / 空 | 入站签名校验 |
| `CHANNEL_VOICE_PROVIDER_URL` | 空 | voice 渠道默认 HTTP provider URL（也可由 `metadata.providerUrl` 覆盖） |
| `CHANNEL_EVENTS_ENABLED` | `false` | 是否把 channel 出/入站事件发布到 Kafka |
| `CHANNEL_EVENTS_TOPIC` | `platform.channel.events` | channel event topic |
| `CHANNEL_CONNECT_TIMEOUT` / `_READ_TIMEOUT` | `1s` / `10s` | 出站 HTTP 超时 |
| `KAFKA_BOOTSTRAP_SERVERS` | `kafka:9092` | Kafka broker |
| `CHANNEL_DEDUP_STORE`（→ `platform.eventbus.processed-event-store`） | `memory` | 消费终态/生命周期事件的幂等去重存储：`memory`（重启失忆）或 `jdbc`（跨重启，需 `channel.dedup.datasource.*` 指向 MySQL `channel` 库） |

---

## 13. 事件总线（`platform.eventbus.*`，共享库 `platform-eventbus`）

被 `async-task-service`、`channel-service`、`workflow-service` 依赖。**全部默认关闭 / 内存，保证 dev/test 零外部依赖**。

| 属性 | 默认值 | 说明 |
|---|---|---|
| `platform.eventbus.enabled` | `false` | 总开关；`false` 时走 `NoopEventPublisher`，无任何 Kafka 依赖 |
| `platform.eventbus.processed-event-store` | `memory` | 消费幂等去重：`memory` 或 `jdbc`（跨重启） |
| `platform.eventbus.producer.idempotence` | `true` | 幂等生产者 |
| `platform.eventbus.producer.send-timeout` | `10s` | 同步发布等 broker ack 超时 |
| `platform.eventbus.consumer.concurrency` | `1` | 监听并发度 |
| `platform.eventbus.consumer.retries` / `.retry-backoff-ms` | `3` / `500` | 消费重试（超过进 `<topic>.DLT`） |

> 这些键在 application.yml 中未做 `${ENV}` 包装（channel 的 `processed-event-store` 例外，由 `CHANNEL_DEDUP_STORE` 驱动）。要打开事件总线（例如配合 `async-task webhook.transport=kafka` 或 `workflow terminal-notification.mode=kafka`），需经 config-server 下发或 JVM 参数设置 `platform.eventbus.enabled=true`，并保证 Kafka 可达。

---

## 14. Interop / Eval / Vision / Voice

### Interop（`app.interop.*`）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `AGENT_BASE_URL` | standalone `http://localhost:18085`；Compose/Helm `http://agentscope-orchestrator:8085` | interop 代理 AgentScope 的目标 |
| `INTEROP_DISCOVERY_ENABLED` | `true` | AgentScope 能力发现，关时仅保留本地 ping |
| `INTEROP_AGENT_POOL_SIZE` | `16` | 单个 interop 实例到 AgentScope 的总连接数及每路由上限，至少 1 |
| `INTEROP_AGENT_POOL_ACQUIRE_TIMEOUT` | `1s` | 等待空闲连接的上限，至少 1ms，受父请求剩余时间约束。连接与读取超时独立计时 |
| `INTEROP_CAPABILITY_TTL` | `60s` | 能力目录有效期，建议全部实例保持一致 |
| `INTEROP_STATE_STORE` | `memory` | Compose 使用 `redis`，与 A2A 上下文共用此配置 |
| `INTEROP_CAPABILITY_REGISTRY_KEY` | `platform:interop:capability-registry:v1` | 跨实例共享的最后有效目录，各环境使用独立键 |
| `INTEROP_A2A_AGENT_NAME` / `_BASE_URL` / `_VERSION` | `langchain4j-platform` / `http://localhost:8080` / `0.1.0` | A2A agent-card 字段 |
| `INTEROP_A2A_AUTH_MODE` | `only` | agent-card 鉴权声明：`only`=Bearer、`dual`=Bearer/API key、`legacy`=API key |

Redis 模式保留原 JSON 键，不设过期。旁键记录内容指纹并按 TTL 过期。普通键 K 对应 `K:fresh:{K}`，带显式 Redis hash tag 的键对应 `K:fresh`。部署时确认 ACL 允许访问两键和执行 Lua、GET、SET、PTTL。旧实例改写不同内容后，新实例下次读取 Redis 时重新发现。不要为了停用目录缓存切换 A2A 状态存储。

Micrometer 计数器 `interop.capability.lookups` 按 `source` 区分本地命中 `local`、共享命中 `shared`、实时发现 `live` 和降级 `fallback`。同一时间窗内用 local 与 shared 增量之和除以四类增量总和估算有效命中率。分母为零时无样本。计数单位是目录查询，单个 HTTP 请求可能查询多次。故障回退不计入命中。若 fallback 持续增加，检查 Redis 访问和 AgentScope 发现端点，确认最新目录能恢复发布。

### Eval（`app.eval.*`）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `EVAL_TARGET_BASE_URL` | `http://edge-gateway:8080` | 默认回归目标 |
| `EVAL_API_KEY` / `EVAL_API_KEY_HEADER` | 空 / `X-API-Key` | 可选 legacy/外部目标凭据；Compose Casdoor-only 不再设置该值 |
| `INTERNAL_SERVICE_TOKEN_ALLOWED_ORIGINS` | `http://edge-gateway:8080` | 专用服务回调令牌允许发送的可信 origin 列表；不要加入不受控目标 |
| `EVAL_JUDGE_ENABLED` / `EVAL_JUDGE_MIN_SCORE` | `true` / `0.7` | LLM judge 断言（默认开） |
| `EVAL_EMBEDDING_ENABLED` / `EVAL_EMBEDDING_MIN_SCORE` | `true` / `0.75` | 语义相似度断言（默认开） |
| `EVAL_GATE_PASS_RATE_TOLERANCE` / `_AVERAGE_SCORE_TOLERANCE` | `0.05` / `0.05` | 双跑门禁容差 |
| `EVAL_GATE_MIN_AGREEMENT` / `EVAL_GATE_RUNS` | `0.6` / `1` | 一致性阈值与每 case 重复次数 |
| `EVAL_BASELINE_DIRECTORY` / `_REPORT_DIRECTORY` / `_SNAPSHOT_DIRECTORY` | 空 | baseline / 报告 / 快照目录 |

### Vision（`app.vision.*`）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `VISION_ENABLED` | `true` | 总开关（默认开；但 `VISION_MODEL` 留空则启动 fail-fast）；关时 `VisionModel` / `VisionController` 全不装配 |
| `VISION_MODEL` | 空 | 视觉逻辑模型名（LiteLLM `model_list` 里的多模态模型）；**开启但留空 → 启动 fail-fast** |
| `VISION_TEMPERATURE` | `0.2` | 看图转写偏确定性 |
| `VISION_MAX_IMAGE_BYTES` | `10485760`（10MB） | 单图字节上限 |
| `VISION_ALLOWED_MIME` | `image/png,image/jpeg,image/webp,image/gif` | 允许的 MIME |
| `VISION_CAPTION_CACHE_SIZE` | `256` | caption 缓存条数（按图内容 SHA-256 去重），0 = 关缓存 |
| `VISION_MAX_UPLOAD` | `12MB` | multipart 上传上限 |

### Voice（`app.voice.*`，:8091，源码默认关）

语音闭环：ASR（转写）→ 转发 conversation-service `/chat` 取回复 → TTS（合成）。端点：`POST /voice/chat`（multipart audio → 音频/JSON）、`POST /voice/chat/stream`（SSE 流式）、`POST /voice/transcribe`（仅转写）。application.yml 默认关；标准本地百炼加载器默认开启 Qwen3 原生 provider。

单跑：`mvn -pl voice-service spring-boot:run`（:8091）。

| 变量 | 默认值 | 说明 |
|---|---|---|
| `VOICE_ENABLED` | `false` | 总开关；关时不装配任何 voice Bean |
| `VOICE_PROVIDER` | `openai` | `bailian` 原生 DashScope 或 `openai` 兼容语音协议 |
| `VOICE_BASE_URL` | `https://api.openai.com/v1` | provider base-url（可指云 OpenAI / Azure / 本地 whisper+tts 网关） |
| `VOICE_API_KEY` | 空（回退 `OPENAI_API_KEY`） | provider 鉴权 key |
| `VOICE_ASR_MODEL` | `whisper-1` | 百炼加载器覆盖为 `qwen3-asr-flash` |
| `VOICE_TTS_MODEL` | `tts-1` | 百炼加载器覆盖为 `qwen3-tts-flash` |
| `VOICE_TTS_VOICE` | `alloy` | 百炼加载器覆盖为 `Cherry` |
| `VOICE_TTS_FORMAT` | `mp3` | TTS 输出音频格式 |
| `VOICE_LANGUAGE` | 空 | ASR 语言提示（留空自动识别） |
| `VOICE_TIMEOUT_SECONDS` | `30` | provider 调用超时（秒） |
| `VOICE_STREAM_MIN_CHARS` | `8` | 流式档单句最小字符数（攒够再合成，`/voice/chat/stream`） |
| `VOICE_MAX_AUDIO_BYTES` | `26214400`（25MB） | 单条音频字节上限 |
| `VOICE_MAX_UPLOAD` | `25MB` | multipart 上传上限（含请求体） |
| `VOICE_CONVERSATION_BASE_URL` | `http://localhost:8081` | 「大脑」= conversation-service 地址（转写文本经此对话取回复） |
| `VOICE_CONVERSATION_CONNECT_TIMEOUT` / `_READ_TIMEOUT` | `1s` / `60s` | 调 conversation-service 的 HTTP 超时 |

---

## 15. 健康检查与可观测

actuator 不在业务端口上，而在**独立的 management 端口 = 业务端口 + 1000**（`MANAGEMENT_PORT`）。业务端口挂着内部
JWT filter，而内部 JWT 只活 5 分钟，Prometheus 与 K8s probe 拿不到静态凭据；management 端口跑在独立子上下文里，
不经过租户 filter，因此运维面免鉴权、业务面鉴权不变。**该端口只在内网/集群内暴露**。

```bash
curl -s http://localhost:9081/actuator/health   # conversation（业务口 8081）
curl -s http://localhost:9084/actuator/health   # knowledge（业务口 8084）
curl -s http://localhost:9086/actuator/health   # async-task（业务口 8086）
curl -s http://localhost:8085/health            # AgentScope 编排：单端口应用，运维面即业务口
```

- `health,info,prometheus` 是全部 16 个 Java 服务的基线；`edge-gateway` 额外有 `gateway`，`conversation`/`agent`/`vision` 额外有 `tokenbudget,cost`。
- 抓取与告警配置随仓库交付：`deploy/prometheus/prometheus.yml` + `alerts.yml`（8 条）；起 Prometheus 用 `docker compose -f deploy/docker-compose.yml --profile observability up -d prometheus`（UI `:19090`）。
- 一致性由 `deploy/test-observability-config.sh` 静态守（CI 内跑）：少 `prometheus`、少 management 端口、端口不等于业务口 +1000、或没进抓取配置都会失败。
- 细节（指标清单、告警阈值口径、PromQL、Helm `mgmt` 端口）见 [observability-guide.md](../平台工程/observability-guide.md)。
- traceId 由 `platform-observability` 的 `TraceIdFilter` 生成并跨服务透传。

---

## 16. 常见排障

### 下游服务返回 401

绕过 `edge-gateway` 直连服务但没带有效 `X-Internal-Token`。调试业务 API 优先从 `localhost:8080` 走；若确需直连，显式开启 `INTERNAL_API_KEY_FALLBACK=true` 后再使用映射的 `X-Api-Key`，完成后立即关闭。

### 内部 JWT 校验失败 / 启动报密钥太短

- `INTERNAL_JWT_SECRET` 必须 ≥32 字节，且 edge-gateway 与所有下游一致。
- 若切了 `platform.security.jwt.algorithm=RS256`，确认 edge-gateway 配了 `private-key`、所有下游配了对应 `public-key`（PEM 或纯 base64）。

### RAG 查询没有结果

- 上传与查询用同一租户 key、同一 `category`。
- `RAG_VECTOR_STORE_PROVIDER`（`in-memory` \| `qdrant` \| `pgvector` \| `milvus` \| `chroma` \| `doris`）是否符合预期；对应 provider 档确认其连接项（如 Qdrant 的 `QDRANT_HOST` / `QDRANT_PORT` / collection）。
- `collection-per-tenant` 隔离下，跨租户不可见属正常。

### GraphRAG 没有图命中

- `RAG_GRAPH_ENABLED=true`；文档含 `subject|relation|object` 格式（换行或分号分隔多条）。
- 想让 `/rag/query` 混入 graph hit 还需 `RAG_GRAPH_INCLUDE_IN_QUERY=true`。
- 查询能否被实体 linker 链到图谱实体（必要时配 `RAG_GRAPH_ALIASES`）。

### Agent 异步任务没有 webhook

- `webhookUrl` 是否传入；`AGENT_TASK_WEBHOOK_ENABLED` / `ASYNC_TASK_WEBHOOK_ENABLED` 是否开。
- authoritative 档下若期望中心投递，需 `AGENT_ASYNC_EXTERNAL_MIRROR_WEBHOOK=true`，否则 agent 本地 notifier 跳过、中心也不投。
- URL 是否命中对应 `*_CALLBACK_ALLOWED_ORIGINS`；DNS 任一答案为私网/保留地址、使用 HTTP、返回 3xx 都会被策略拒绝。查看 outbox 的 `callback_policy` 死信。

### Kafka 事件不流转（channel 收不到 / 终态事件不发）

- 生产端 `platform.eventbus.enabled=true` 且 Kafka 可达（`KAFKA_BOOTSTRAP_SERVERS`）。
- `async-task webhook.transport=kafka` 要求 `ASYNC_TASK_STORE=jdbc`（事务性 outbox）。
- 跨重启去重需消费端 `processed-event-store=jdbc`（channel 用 `CHANNEL_DEDUP_STORE=jdbc` + `channel.dedup.datasource.*`）。

### Vision 启动即失败

`VISION_ENABLED=true` 但 `VISION_MODEL` 留空会 fail-fast（刻意不静默降级）。配一个 LiteLLM `model_list` 里的多模态模型名。

### config-server 不可达

不影响启动 —— `spring.config.import` 用了 `optional:`，各服务 `${ENV:default}` 兜底继续生效。仅集中下发的非密文项会缺失。

### knowledge-service 起不来 / readiness 卡住

- compose 里 knowledge-service 对 `elasticsearch: condition: service_healthy` 是**硬依赖**——ES 未就绪就不启动（首次拉 ES 镜像 + 健康探针需等一会）。用 `docker compose logs -f elasticsearch` 看 ES 是否 green。
- 单跑（非 compose）时 knowledge-service application.yml 默认期望 qdrant/redis/mysql/ES；要零依赖单跑，显式 `RAG_VECTOR_STORE_PROVIDER=in-memory RAG_REGISTRY_STORE=in-memory RAG_GRAPH_STORE=in-memory RAG_ES_ENABLED=false`。

### ES 检索没有 `es`/`hybrid` 命中

- `RAG_ES_ENABLED=true` 且 `RAG_ES_QUERY_ENABLED=true`；ES 可达（`RAG_ES_URIS`）。
- 历史文档需在 ES 开启后重灌才会进 `knowledge_segments_text`（`bash deploy/seed-kb.sh --purge`）。
- 分析器须 `smartcn`（中文），用 `standard` 会按单字切、召回弱。

### 会话 Bearer 401 / 登录后仍鉴权失败

- `SESSION_JWT_SECRET` 必须在 auth-service（签发）与 edge-gateway（验签）一致且 ≥32 字节。
- `/auth/me` 需带 `Authorization: Bearer`（不在免鉴权放行清单）；会话 accessToken 默认 60min 过期，需 `POST /auth/refresh` 轮转。

### 跨域直调网关登录 cookie 不下发 / 刷新失败

- 浏览器从异源直调网关时，刷新 cookie 需 `AUTH_COOKIE_SAME_SITE=None` + `AUTH_COOKIE_SECURE=true`（HTTPS）；同源 nginx 反代 `/auth/*` 可用默认 `Lax`/`false`。
- 网关 CORS 需放行前端 origin（`GATEWAY_CORS_ORIGINS`）且 `allowCredentials=true`（已默认）。

### RBAC 管理面 403 / 428 / 503

- 403：调用方缺 `role-admin` scope（仅 `admin` 角色经登录会话获得，api-key 不含）。
- 428/412：写端点需带 `If-Match`（先 GET 拿 `ETag`）；版本冲突返 412。
- 503：`AUTH_RBAC_ADMIN_WRITES_ENABLED=false`（写被二级开关关闭）。

### RAG 判权 403 / 查询结果被过滤（`RAG_AUTHZ_MODE=enforce`）

- enforce 下 `/rag/query` 只返回调用者对其有 `view` 权限的文档——跨部门/未授权文档被 auth-platform `checkBulk` 过滤属正常；命中中无 `docId` 的条目（如 GraphRAG 三元组）被 fail-closed 丢弃。想先观测不拦截：设 `RAG_AUTHZ_MODE=shadow`（照算记差异、不过滤）。
- `checkBulk`/判权依赖失败时 enforce 档 **fail-closed**（返回空、宁可少给），`shadow` 档 fail-open（返回全集）。确认 `AUTHZ_SERVER_URL`（默认 `:8200`）指向的 auth-platform-server 可达、`AUTHZ_SERVER_TOKEN` 与 server 端 `authz.server.security.token` 一致。
- 灰度看板：`GET :9084/actuator/metrics/knowledge.authz.decisions`（`{mode,operation,permission,decision}`；management 端口，免凭据）。

### 上传文档 403「cannot determine uploader's home department」

enforce 下**新建**（非共享）文档要求判得出上传人部门（内部 JWT 的 `dept` claim）。缺部门即 403、拒绝建档（避免建出无归属、谁都判不了权的文档）。根因通常在身份链路：Casdoor 用户未入唯一部门 group（`<org>/<group>`），或未走 Casdoor Bearer（api-key/会话路径不带 `dept`）。disabled/shadow 不触发此拦截；同名覆盖既有文档需 `edit` 权限。

### Casdoor Bearer 401 / audience 不符 / 启动失败（`EDGE_CASDOOR_ENABLED=true`）

- 401：`only` 档无合法 Casdoor Bearer 直接 401 且不回退；`dual` 档验签失败会回退旧凭据（若旧凭据也缺才 401）。先确认 `CASDOOR_ISSUER` 与 token 的 `iss` 一致、`CASDOOR_JWKS` 可达。
- aud 不符 401：token 的 `aud` 须等于 `CASDOOR_AUDIENCES` 里的基名，或 `<base>-org-<org>` 且已验签 `owner` == `<org>`（Casdoor Shared Application）；前端 `VITE_CASDOOR_CLIENT_ID` 必须 = `edge.casdoor.audiences`。
- 启动即失败：`enabled=true` 但 `CASDOOR_JWKS`/`CASDOOR_ISSUER`/`CASDOOR_AUDIENCES` 缺失，或 `only` 档 `tenant-claim != owner`——刻意 fail-fast，不静默降级。
- 顺序坑：前端切 oidc/dual 前须先开后端 `EDGE_CASDOOR_ENABLED=true`，否则 Casdoor Bearer 落到会话 filter 全 401。
