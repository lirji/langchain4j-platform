# 记忆接入指南（多轮记忆 + 长期用户画像）

本指南面向要给对话加"记忆"的开发者，覆盖 `conversation-service`（`:8081`）里**两条正交的记忆轴**：

- **多轮记忆（会话内 / short-term）**：按 `chatId` 保留最近若干轮，换个会话就忘、跨会话不共享。
  **默认开启**、内存滑窗，零外部依赖；`redis` 档多副本共享 + 重启不丢。
- **长期用户画像（跨会话 / long-term）**：记住"关于这个**用户**、值得**跨会话**长期保留"的事实——
  偏好、稳定属性、反复诉求。下次该用户任意新会话进来被召回注入。**默认开启**，按确认状态和有效期过滤后召回最近的条目。

长期画像默认使用 JDBC。开发环境可显式关闭画像或选用内存存储，内存模式不提供审批治理。

> 端点约定：业务接口都走 `edge-gateway`（`http://localhost:8080`，带 `X-Api-Key`）。网关校验 api-key → 签发短时内部 JWT → 转发下游。
> `conversation-service` 自身监听 `:8081`，仅供服务间直连或本地调试。下文 curl 统一走边缘网关，示例 key `dev-key-acme`（租户 `acme`，用户 `alice`）。
> 租户/用户身份随内部 JWT 传播，在下游还原进 `TenantContext`（见 `架构文档.md` 的两层网关设计）。

---

## 1. 两条记忆轴的区别

项目原有的多轮 `ChatMemory`（`messages` / `tokens` / `summary` 三种滑窗）是**会话内**记忆：按 `chatId`
保留最近若干轮，**换个会话就忘**、跨会话不共享。

长期画像补的是**另一条轴**：记住"关于这个**用户**、值得**跨会话**长期保留"的事实。

| | 多轮记忆（默认开） | 长期画像（默认开） |
| --- | --- | --- |
| 键 | `(tenantId, userId, chatId)`（一次会话） | `(tenant, user)`（跨该用户所有会话） |
| 内容 | 最近 N 轮原始消息（或摘要） | 抽炼后的 durable 用户事实 |
| 生命周期 | 会话结束 / 滑出即忘 | 长期保留（带容量上限淘汰） |
| 注入 | 由 `@AiService` 自动进 prompt 历史 | chat 前召回、每轮新鲜拼进系统提示 `context` |
| 开关 | `CONVERSATION_MEMORY_*`（默认 in-memory + messages 档） | `CONVERSATION_MEMORY_PROFILE_*`（默认开，`jdbc` 档） |
| 端点 | 内嵌在 `/chat`、`/chat/memory` 等所有走记忆的对话端点 | `/chat/memory`、`GET/DELETE /memory/profile` |

> `/chat/memory` 端点**同时用到两条轴**：它用同一个 `(tenantId, userId, chatId)` 键拿到多轮窗口记忆，
> 又在对话前召回并注入该用户的长期画像、对话后异步更新画像。

---

## 2. 多轮记忆（会话内滑窗）

### 2.1 做什么 / 怎么工作

langchain4j 的 `@AiService`（`conversation/Assistant.java`）会自动发现唯一的 `ChatMemoryProvider`
bean（`memory/ChatMemoryConfig`）并注入，使 `Assistant.chat(@MemoryId chatId, …)` 具备**按会话隔离**的多轮记忆。

- **记忆键**由服务端租户、用户和请求中的 `chatId`（默认 `default`）决定。三个字段分别用无填充 Base64URL 编码，以点连接并加 `v2.` 前缀。
  同步、流式、自动路由、画像对话和影子历史使用同一规则。旧窗口缺少所有者，升级后从空窗口开始，不回读旧键。长期画像保留。
- **用户原始消息进记忆**：RAG 检索到的来源、长期画像前缀等都经系统提示 `context` **每轮新鲜注入**，
  **不落进历史**——避免多轮下 source/前缀在记忆里累积膨胀。

### 2.2 三种滑窗模式（`window-mode`）

| 模式 | 实现 | 行为 | 何时用 |
| --- | --- | --- | --- |
| `messages`（默认） | `MessageWindowChatMemory` | 保留最近 `max-messages` 条，更旧的**直接丢弃** | 通用、最省 |
| `tokens` | `TokenWindowChatMemory` + `OpenAiTokenCountEstimator` | 按 token 预算保留，超 `max-tokens` 丢最旧 | 想按上下文长度而非条数控窗 |
| `summary` | `SummarizingChatMemory`（本项目自研） | 溢出的旧消息经 LLM **压缩成一条系统摘要**而非丢弃，长对话仍保早期要点 | 长对话、早期上下文重要 |

> `summary` 档每次溢出多一次网关 `ChatModel` 调用（压缩），摘要系统消息始终置于最前、不计入 `max-messages`。
> `tokens` 档的 `token-model`（默认 `gpt-4o-mini`）只作 tokenizer 依据，与实际调用的模型无关。

### 2.3 配置（默认值以 `application.yml` 为准）

```yaml
app:
  conversation:
    memory:
      store: in-memory        # in-memory（默认，重启即丢）| redis（多副本共享 + 重启不丢）
      window-mode: messages   # messages（默认）| tokens | summary
      max-messages: 20        # messages/summary 档窗口条数
      max-tokens: 2000        # tokens 档 token 预算
      token-model: gpt-4o-mini   # tokens 档 tokenizer 依据
      redis-ttl: P7D          # redis 档会话 TTL（ISO-8601，如 P7D / PT12H；0s/负值 = 永不过期）
```

对应环境变量（起服务时设）：`CONVERSATION_MEMORY_STORE` / `_WINDOW_MODE` / `_MAX_MESSAGES` / `_MAX_TOKENS` /
`_TOKEN_MODEL` / `_REDIS_TTL`。

### 2.4 存储后端

- **`in-memory`（默认）**：`InMemoryChatMemoryStore`，进程内、重启即丢，零依赖，适合本地/单测。
- **`redis`**：`RedisChatMemoryStore`，按 `chat:mem:<memoryId>` 存 langchain4j 序列化的消息 JSON + TTL。
  **多副本共享同一份会话记忆、重启不丢**。需要一个可达的 Redis（`spring.data.redis.*`）。
  `redis-ttl` 为 `0s` 或负值时不设过期。

### 2.5 curl：多轮记忆

同一个 `chatId` 连续两轮，第二轮助手应"记得"第一轮说的名字：

```bash
# 第一轮：告诉助手一个上下文
curl -s -X POST 'http://localhost:8080/chat?chatId=s1' \
  -H 'X-Api-Key: dev-key-acme' -H 'Content-Type: application/json' \
  -d '{"message":"我叫王五，在做退款对账。"}'
# → {"reply":"...","chatId":"s1","tenantId":"acme","userId":"alice"}

# 第二轮：同一 chatId，助手应记得"王五"
curl -s -X POST 'http://localhost:8080/chat?chatId=s1' \
  -H 'X-Api-Key: dev-key-acme' -H 'Content-Type: application/json' \
  -d '{"message":"我刚说我叫什么？"}'

# 换个 chatId=s2 → 全新会话，助手不再记得（会话内记忆按 chatId 隔离）
curl -s -X POST 'http://localhost:8080/chat?chatId=s2' \
  -H 'X-Api-Key: dev-key-acme' -H 'Content-Type: application/json' \
  -d '{"message":"我刚说我叫什么？"}'
```

---

## 3. 长期用户画像（跨会话记忆）

> 新项目里这是 `conversation-service` 的 `memory/profile/` 包，端点 `/chat/memory`、`GET/DELETE /memory/profile`，
> **默认开**（`CONVERSATION_MEMORY_PROFILE_ENABLED=true`）：每轮多一次 temp=0 抽取调用；置 `false` 则关闭、对话链零变化。

### 3.1 做什么

记住偏好（"偏好邮件联系"）、稳定属性（"是 Pro 套餐用户"）、反复诉求（"多次咨询退款政策"）这类
**跨会话 durable** 的用户事实。下次该用户任意新会话进来，这些画像被召回注入，助手"记得"他。

### 3.2 架构（`memory/profile/` 包）

```text
  chat 请求 ─► recall(tenant,user) ─► 注入"【关于该用户的长期记忆…】"到系统提示 context ─► Assistant.chat ─► reply
                                                                                            │
                          observe(原始 userMsg, reply) ──默认异步──► ProfileExtractor(temp=0)
                                                                          │ 抽 durable 事实
                                                                  UserProfileStore.add(去重 + 容量上限)
```

| 类 | 职责 |
| --- | --- |
| `MemoryItem` / `MemoryFact` / `ExtractedMemories` | 持久化记忆项 + 抽取的结构化输出（`MemoryFact` 带 `type`：preference/attribute/issue/other） |
| `ProfileExtractor` | `@AiService`（temp=0 判官模型，`GatewayChatModelFactory.buildDeterministic()`）：一轮对话 → durable 用户事实。prompt 强约束"只抽持久、跳过一次性、多数轮返回空"，含正/反例 |
| `UserProfileStore` + `JdbcUserProfileStore` | MySQL 持久化，按 `(tenant,user)` 隔离；所有者行锁覆盖去重、容量淘汰和清空；内存变体仅显式开发测试 |
| `UserProfileService` | `recall`（渲染最近 N 条 `- text` 项目符号块）+ `observe`（**默认异步**抽取入库，失败被吞） |
| `UserProfileChatService` | 包装 `Assistant.chat`：召回注入 + 异步观察（跟 RAG `context` 注入同范式，不改主 `Assistant`） |
| `MemoryProfileConfig` | `@ConditionalOnProperty(app.conversation.memory.profile.enabled)` 装配全部 + `profileExecutor` 线程池 |
| `MemoryProfileController` | `/chat/memory`、`GET/DELETE /memory/profile` |

**复用链**：多租户鉴权（`X-Api-Key` → tenant+user）/ 限流 / 配额 / 审计全走现有安全链；
`user` 取自 `TenantContext.current().userId()`（api-key 映射的用户），画像天然只操作调用者自己的那一份。

### 3.3 配置

```yaml
app:
  conversation:
    memory:
      profile:
        enabled: true         # 默认开；置 false 则关闭、对话链零变化
        store: jdbc           # 默认 MySQL 持久化；in-memory 仅显式开发测试
        max-items: 50         # 每用户记忆上限，超出淘汰最旧
        recall-limit: 12      # chat 前注入召回最近多少条
        async: true           # 观察（抽取 + 入库）异步，不阻塞 chat 响应
```

对应环境变量：`CONVERSATION_MEMORY_PROFILE_ENABLED` / `_STORE` / `_MAX_ITEMS` / `_RECALL_LIMIT` / `_ASYNC`。

### 3.3.1 持久化运行要求

- `CONVERSATION_PROFILE_DB_URL`：画像专属 MySQL JDBC URL；本地默认 `localhost:3306/conversation`。
- `CONVERSATION_PROFILE_DB_USER`：应用账号，默认 `conversation_app`，只授予 SELECT/INSERT/UPDATE/DELETE。
- `CONVERSATION_PROFILE_DB_PASSWORD`：经环境或 Secret 注入，应用配置不提供明文默认口令。
- `CONVERSATION_PROFILE_DB_POOL_SIZE`：默认 4，允许 1–32。
- `CONVERSATION_PROFILE_DB_CONNECTION_TIMEOUT_MS`：默认 3000，允许 250–30000。

先通过独立 `database-migrations` 执行 `MIGRATION_SCHEMA=conversation`，再启动服务。
Compose 的 `migrate-conversation` 是应用前置；Helm 增加同名 schema hook，应用和迁移分别取 Secret。
已有本地 MySQL 卷不会自动重跑 init SQL；应使用管理员按新增库/账号 SQL 有界补齐，不删除卷。
`change-me` 仅为本地 Compose/Helm 占位；生产必须预置数据库、最小权限账号和 Secret。

使用共享 dev_infra 时执行 `python3 deploy/dev-infra/manage.py provision`，为 `lc4j_conversation` 配置
独立 APP/MIGRATOR 账号；已有 `.dev-infra.env` 只增加缺失 key，不轮换旧凭据。使用既有 compose.sh
启动前置迁移与应用即可。旧内存版本备份允许没有 conversation 库；历史备份恢复仅处理 manifest
实际包含的库，新库由 Flyway 初始化。**不需要重新执行旧栈 backup/migrate。**

画像默认启用。需要不依赖数据库的开发场景时显式关闭画像，或显式选择 `in-memory`。
缺表/连接故障不会自动切回内存；启动时验证 schema，读/清空错误会向调用者传播。
抽取仍沿用既有异步 best-effort 策略，写入失败会记录告警，不等于画像已保存。

旧 JVM 内存中的画像不能凭数据库迁移自动恢复；需要保留时必须在旧进程停止前另行授权导出。
回退可关闭画像功能，保留新增表。切到旧二进制或内存模式无法读取数据库中已有画像。
治理版通过所有者 generation 阻止清空/遗忘/停用之前启动的抽取回填；代次在对话调用之前捕获，写候选时在数据库锁内复查。

验证：`mvn -pl conversation-service -am test`；真实数据库执行
`python3 deploy/test-profile-memory-mysql.py`，只使用 dev_infra 独立临时库和临时账号，结束后清理。

### 3.4 端点 / 响应体

| 方法 | 路径 | 说明 | 响应体 |
| --- | --- | --- | --- |
| POST | `/chat/memory` | 带长期记忆的对话：召回注入 + 异步更新画像 | `{"reply","chatId","tenantId","userId"}` |
| GET | `/memory/profile` | 列出当前用户的长期记忆 | `{"count","items":[MemoryItem…],"tenantId"}` |
| DELETE | `/memory/profile` | 逻辑清空画像，返回本次标记条数；正文墓碑保留，正常查询与召回不可见 | `{"removed","tenantId"}` |

> 未开启时三个端点均返回 `{"error":"User profile memory not enabled. Set app.conversation.memory.profile.enabled=true.","tenantId":…}`。
> `MemoryItem` 字段：`id`（归一文本 hashCode 十六进制，稳定去重键）、`text`、`type`、`createdAtEpochMs`、`sourceChatId`（来源会话，便于溯源）。

### 3.5 怎么跑 / curl

起服务时开启画像（其余走默认）：

```bash
CONVERSATION_MEMORY_PROFILE_ENABLED=true \
  mvn -pl conversation-service spring-boot:run
# 或 docker compose -f deploy/docker-compose.yml up --build（在 compose 里设该环境变量）
```

```bash
# 第一轮：告诉助手一个偏好（会被异步抽进画像）
curl -s -X POST 'http://localhost:8080/chat/memory?chatId=s1' \
  -H 'X-Api-Key: dev-key-acme' -H 'Content-Type: application/json' \
  -d '{"message":"以后有事发我邮箱就行，我不看短信"}'

# 稍等异步抽取入库后，换一个全新会话 chatId=s2：助手应"记得"偏好邮件（画像被召回注入）
curl -s -X POST 'http://localhost:8080/chat/memory?chatId=s2' \
  -H 'X-Api-Key: dev-key-acme' -H 'Content-Type: application/json' \
  -d '{"message":"怎么联系我比较好？"}'

# 查看当前用户画像（透明可审）
curl -s 'http://localhost:8080/memory/profile' -H 'X-Api-Key: dev-key-acme'
# → {"count":1,"items":[{"id":"...","text":"偏好邮件联系","type":"preference","createdAtEpochMs":...,"sourceChatId":"s1"}],"tenantId":"acme"}

# 逻辑清空画像（不等同于物理擦除）
curl -s -X DELETE 'http://localhost:8080/memory/profile' -H 'X-Api-Key: dev-key-acme'
# → {"removed":1,"tenantId":"acme"}
```

> `async: true`（默认）下抽取入库在后台线程池（`profile-observe-*`，core 1 / max 2 / queue 128）跑，
> 所以第一轮返回后画像可能还没落库——演示时第二轮前稍等，或临时设 `CONVERSATION_MEMORY_PROFILE_ASYNC=false` 让观察同步完成。

---

## 4. 决策 / 坑 / 故意不做

**决策**（这些是老单体文档沉淀下来的设计洞察，迁移时原样保留）：

- **独立端点 `/chat/memory` 而非改主 `/chat`**：跟 `/chat/auto`、`/chat/sql` 一样，新能力走新端点，主链零回归（画像召回只在 `/chat/memory`，不折进主 `/chat`）。生产要全局开就把召回注入折进 `/chat`（按信号）。
- **异步观察**：抽取是额外一次 LLM 调用，投后台不拖慢响应（与 `summary` 档异步压缩同理）。
- **注入走系统提示 `context` 而非落历史**：每轮新鲜注入、对 guardrail/RAG 透明；观察用**原始**消息（不含注入前缀），让抽取看到干净输入、也避免前缀在多轮记忆里累积。
- **抽取走 temp=0 判官模型**：画像应稳定，不该同段对话每次抽出不同事实。

**坑**：

- **抽取宁缺毋滥**：prompt 强约束"多数轮返回空"——记忆库塞满噪声反而拖累注入质量、涨 token。
- **去重是 lexical（v1）**：归一（小写 + 去空白/标点）后相等或互为子串才算重复，能去掉「偏好邮件」vs「偏好邮件联系」，但语义近似非子串（「偏好邮件」vs「偏好通过邮件联系」）抓不到——要 embedding 消歧（后续）。
- **多副本**：`in-memory` 画像 store 是进程内 + per-key 锁（限单 JVM）；多轮记忆的 `in-memory` 档同理。多 pod 部署时：多轮记忆切 `CONVERSATION_MEMORY_STORE=redis` 即可共享；长期画像的 Redis 变体接口已留、尚未实现（`UserProfileStore` 只有内存实现）。

**故意不做**（决策记录）：

| 项 | 为什么 |
| --- | --- |
| embedding 语义检索 / 消歧 | v1 用 lexical 去重 + 全量召回（`recall-limit` 截断）够用；大画像库再上向量 |
| 记忆 update/forget（mem0 的改写/遗忘） | v1 只 add + 去重 + 容量淘汰；带冲突消解的 update 是后续 |
| 自动注入主 `/chat` | 独立端点更安全（主 `/chat` 不自动召回画像）；按信号折入 |
| 长期画像 Redis 持久化实现 | 接口已留（`UserProfileStore`），按信号补（可参考多轮记忆的 `RedisChatMemoryStore`） |

---

## 5. 开关速查

多轮记忆（默认**开启**，内存滑窗）：

| 环境变量 | 默认 | 说明 |
| --- | --- | --- |
| `CONVERSATION_MEMORY_STORE` | `in-memory` | `in-memory`（重启丢）\| `redis`（多副本共享 + 重启不丢，需 Redis） |
| `CONVERSATION_MEMORY_WINDOW_MODE` | `messages` | `messages` \| `tokens` \| `summary`（旧消息 LLM 压缩为摘要） |
| `CONVERSATION_MEMORY_MAX_MESSAGES` | `20` | `messages`/`summary` 档窗口条数 |
| `CONVERSATION_MEMORY_MAX_TOKENS` | `2000` | `tokens` 档 token 预算 |
| `CONVERSATION_MEMORY_TOKEN_MODEL` | `gpt-4o-mini` | `tokens` 档 tokenizer 依据 |
| `CONVERSATION_MEMORY_REDIS_TTL` | `P7D` | `redis` 档会话 TTL（ISO-8601；`0s`/负值 = 永不过期） |

长期用户画像（默认**开启**，默认 JDBC 持久化）：

| 环境变量 | 默认 | 说明 |
| --- | --- | --- |
| `CONVERSATION_MEMORY_PROFILE_ENABLED` | `true` | 总开关；置 `false` 时 `/chat/memory`、`/memory/profile` 返回禁用提示 |
| `CONVERSATION_MEMORY_PROFILE_STORE` | `jdbc` | MySQL 持久化；`in-memory` 仅供显式开发测试，无故障自动回退 |
| `CONVERSATION_MEMORY_PROFILE_MAX_ITEMS` | `50` | JDBC 接受 1–1000；超出按插入顺序淘汰最旧 |
| `CONVERSATION_MEMORY_PROFILE_RECALL_LIMIT` | `12` | chat 前召回注入最近多少条 |
| `CONVERSATION_MEMORY_PROFILE_ASYNC` | `true` | 抽取 + 入库是否异步（不阻塞 chat 响应） |

---

## 关联文档

- 两层网关 / 租户身份传播 → `架构文档.md`
- 对话侧 RAG 增强、旧缓存清理、`/chat` 全貌 → `rag-guide.md`
- 运行配置 / 起栈 / Redis 等基础设施 → `operations.md`
- 接口速查 → `api-reference.md`


## 可治理记忆（2026-10-14）

需先执行 conversation V2 迁移，再切换治理版实例；迁移前条目保持 ACTIVE，新模型抽取以 PENDING 入库，当前用户确认后才参与召回。旧 `/memory/profile` 形状保留，只展示当前可召回条目；新治理接口 `/memory/governance` 展示候选、有效期、固定标记和版本。对话侧栏「管理记忆」连接真实接口，可确认/拒绝、修正、固定、遗忘、启停和查看最近50项操作。

每个用户的总条目数仍遵循 max-items；候选只可替换旧的未固定候选，不能淘汰已确认内容。显式内部 add 保留历史兼容语义，业务抽取统一走 offer。单条正文上限2000字符，每轮模型输出最多处理20条；新治理能力仅在 JDBC 模式可用，内存开发实现不声称具有治理语义。

清空与单条遗忘使用 `DELETED=1` 逻辑删除，正文及来源引用仍保留在数据库墓碑中；所有正常查询与召回只读取 `DELETED=0`，并增加所有者代次阻止旧抽取回填。该接口不再表示物理擦除；审计不保存正文，仍保留所有者、动作、记录号、版本和UTC时间。停用保留已有内容，但禁止召回和候选写入；重新启用也改变代次。逻辑删除不释放存储空间，备份和已开始推理的上下文也不会自动撤销；备份到期清除由部署方策略决定，未编造法定保留期限。审计表持续增长，需纳入备份及容量监控；本轮不擅自自动删除审计。

回滚：治理生效后旧应用不理解候选状态与代次，不能并行运行旧画像写入者。先关闭画像功能并停止在途任务，再回退应用；保留 V2 列/审计表，不反向清空迁移。重新启用需使用治理版。知识运营与完整数据保留策略见本轮设计文档。

## AgentScope 共享用户画像

展示控制台的「长期记忆」保留原页面地址 `/m/chat/chat.memory`，通过网关调用 `POST /agent/chat`，需要同时具备 `agent` 和 `chat` 权限。请求体示例为 `{"chatId":"web-demo","message":"现在有什么记忆吗？"}`。直接询问记忆清单时由 AgentScope 读取当前账号已确认、未过期且本轮可见的内容，不将清单另存到聊天历史。普通对话如返回 `preferenceStatus=pending`，点击回复下的「查看记忆」或模式下的「管理记忆」即可核对并确认。原 Java `/chat/memory` 保留给旧客户端，两个接口共享已确认画像，短期对话历史独立。

整栈 Docker Compose 默认开启持久化向量索引读写（`MEMORY_INDEX_WRITE`、`MEMORY_INDEX_READ`）和多 Agent 记忆作用域（`MEMORY_SCOPES_ENABLED`）。API 和 worker 使用相同设置，召回仍受可见范围约束。自动提取只生成待确认候选。启用前需确认数据外发授权和预算，默认 LiteLLM 的 `memory-embedding` 使用百炼 text-embedding-v4，符合条件的记忆正文及检索问题会用于向量化。Qdrant 集合名以 `agent_memory_v2_` 开头。索引不完整或重排失败时回退到 Java 排序。

如需停用语义检索，将索引读写均设为 false 并显式清空 `MEMORY_QDRANT_URL`。停用记忆对话前也需关闭索引读写。清空 `MEMORY_PROFILE_URL` 前还需关闭 `MEMORY_AUTO_EXTRACT_ENABLED` 和 `MEMORY_SCOPES_ENABLED`。停止写入不会删除已存向量，须先处理遗忘队列。

AgentScope 的独立 `POST /agent/chat` 可通过 `MEMORY_PROFILE_URL` 指向本服务的内部基地址。
需启用 JDBC 画像，并在两个服务间使用同一套内部 JWT 校验配置。以下接口不通过 edge 对外开放，必须同时具备 `agent` 和 `chat` scope。租户和用户从认证上下文取得。

- `GET /internal/agent-memory` 返回 tenantId、userId、enabled、generation 和 facts。同一快照只返回已确认且未过期的记忆文本，沿用 recall-limit，最多 50 条。停用后 facts 为空。
- `POST /internal/agent-memory` 接收 `{"chatId":"demo","generation":0,"text":"喜欢茶"}`。generation 取自本轮生成前的快照。返回 `{"pending":true}` 表示进入待审列表，用户仍须在 `/memory/governance` 确认。重复、容量不足、停用或代次失效时返回 false。
- 未配置治理存储时返回 503。回退时先清空 AgentScope 的画像地址。无需迁移数据库，已有画像和审计继续保留。清空某次对话与删除长期偏好分别操作。

### 固定、重排和替换

- 确认且未过期的记忆按固定优先、同组新记录优先选取。`GET /internal/agent-memory/pool` 仅供内部 AgentScope 重排使用。它按优先级从高到低返回最多 50 条可见 facts、前缀固定数量 pinnedCount 和最终上限 recallLimit，身份及代次与原召回接口一致。停用时返回空集合。
- 用户偏好候选按规范化全文去重。包含关系可能表达相反的偏好，需由用户选择替换。在聊天工具的「长期用户画像 → 管理记忆」中可按状态、文本或来源会话查找。选中候选的「替换旧记忆」后核对原文，再确认。
- 替换沿用 `POST /memory/governance/{候选记录号}/decision`，请求示例为 `{"action":"REPLACE","expectedVersion":0,"targetId":12,"targetVersion":3}`。当前用户的候选和旧记录必须同时匹配版本和状态，否则返回 409 或 404。旧记录被逻辑删除，新候选生效，固定状态和有效期不继承，旧代次的在途写入失效。两条记录的审计与变更同事务提交。
- 无需数据库迁移。回退先关闭 AgentScope 重排并回退前端，再切回旧服务。已确认的替换不会自动撤销。
