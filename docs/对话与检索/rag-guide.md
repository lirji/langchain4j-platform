# RAG 接入指南

> 生产新增/更新请使用 `/rag/ingestions`，同步上传示例仅用于兼容或开发。入口限制、持久化、恢复及迁移规则见 [可靠入库接入](可靠入库接入.md)。

本指南面向要把知识库检索（RAG）接进平台的开发者，覆盖 `knowledge-service` 的文档上传、
向量库 / embedding provider 选型、四路混排（vector + keyword + Elasticsearch BM25 全文 + 可选 GraphRAG，RRF 融合）、GraphRAG 图谱查询，
以及 `conversation-service` 侧的 `/chat` RAG 增强与旧语义缓存清理。

所有能力都遵循平台一贯的「接口 + `@ConditionalOnProperty` 多实现」写法。**单测零外部依赖**（纯 POJO）。
注意两套「默认」：`knowledge-service` 的 **application.yml 默认 `qdrant` + `hash` embedding + ES 全文混排 +
JDBC 图谱**；**Docker/Helm 部署**覆盖为百炼 `text-embedding-v4`（1024 维）+
`qwen3-rerank`，Docker 还将 `vision-default` 映射为百炼 `qwen3-vl-plus`。真正零依赖单跑需显式退回
`in-memory` + `hash` + `RAG_ES_ENABLED=false`。Ollama embedding 仍作为可选 provider 保留，但不再是部署默认。

> 端点约定：业务接口都建议走 `edge-gateway`（`http://localhost:8080`，带 `X-Api-Key`）。
> `knowledge-service` 自身监听 `:8084`，仅供服务间直连或本地调试。下文 curl 示例统一走边缘网关。
> 上传/删除需要调用方 api-key 带 `ingest` scope（示例里的 `dev-key-acme-ingest`）；查询只需该租户任意合法 key。

---

## 1. 组件与数据流

```text
上传： POST /rag/documents ─▶ DocumentService
        ├─ (图片) MultimodalEmbeddingModel ─▶ 图片向量入 knowledge_images collection（独立集合）
        ├─ DocumentSplitterFactory 切块 ─▶ EmbeddingModel 向量化
        ├─ EmbeddingStoreRouter.forTenant() 写入按租户隔离的向量 collection
        ├─ DocumentMirror 保存明文分块（供内存 keyword 检索）
        ├─ (ES 开启) SegmentIndexer 同步 upsert 明文分块进 knowledge_segments_text
        ├─ (可选) GraphIngestor 抽取三元组写入 GraphStore
        ├─ DocumentRegistry 登记文档元数据/版本（默认 Redis：rag:docs:<tenant>）
        └─ (authz shadow/enforce) 写 owner + home_dept 授权关系入 SpiceDB（仅新建文档）

查询： POST /rag/query ─▶ KnowledgeQueryService（四路 RetrievalSource 并行召回）
        ├─ vector 检索（按 tenantId + 可选 category 过滤）
        ├─ (默认开) keyword 内存 BM25 近似
        ├─ (默认开) es 真 BM25 全文（Elasticsearch，smartcn）
        ├─ (可选) GraphRAG 命中并入结果
        ├─ HybridFusionService 融合（ES 参与→有效默认 RRF）
        ├─ (authz enforce) 有界 overfetch + 按 view 权过滤候选（checkBulk，公共库放行、无 docId 命中 fail-closed 丢弃）
        └─ (可选) rerank 精排后取 topK 返回
```

租户身份来自内部 JWT 还原出的 `TenantContext`；所有读写都强制按 `tenantId` 隔离，跨租户不可见。

> **文档/部门级细粒度授权（默认关）**：在租户硬隔离之上，可再叠一层**文档级 ReBAC**（接外部 `auth-platform`：Casdoor 身份 + SpiceDB 授权）。由 `app.rag.authz.mode` 门控：`disabled`（默认，与接入前逐字一致）/ `shadow`（只观测打点、不拦截）/ `enforce`（读路径按 `view` 权真过滤、写路径写 owner + 部门关系）。默认 `disabled` 时本层完全不介入，RAG 行为与接入前一致；仅 `enforce` 才需 `auth-platform-server`（:8200）可达。详见第 10 节速查与下文各处 enforce 标注。

---

## 2. 文档上传

端点：`POST /rag/documents`（经边缘网关，需 `ingest` scope）。支持三种形态，走同一个 `DocumentService.upload`：

- **纯文本（JSON）**：`Content-Type: application/json`，字段 `title`（必填）、`text`（必填）、`category`（可选）、`contentType`（可选，默认 `text/plain`）。
- **文件（multipart）**：`Content-Type: multipart/form-data`，表单字段 `file`（必填），可带 `category`。非图片文件由 `DocumentTextExtractor` 抽取文本。
- **图片多模态**：JSON 用 `imageBase64`，或 multipart 用同名 `file`（`image/*`）——走原生 CLIP 多模态 embedding，由 `RAG_MULTIMODAL_ENABLED` 控制（**默认关**；开启时必须配置可达端点，关闭时上传图片返回 400）。详见第 3 节。

文件抽取正文默认限制为 2,000,000 字符（`RAG_PARSING_MAX_TEXT_CHARS`）；超限明确失败，不索引截断正文。同步入口的解析输入错误返回 400，临时原文读取故障返回 503，并通过 `X-Error-Code` 给出稳定分类。预算范围、错误码、切分规则升级及旧任务恢复约束见[可靠入库接入](可靠入库接入.md#文档解析预算与错误分类2026-10-19)。

同一租户下 `title`（displayName）相同的文档会**覆盖并递增版本号**（`docId` 由 `tenantId:displayName` 哈希得到，删除旧向量后重建）。
覆盖时具体删除和重建哪些索引、字段如何变化、原始文件是否保留及各存储的一致性边界，见
[知识库文档更新与存储](知识库文档更新与存储.md)。

> **enforce 授权下的上传（默认关，不影响 disabled）**：当 `app.rag.authz.mode=enforce` 时，**新建**文档会同步写入授权关系——文档 owner = 上传人、并绑定其**部门**（`home_dept`，来自身份链还原出的 `TenantContext.department`）；同名覆盖只更新内容、保留原 owner（不夺权）。因此 enforce 下**上传人无法确定归属部门时上传直接 403**（拒绝创建无部门归属的文档）。`disabled`/`shadow` 下不写关系、不拦截，上传行为与接入前一致。文档分享（`POST /rag/documents/{docId}/share`）在 enforce 下要求调用者对该文档有 `share` 权。

### 文本上传（JSON）

```bash
curl -s -X POST 'http://localhost:8080/rag/documents' \
  -H 'X-Api-Key: dev-key-acme-ingest' \
  -H 'Content-Type: application/json' \
  -d '{"title":"guide.md","text":"这是 acme 的知识库文档。","category":"manual"}'
# 返回 DocumentInfo：{"docId":"...","tenantId":"acme","displayName":"guide.md","segments":1,"version":1,...}
```

### 文件上传（multipart）

```bash
curl -s -X POST 'http://localhost:8080/rag/documents' \
  -H 'X-Api-Key: dev-key-acme-ingest' \
  -F 'file=@./guide.md' \
  -F 'category=manual'
```

### 文档列表 / 详情 / 删除

```bash
# 列出当前租户所有文档
curl -s 'http://localhost:8080/rag/documents' \
  -H 'X-Api-Key: dev-key-acme'

# 查单个文档
curl -s 'http://localhost:8080/rag/documents/{docId}' \
  -H 'X-Api-Key: dev-key-acme'

# 删除（需 ingest scope；同步清理向量、明文镜像与图谱三元组）
curl -s -X DELETE 'http://localhost:8080/rag/documents/{docId}' \
  -H 'X-Api-Key: dev-key-acme-ingest'
```

### 文档分页索引

`GET /rag/documents?page=1&size=20` 可按需启用 Redis 排序索引。适合读多写少的知识库。公共分区沿用共享列表语义。普通租户只有在文档授权关闭时走索引，`shadow` 和 `enforce` 仍处理全集，保留审计和可见总数。不传页码的列表不变。

1. 使用单机 Redis，确认应用可执行 Lua、ZSET、EXPIRE 和 UNLINK。多键脚本未适配 Redis Cluster。默认不配置代号，保持原路径。
2. 所有写入方先升级，再暂停写入、排空旧实例。给所有读写实例设置相同且未使用过的 `RAG_DOCUMENT_PAGE_INDEX_GENERATION`，例如 `pages_01`。允许 1 至 64 个英文字母、数字、下划线或短横线。切换完成后再恢复写入。不要绕过注册表直接修改 Hash。
3. 比对完整列表与首页、末页的文档 ID、顺序和总数。首次访问、写入后首次访问及一小时过期后的首次访问需要全量排序。观察冷请求耗时和 Redis 内存。
4. 回滚时暂停写入并排空启用索引的实例，清空配置值后统一重启。原 Hash 无需迁移。重新开启时换新代号，不复用停用期间可能过时的索引。

### 文档注册表存储

文档元数据（`DocumentRegistry`）默认持久化到 Redis（`RAG_REGISTRY_STORE=redis`，`docker compose` 已内置 redis）；单机无 redis 时切回内存：

```bash
RAG_REGISTRY_STORE=in-memory   # 单机/单测；默认是 redis
```

### 切块策略（可选）

切块由 `DocumentSplitterFactory` 决定，默认 `recursive`（按字符，`max-size=300`，`overlap=50`）。可通过属性调整：

- `app.rag.chunking.strategy`：`recursive`（默认）| `markdown-header` | `parent-child` | `semantic`
- `app.rag.chunking.unit`：`chars`（默认）| `tokens`
- `app.rag.chunking.max-size` / `app.rag.chunking.overlap`
- `parent-child`、`semantic` 各有 `app.rag.chunking.parent.*` / `app.rag.chunking.semantic.*` 细项
- 结构边界优先；模型逻辑调用/token 总预算、邻近章节 Contextual、可选线性分位和 metadata 上限见[可靠入库接入](可靠入库接入.md#模型工作量与上下文成本kdp-06-d)。缺省策略不因候选实验自动改变。

---

## 3. 图片多模态 embedding

> ⚠️ **破坏性变更**：旧的「图 → 文字（caption/OCR）」路径已整体移除。上传图片不再接受 `caption` / `ocrText`
> 字段，也不再有 `RAG_IMAGE_TEXT_*` / `ImageTextProvider`。图片现在走**原生 Qwen-VL / CLIP / jina-clip 多模态 embedding**：
> 图片直接向量化，向量存入**独立的 image collection**（基名 `knowledge_images`，每租户 `knowledge_images_<tenant>`，
> 与文本集合 `knowledge_segments` 物理/维度隔离），不再转成文字混进文本索引。

多模态 embedding 由 `RAG_MULTIMODAL_ENABLED` 开关控制，**默认关闭**；启用时若 `RAG_MULTIMODAL_BASE_URL` 为空会启动 fail-fast，关闭时上传任何图片都会返回明确的 **400**
（提示需开启此开关），不会静默处理。

### 开启

标准本地百炼启动会由 `deploy/load-bailian-env.sh` 配置原生 Qwen3-VL：

```bash
source deploy/load-bailian-env.sh
load_bailian_env
# provider=bailian, model=qwen3-vl-embedding, dimension=1024
```

也可显式指向 OpenAI 兼容的 `/embeddings` 端点（vLLM / TEI / 云 jina）：

```bash
RAG_MULTIMODAL_ENABLED=true
RAG_MULTIMODAL_PROVIDER=openai
RAG_MULTIMODAL_BASE_URL=http://localhost:8000/v1
RAG_MULTIMODAL_API_KEY=                       # 可选
RAG_MULTIMODAL_MODEL=jinaai/jina-clip-v2
RAG_MULTIMODAL_DIMENSION=1024
RAG_MULTIMODAL_BASE_COLLECTION=knowledge_images   # per-tenant 拼成 knowledge_images_<tenant>
RAG_MULTIMODAL_IMAGE_INPUT_FORMAT=data-uri        # 或 base64
RAG_MULTIMODAL_TIMEOUT_SECONDS=60
RAG_MULTIMODAL_MAX_RETRIES=2
RAG_MULTIMODAL_MAX_IMAGE_BYTES=10485760           # 10MB
RAG_MULTIMODAL_TOP_K=5
RAG_MULTIMODAL_MIN_SCORE=0.0
```

### 图片入库

两条入库路径（都需 `ingest` scope）：

```bash
# A) 走通用文档端点：multipart file 为 image/*，或 JSON 带 imageBase64
curl -s -X POST 'http://localhost:8080/rag/documents' \
  -H 'X-Api-Key: dev-key-acme-ingest' \
  -F 'file=@./screenshot.png'

# B) 专用图片端点：multipart 字段名为 image
curl -s -X POST 'http://localhost:8080/rag/image' \
  -H 'X-Api-Key: dev-key-acme-ingest' \
  -F 'image=@./screenshot.png'
# 返回 {"id":"...","fileName":"screenshot.png","type":"image"}
```

`imageBase64` 支持带 `data:image/png;base64,` 前缀。

### 跨模态检索（文本查图片）

```bash
curl -s -X POST 'http://localhost:8080/rag/image-search' \
  -H 'X-Api-Key: dev-key-acme' \
  -H 'Content-Type: application/json' \
  -d '{"query":"退款审批流程图","topK":5,"minScore":0.0}'
# 返回 {"query":"...","results":[{"id":"...","fileName":"screenshot.png","score":0.87}, ...]}
```

`topK` / `minScore` 可选，缺省用 `RAG_MULTIMODAL_TOP_K` / `RAG_MULTIMODAL_MIN_SCORE`。检索严格按当前租户隔离。

---

## 4. 向量库 provider 与租户隔离

> 各 provider 的 **ANN 索引/实现原理**（为什么 milvus 默认 FLAT 是精确非 ANN、pgvector 用 IVFFlat、其余多为 HNSW）与选型建议见 [向量检索：ANN 与 RRF](向量检索-ann与rrf.md)。

由 `RAG_VECTOR_STORE_PROVIDER` 选择（`KnowledgeEmbeddingConfig`）：

| provider | 默认 | 说明 / 关键 env |
|---|---|---|
| `in-memory` | ✅ 默认 | 进程内 `InMemoryEmbeddingStore`，零依赖，适合开发/单测 |
| `qdrant` | | 连接 Qdrant（gRPC），持久化向量库。`QDRANT_HOST` / `QDRANT_PORT` |
| `pgvector` | | PostgreSQL + pgvector（langchain4j 官方组件）。`RAG_PGVECTOR_HOST/_PORT/_DATABASE/_USER/_PASSWORD`；`RAG_PGVECTOR_SEARCH_MODE=HYBRID` 可开向量 + PG 全文 RRF 融合 |
| `milvus` | | Milvus（langchain4j 官方组件）。`RAG_MILVUS_HOST/_PORT`、`RAG_MILVUS_INDEX_TYPE`(FLAT/IVF_FLAT/HNSW)、`RAG_MILVUS_METRIC_TYPE` |
| `chroma` | | Chroma（langchain4j 官方组件）。`RAG_CHROMA_BASE_URL`、可选 `RAG_CHROMA_TENANT/_DATABASE` |
| `doris` | | Apache Doris，自研 JDBC 实现（HNSW ANN + `*_distance_approximate`，走 MySQL 协议）。`RAG_DORIS_JDBC_URL/_USER/_PASSWORD`、`RAG_DORIS_METRIC`(cosine/l2)、`RAG_DORIS_BUCKETS` |

所有 provider 的 collection/表基名由 `RAG_VECTOR_STORE_BASE_COLLECTION`（默认 `knowledge_segments`，缺省沿用
`QDRANT_COLLECTION_NAME`）决定，按租户拼成 `<base>_<tenant>`。

### collection-per-tenant 强隔离（默认）

向量读写通过 `EmbeddingStoreRouter` **按租户路由**（`RAG_VECTOR_STORE_ISOLATION=collection-per-tenant`，默认）：

- qdrant / pgvector / milvus / chroma / doris：每租户一个独立 collection/表，命名 `<base>_<tenantId>`（租户 id 归一化为 `[a-zA-Z0-9_-]`），惰性建、幂等。
- in-memory：每租户一个独立 store。

也可退回 `shared` 模式（单 store + metadata `tenantId` 过滤）：`RAG_VECTOR_STORE_ISOLATION=shared`。

### 维度守卫（dimension guard）

路由器每次取 store 都带上当前 embedding 维度：若目标 collection 已按**别的维度**建立，会 fail-fast 抛
`DimensionMismatchException`。这可挡住「换了 embedding provider 但没重建 collection」导致的静默坏数据——
**换 embedding provider（维度变化）时必须为每个租户重建/清空对应 collection。**

### Qdrant 配置

```bash
RAG_VECTOR_STORE_PROVIDER=qdrant
QDRANT_HOST=localhost
QDRANT_PORT=6334
QDRANT_COLLECTION_NAME=knowledge_segments   # 作为 per-tenant collection 的基名
QDRANT_USE_TLS=false
QDRANT_API_KEY=                             # 可选
QDRANT_TIMEOUT=10s
QDRANT_AUTO_CREATE_PAYLOAD_INDEX=true
RAG_REGISTRY_STORE=redis                    # 多实例时建议共享注册表
```

启用 Qdrant 后会注册 `QdrantHealthIndicator`，纳入 `/actuator/health`。最小冒烟：

```bash
bash deploy/smoke-qdrant-rag.sh
```

---

## 5. Embedding provider

由 `RAG_EMBEDDING_PROVIDER` 选择（`KnowledgeEmbeddingConfig`）：

| provider | 默认 | 维度 | 说明 |
|---|---|---|---|
| `hash` | application.yml 默认 | 64 | 确定性 SHA-256 哈希向量，零依赖，不真调 embedding，适合开发/单测 |
| `openai` | Docker/Helm 默认 | provider 决定 | OpenAI 兼容 embedding；可独立直连百炼，未配独立地址时才复用 `platform.gateway.*` |
| `ollama` | | 模型决定 | 直连本机/远端 Ollama embedding 模型 |

### OpenAI 兼容

```bash
RAG_EMBEDDING_PROVIDER=openai
RAG_EMBEDDING_MODEL=embedding-default
RAG_EMBEDDING_BASE_URL=http://localhost:4000/v1  # 不设则复用 platform.gateway.base-url
RAG_EMBEDDING_API_KEY=sk-litellm-master          # 不设则复用 platform.gateway.api-key
RAG_EMBEDDING_DIMENSIONS=0                    # >0 时向 provider 请求指定维度
RAG_EMBEDDING_TIMEOUT=60s
RAG_EMBEDDING_MAX_RETRIES=3
RAG_EMBEDDING_MAX_SEGMENTS_PER_BATCH=0        # >0 时分批
```

### 阿里云百炼

百炼文本向量接口兼容 OpenAI `/embeddings`，可直接使用 `openai` provider。`text-embedding-v4`
单批最多 10 条，建议显式指定 1024 维并限制批次：

```bash
RAG_EMBEDDING_PROVIDER=openai
RAG_EMBEDDING_BASE_URL=https://<WorkspaceId>.cn-beijing.maas.aliyuncs.com/compatible-mode/v1
RAG_EMBEDDING_API_KEY=<DASHSCOPE_API_KEY>
RAG_EMBEDDING_MODEL=text-embedding-v4
RAG_EMBEDDING_DIMENSIONS=1024
RAG_EMBEDDING_MAX_SEGMENTS_PER_BATCH=10
RAG_VECTOR_STORE_BASE_COLLECTION=knowledge_segments_bailian_v4
```

Docker 一键脚本读取 `deploy/.env` 中的 `BAILIAN_CREDENTIAL_CSV`，不会把 Key 写入 `.env` 或 Git。
已有 Qdrant 切片可无损迁移到新向量空间；脚本只读源 collection，保留 point ID/payload，
并在全部计数核对通过后才切换服务：

```bash
BAILIAN_CREDENTIAL_CSV=/path/to/bailian-export.csv \
  bash deploy/migrate-qdrant-embeddings.sh --activate
```

### Ollama

```bash
RAG_EMBEDDING_PROVIDER=ollama
RAG_EMBEDDING_OLLAMA_BASE_URL=http://localhost:11434
RAG_EMBEDDING_OLLAMA_MODEL=nomic-embed-text
```

> ⚠️ 切换 provider 通常改变向量维度，务必配合第 4 节的维度守卫重建 collection。

---

## 6. 混合检索（vector + keyword + ES BM25 + 可选 GraphRAG，RRF 融合）

端点：`POST /rag/query`（别名 `POST /knowledge/query`）。请求字段（`KnowledgeQueryRequest`）：

| 字段 | 说明 |
|---|---|
| `query` | 必填，查询文本 |
| `topK` | 可选，返回条数，默认 `RAG_QUERY_TOP_K=5` |
| `minScore` | 可选，分数下限，默认 `RAG_QUERY_MIN_SCORE=0.0` |
| `category` | 可选，按分类过滤 |

```bash
curl -s -X POST 'http://localhost:8080/rag/query' \
  -H 'X-Api-Key: dev-key-acme' \
  -H 'Content-Type: application/json' \
  -d '{"query":"知识库文档","topK":3,"category":"manual"}'
```

响应 `KnowledgeQueryReply`：`{query, tenantId, hits:[{id,score,docId,displayName,category,index,text,source,visibility}]}`，
其中 `source` 标注命中来源：`vector` / `keyword` / `es` / `hybrid` / `graph`。

### 融合与排序（四路 → RRF）

> **RRF 到底在算什么**（`1/(k+rank)` 的含义、算例、为什么最终分是「名次分」不能当阈值、与 pgvector 库内 RRF 的区别）见 [向量检索：ANN 与 RRF](向量检索-ann与rrf.md) §4–5。

`KnowledgeQueryService` 并行召回四路 `RetrievalSource`，交 `HybridFusionService` 融合：

1. **vector**：按 `tenantId`（+ 可选 `category`）过滤检索，分数 × `vector-weight`。
2. **keyword**（默认开，`RAG_HYBRID_ENABLED=true`）：基于 `DocumentMirror` 明文分块做内存 BM25 近似打分（当前租户分区内），分数 × `keyword-weight`。
3. **es**（Elasticsearch 真 BM25 全文，`RAG_ES_ENABLED=true` 默认开）：`knowledge_segments_text` 索引 `match+filter` 召回，smartcn 中文分析器，分数 × `es-weight`。ES 关闭时该源不注册。
4. **graph**（可选，见第 7 节）：图谱命中作为补充源并入，固定基分 0.75 × `graph-weight`。
5. **融合策略** `RAG_FUSION_STRATEGY`：留空时——ES 参与查询则**有效默认 `rrf`**（`1/(k+rank)`，`RAG_FUSION_RRF_K=60`，只看名次、免疫 BM25/余弦量纲差），否则 `weighted_max`（同一分块跨源取最大分并标 `hybrid`）。最后按最终分数降序取 `topK`。
6. **（默认关）文档级授权过滤**：`app.rag.authz.mode=enforce` 时，融合后、rerank 前多做一步按 `view` 权过滤——候选池按 `RAG_AUTHZ_CANDIDATE_MULTIPLIER`（与 rerank 放大取 max、不相乘）**有界 overfetch** 并封顶 `RAG_AUTHZ_MAX_CANDIDATES`，非公共候选批量 `checkBulk`（每批 `RAG_AUTHZ_BULK_SIZE`）判权：公共库放行、有 `view` 权保留、**无 docId 命中（如 GraphRAG 三元组）无法资源级判权 → fail-closed 丢弃**。`shadow` 只记差异指标不拦截；`disabled`（默认）完全不介入。

排序权重可调（`weighted_max` 下生效，默认都为 `1.0`）：

```bash
RAG_HYBRID_ENABLED=true            # 关闭则退化为纯向量检索
RAG_ES_ENABLED=true                # ES BM25 全文分支（默认开）
RAG_FUSION_STRATEGY=rrf            # 留空时 ES 参与即有效默认 rrf；也可显式 weighted_max
RAG_HYBRID_KEYWORD_TOP_K=5         # 默认取 RAG_QUERY_TOP_K
RAG_RANKING_VECTOR_WEIGHT=1.0
RAG_RANKING_KEYWORD_WEIGHT=1.0
RAG_RANKING_ES_WEIGHT=1.0
RAG_RANKING_GRAPH_WEIGHT=1.0
```

中文 keyword 检索默认用简单分词，可切到 HanLP 提升中文召回：`RAG_HYBRID_TOKENIZER=simple`（application.yml 默认）| `hanlp`（compose 默认）。ES 分支的中文分词由 smartcn analyzer 负责，不受此开关影响。

> ES 全文混排的索引结构、量纲处理、RRF 细节与冒烟见 [ES 全文混排指南](es-hybrid-rerank.md)；Kibana 查询速查见 [ES / Kibana 查询速查](es-kibana-查询速查.md)。

### 检索增强：rerank / 查询扩展 / 上下文分块

三个正交增强可任意叠加；当前整栈默认开启，均可通过各自的 `*_ENABLED=false` 显式关闭：

```bash
# ① 重排（rerank）：先召回 topK×N 候选，再用 rerank 模型精排回 topK
RAG_RERANK_ENABLED=true
RAG_RERANK_TYPE=bailian                              # Docker/Helm 默认；另可 llm | jina
RAG_RERANK_CANDIDATE_MULTIPLIER=3                    # 召回候选倍数
RAG_RERANK_JINA_MODEL=jina-reranker-v2-base-multilingual   # RAG_RERANK_TYPE=jina 时

# 阿里云百炼 qwen3-rerank（与 embedding 共用 API Key，但 base URL 路径不同）
RAG_RERANK_TYPE=bailian
RAG_RERANK_BAILIAN_BASE_URL=https://<WorkspaceId>.cn-beijing.maas.aliyuncs.com/compatible-api/v1
RAG_RERANK_BAILIAN_API_KEY=<DASHSCOPE_API_KEY>
RAG_RERANK_BAILIAN_MODEL=qwen3-rerank
RAG_RERANK_BAILIAN_TIMEOUT=30s
RAG_RERANK_BAILIAN_MAX_DOCUMENTS=500

# ② 查询扩展（query expansion）：把原始 query 改写成多个变体分别检索后合并去重
RAG_QUERY_EXPANSION_ENABLED=true
RAG_QUERY_EXPANSION_MAX_VARIANTS=4

# ③ 上下文分块（contextual retrieval）：入库时给每个分块补一段文档级摘要上下文，提升召回可判性
RAG_CONTEXTUAL_ENABLED=true
RAG_CONTEXTUAL_MAX_DOC_CHARS=8000                    # 生成上下文时读取的文档最大字符数
```

- **rerank** 作用在召回后、排序前：`topK × RAG_RERANK_CANDIDATE_MULTIPLIER` 个候选进 rerank，取回 `topK`。`llm` 复用聊天模型；`jina` 调 Jina；`bailian` 批量调用 `qwen3-rerank`，失败时保留初始融合顺序（fail-open）。
- **query expansion** 作用在召回前：一次请求实际会做多次向量/keyword 检索再融合，成本更高、召回更全。
- **contextual** 作用在 ingest 期：只影响之后新入库的文档，已入库文档需重新上传才能带上上下文。

---

## 7. GraphRAG（三元组图谱）

**默认开启**（`RAG_GRAPH_ENABLED=true`、图存储 `RAG_GRAPH_STORE=jdbc`）。额外提供 `/rag/graph/**` 图谱查询，并可把图谱命中并入 `/rag/query`；如需回退设 `RAG_GRAPH_ENABLED=false`。

当前抽取为**确定性/受控格式**（`RuleBasedGraphExtractor`）：文本按 `subject|relation|object` 三元组解析，
多条用换行或分号分隔。上传含三元组的文档即会写入图谱（`GraphIngestor`）。

### 开启

```bash
RAG_GRAPH_ENABLED=true                 # 开启 GraphRAG 组件与 /rag/graph/**
RAG_GRAPH_INCLUDE_IN_QUERY=true        # 让 /rag/query 融合图谱命中（默认跟随 RAG_GRAPH_ENABLED）
RAG_GRAPH_MAX_HOPS=2
RAG_GRAPH_MAX_TRIPLES=20
RAG_GRAPH_MAX_TRIPLES_PER_CHUNK=12
RAG_GRAPH_RELATION_WHITELIST=隶属于,使用   # 仅保留白名单关系（留空=不过滤）
RAG_GRAPH_ALIASES=张三经理=张三           # 实体别名归一
RAG_GRAPH_ASYNC=false
RAG_GRAPH_REQUIRE_PROVENANCE=false     # true=丢弃没有版本 provenance 的历史三元组（见下）
```

### 版本 provenance 与判权

三元组的 `sourceId` 形如 `<docId>/v<version>/<name>#<index>`，查询侧据此把 `docId`/`version` 还原进命中，
因此图命中和向量/ES 命中一样会被**按 Registry 当前版本过滤**（过期版本的三元组不再返回），并在
`RAG_AUTHZ_MODE=enforce` 下参与**文档级判权**（此前图命中无 `docId`，enforce 会把它们整类丢弃）。

`RAG_GRAPH_REQUIRE_PROVENANCE=true` 时，还原不出版本归属的历史三元组（引入该格式之前写入的）在检索
源侧直接丢弃——它们既证不明新鲜度也证不明可读性。`combined` 默认 `false`，保持原召回口径；
`RAG_RUNTIME_ROLE=query` 开图检索时必须为 `true`，否则启动校验失败。历史三元组无需迁移：文档下次入库
即带 provenance，旧版本数据由版本 GC 按 `sourceId` 前缀清理。

### 图存储：jdbc（默认）/ in-memory

```bash
RAG_GRAPH_STORE=jdbc        # 默认，持久化到 MySQL（表结构由 knowledge-graph migration 预建）
RAG_GRAPH_DB_URL='jdbc:mysql://mysql:3306/knowledge_graph?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai&nullCatalogMeansCurrent=true'
RAG_GRAPH_DB_USER=knowledge_graph_app
RAG_GRAPH_DB_PASSWORD=knowledge-graph-app-dev
# 或退回进程内（不持久化）
RAG_GRAPH_STORE=in-memory
```

### 查询示例

```bash
# 上传带三元组的文档
curl -s -X POST 'http://localhost:8080/rag/documents' \
  -H 'X-Api-Key: dev-key-acme-ingest' \
  -H 'Content-Type: application/json' \
  -d '{"title":"people.md","text":"张三|隶属于|研发部\n研发部|使用|LangChain4j","category":"org"}'

# 图谱邻居查询（POST /rag/graph/query）
curl -s -X POST 'http://localhost:8080/rag/graph/query' \
  -H 'X-Api-Key: dev-key-acme' \
  -H 'Content-Type: application/json' \
  -d '{"query":"张三负责什么团队","maxHops":2,"category":"org"}'

# 列实体（GET /rag/graph/entities，可选 category 过滤）
curl -s 'http://localhost:8080/rag/graph/entities?category=org' \
  -H 'X-Api-Key: dev-key-acme'

# 融合了图谱命中的混合检索
curl -s -X POST 'http://localhost:8080/rag/query' \
  -H 'X-Api-Key: dev-key-acme' \
  -H 'Content-Type: application/json' \
  -d '{"query":"张三负责什么团队","topK":5,"category":"org"}'
```

`/rag/graph/query` 请求字段：`query`（必填）、`maxHops`、`maxTriples`、`category`。
`/rag/graph/**` 仅在 `RAG_GRAPH_ENABLED=true`（存在 `GraphSearchService` bean）时注册。

---

## 8. conversation 侧 RAG 增强（`/chat`）

`conversation-service` 可在 `/chat` 调 LLM 前，自动跨服务调用 `knowledge-service` 检索并把命中拼进 prompt
（`RagPromptAugmenter`）。**默认开启**（`CONVERSATION_RAG_ENABLED=true`）；如需回退设 `CONVERSATION_RAG_ENABLED=false`。

```bash
CONVERSATION_RAG_ENABLED=true
KNOWLEDGE_BASE_URL=http://knowledge-service:8084
CONVERSATION_RAG_TOP_K=5
CONVERSATION_RAG_MIN_SCORE=0.0
CONVERSATION_RAG_CATEGORY=manual          # 留空则不限分类
CONVERSATION_RAG_MAX_CONTEXT_CHARS=4000   # 拼接上下文的字符上限
CONVERSATION_RAG_CONNECT_TIMEOUT=1s
CONVERSATION_RAG_READ_TIMEOUT=3s
CONVERSATION_RAG_MAX_INFLIGHT=32
CONVERSATION_RAG_POLICY=OPTIONAL
```

每个对话实例默认最多同时发出 32 个知识库请求。达到上限时立即结束本次检索，记录 `UNAVAILABLE`，不排队、不重试。`OPTIONAL` 允许无检索上下文继续回答，`REQUIRED` 和 `STRICT_CITATION` 在下游不可用时返回 503，无命中或证据超出预算时返回 422。增加实例数时应按下游总容量调整单实例上限。

在管理端口的 Prometheus 指标中，`rag_client_inflight` 显示当前调用数，`rag_client_rejected_total` 统计本地过载拒绝。`rag_context_seconds_bucket` 按策略和结果统计对话侧检索耗时，包含 HTTP 调用和上下文拼装。知识库按扩展、召回、融合、版本过滤、授权和重排记录耗时，可用下式查看各阶段最近五分钟的 P95。

```promql
histogram_quantile(0.95, sum by (le, stage) (rate(rag_query_stage_seconds_bucket[5m])))
```

启用版本校验时，私有库和公共库各自去重，Redis 每批最多读取 64 个文档，缺失或退役的版本不会作为有效证据。JDBC 图遍历在每一跳内按 32 个实体分批，优先返回先命中种子的边。检索指标只使用固定的阶段、策略和状态等标签。

普通 `/chat` 命中后会以 `<source id="...">` 块注入上下文。

```bash
curl -s -X POST 'http://localhost:8080/chat?chatId=u1' \
  -H 'X-Api-Key: dev-key-acme' \
  -H 'Content-Type: application/json' \
  -d '{"message":"退款审批规则是什么？"}'
```

租户随内部 JWT 透传到 `knowledge-service`，因此只会命中当前租户自己的知识库。

---

## 9. L1 语义缓存（`SemanticCache`）

同步 `/chat` 每轮使用当前用户的历史、类目和检索权限。相似的问题可能需要不同回答，因此即使组件开启，也不查询或回填租户答案桶。流式对话同样不使用该桶。

`DELETE /chat/cache` 仍可清理当前租户旧桶，带 `question` 时定向清理。组件关闭时清理 0 条。Redis TTL 作用于整个桶，默认不过期。知识库的失效通知继续兼容旧桶，不能作为权限检查。

## 10. 默认开关速查

下表「默认」以 application.yml 的 `${ENV:default}` 为准；`docker-compose` demo 覆盖列另注。

| 能力 | 环境变量 | application.yml 默认 | compose 覆盖 |
|---|---|---|---|
| 向量库 provider | `RAG_VECTOR_STORE_PROVIDER` | `qdrant` | 同（`qdrant`） |
| 租户隔离 | `RAG_VECTOR_STORE_ISOLATION` | `collection-per-tenant` | 同 |
| embedding provider | `RAG_EMBEDDING_PROVIDER` | `hash`（64 维） | `openai` / 百炼 `text-embedding-v4`（1024 维） |
| 文档注册表 | `RAG_REGISTRY_STORE` | `redis` | 同 |
| 图片多模态 embedding | `RAG_MULTIMODAL_ENABLED` | `false` | 同；开启时需自备 CLIP 端点并配置 base URL |
| keyword 混合检索 | `RAG_HYBRID_ENABLED` | `true` | 同 |
| keyword 分词器 | `RAG_HYBRID_TOKENIZER` | `simple` | `hanlp` |
| ES 全文混排 | `RAG_ES_ENABLED` | `true` | 同 |
| ES 分析器 | `RAG_ES_ANALYZER` | `smartcn` | 同 |
| 融合策略 | `RAG_FUSION_STRATEGY` | 空（ES 开→有效默认 `rrf`） | 显式 `rrf` |
| 重排 rerank | `RAG_RERANK_ENABLED` / `RAG_RERANK_TYPE` | `true` / `llm` | `true` / `bailian`（`qwen3-rerank`） |
| 查询扩展 | `RAG_QUERY_EXPANSION_ENABLED` | `true` | 同 |
| 上下文分块 | `RAG_CONTEXTUAL_ENABLED` | `true` | 同 |
| GraphRAG | `RAG_GRAPH_ENABLED` | `true` | 同 |
| GraphRAG 图存储 | `RAG_GRAPH_STORE` | `jdbc` | 同 |
| 公共/共享知识库 | `RAG_PUBLIC_ENABLED` | `true` | 同 |
| 文档级授权模式 | `RAG_AUTHZ_MODE` | `disabled` | 同（`disabled`） |
| 授权候选放大倍数 | `RAG_AUTHZ_CANDIDATE_MULTIPLIER` | `3` | 同 |
| 授权候选池上限 | `RAG_AUTHZ_MAX_CANDIDATES` | `200` | 同 |
| 授权 checkBulk 批次 | `RAG_AUTHZ_BULK_SIZE` | `100` | 同 |
| 严格租户模式 | `RAG_AUTHZ_STRICT_TENANT_ONLY` | `false` | 同 |
| auth-platform server | `AUTHZ_SERVER_URL` | `http://localhost:8200` | `http://host.docker.internal:8200` |
| auth-platform 服务凭据 | `AUTHZ_SERVER_TOKEN` | 空（server 未开鉴权时留空） | 同（空） |
| conversation RAG 增强 | `CONVERSATION_RAG_ENABLED` | `true` | 同 |
| 旧语义缓存组件（不影响对话生成） | `CONVERSATION_SEMANTIC_CACHE_ENABLED` | `true` | 同 |

## 从 Obsidian vault 导入

Obsidian 是 Markdown 笔记/知识管理工具（`.md` 文件 + 文件夹 + `[[双链]]` + frontmatter），本身不做检索——把它作为**知识来源**导入本平台 RAG。其形态与平台高度契合：Markdown 标题 → `MarkdownHeaderSplitter` 分块；`[[双链]]` → GraphRAG 三元组；frontmatter `category`/文件夹 → `category` 过滤。

把 vault 打成 zip，一次导入：

```bash
curl -s -X POST 'http://localhost:8080/rag/obsidian/import' \
  -H 'X-Api-Key: dev-key-acme-ingest' \
  -F 'file=@my-vault.zip' \
  -F 'category=manual'
# 返回 {"notesImported":N,"wikilinksAsTriples":M,"skipped":K,"importedTitles":[...]}
```

映射规则：
- 每篇 `.md` → 一个文档（正文经现有上传管线分块/embedding/入库）；`.obsidian/` 配置目录自动跳过。
- `category` 优先级：笔记 frontmatter 的 `category` > 请求参数 `category` > 顶层文件夹名。
- `[[目标笔记]]`（含 `[[目标|别名]]`、`[[目标#小节]]`）→ GraphRAG 三元组 `本笔记|链接到|目标笔记`，**直接写图存储、不掺进向量索引**；需 `RAG_GRAPH_ENABLED=true`（默认已开）才生成（若显式设 `false` 则只导入正文）。导入后可用 `/rag/graph/query` 按笔记关系查邻居。

## 知识运营闭环

已有RAG工作台新增反馈、候选修订、检查、审核、发布、检索复查和新版本回滚入口。启用JDBC运营存储及配置拆分检索地址后使用，操作与故障恢复见 [知识运营指南](knowledge-operations-guide.md)。内容契约检查不等于语义正确性评测，入库READY才显示已发布。
