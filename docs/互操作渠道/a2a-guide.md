# A2A 接入指南

本指南面向想把 **langchain4j-platform 当作一个 A2A（Agent-to-Agent）Agent** 来调用的外部客户端 / 其它 Agent。
它由 `interop-service`（:8088）实现，对外只暴露一个「发现 + JSON-RPC」互操作面，内部经
内部 JWT + typed-HTTP 代理到 AgentScope（本地映射端口 :18085）。Java `agent-service`
仅作为显式整服务回滚目标。

> 端口约定：**本地业务调用走 `edge-gateway`（:18080）**，使用有效外部身份；网关校验后
> 换发短时内部 JWT 转发给 `interop-service`。下文旧示例中的 :8080 可按部署映射调整。
> `interop-service` 自身端口 :8088 仅用于服务直连 / 排障，直连时需自带内部 JWT。

---

## 1. 什么是 A2A

A2A 是一套「Agent 之间互相调用」的开放协议，核心是三件事：

1. **发现（Agent Card）**——一份声明「我是谁、在哪调、支持哪些技能、怎么鉴权」的静态元数据，发布在约定路径 `/.well-known/agent-card.json`。
2. **JSON-RPC 2.0 单端点**——所有交互（发消息、查任务、取消任务）都打同一个 URL，靠 `method` 字段区分。
3. **Task（任务）生命周期**——长跑协作被建模成一个有状态的 Task，客户端轮询它的状态直到终态。

平台的落地方式：A2A 只是**对外互操作面**，收到 JSON-RPC 后翻译成 AgentScope 保持兼容的
typed-HTTP 端点（`/agent/run`、`/agent/run/async`、`/agent/tasks/**`）代理调用。内部服务
之间**不走 A2A**，仍用内部 JWT + typed-HTTP。

相关源码：`interop-service/src/main/java/com/lrj/platform/interop/a2a/`（`A2aController`、`A2aService`、`A2aAgentGateway`/`HttpA2aAgentGateway`、`A2aTaskMapper` 等）。

---

## 2. Agent Card 发现

平台并存**两种** agent-card，用途不同，别混用：

| 端点 | 返回类型 | 鉴权 | 用途 |
|---|---|---|---|
| `GET /.well-known/agent-card.json` | 真 A2A Agent Card（`A2aAgentCard`） | **免鉴权** | A2A 生态发现惯例别名，客户端据此决定怎么调 |
| `GET /interop/agent-card` | 平台自有互操作卡（`protocol.interop.AgentCard`） | **需鉴权**（默认 Casdoor Bearer） | 平台自有互操作能力清单（含 MCP surface） |
| `GET /interop/a2a/agent-card` | 同上（兼容别名） | **需鉴权** | 上一条的兼容别名 |

> 注意：只有 `/.well-known/agent-card.json` 免鉴权——它在 edge 的开放路径中精确放行，同时在网关路由表 `interop` 路由的 `Path` 里显式列出。`/interop/**`（含 `/interop/agent-card`）仍需鉴权；默认 Casdoor-only 使用 Bearer。

### 2.1 真 A2A Agent Card

```bash
# 免鉴权，直接 GET
curl -s 'http://localhost:8080/.well-known/agent-card.json'
```

返回结构（字段以 `A2aAgentCard` record 为准）：

```json
{
  "name": "langchain4j-platform",
  "description": "Platform agent exposed over the A2A protocol: sync chat and async deep-research tasks, proxied to agent-service.",
  "url": "http://localhost:8080/interop/a2a",
  "version": "0.1.0",
  "protocolVersion": "0.2.0",
  "capabilities": { "streaming": true, "pushNotifications": true, "stateTransitionHistory": false },
  "defaultInputModes": ["text/plain"],
  "defaultOutputModes": ["text/plain"],
  "skills": [
    {
      "id": "chat",
      "name": "Chat",
      "description": "Single-turn / multi-turn agent run with tools and citation.",
      "tags": ["chat", "agent", "qa"],
      "examples": ["用三句话介绍 LangChain4j"],
      "inputModes": ["text/plain"],
      "outputModes": ["text/plain"]
    },
    {
      "id": "deep-research",
      "name": "Deep research",
      "description": "Long-running deep agent run. Returned as an async A2A Task; poll via tasks/get.",
      "tags": ["research", "async", "deep-agent"],
      "examples": ["对比 PGVector / Milvus / Qdrant 三个向量库"],
      "inputModes": ["text/plain"],
      "outputModes": ["text/plain"]
    }
  ],
  "securitySchemes": {
    "bearerAuth": { "type": "http", "scheme": "bearer", "bearerFormat": "JWT", "description": "Casdoor OIDC access token presented as Authorization: Bearer." }
  },
  "security": [ { "bearerAuth": [] } ]
}
```

要点：

- `url` 指向 JSON-RPC 单端点（由 `app.interop.a2a.base-url` + `/interop/a2a` 拼成，默认 `http://localhost:8080/interop/a2a`）。
- `capabilities`：`streaming=true`（支持 `message/stream` 真 SSE）、`pushNotifications=true`（支持 A2A 信封 push 中继）、`stateTransitionHistory=false`（不保留状态历史）。
- `securitySchemes` 随 `INTEROP_A2A_AUTH_MODE` 生成：默认 `only` 声明 Bearer；`dual` 声明 Bearer/API key 二选一；`legacy` 只声明 API key。
- `skills` 是**硬编码的两个**（`chat` / `deep-research`），与下面 live discovery（那影响的是 MCP 工具目录，不是这里的 skills）无关。

卡片元数据可配（`InteropProperties.A2a`，`application.yml` 的 `app.interop.a2a.*`）：

| 属性 | 环境变量 | 默认值 |
|---|---|---|
| `app.interop.a2a.agent-name` | `INTEROP_A2A_AGENT_NAME` | `langchain4j-platform` |
| `app.interop.a2a.base-url` | `INTEROP_A2A_BASE_URL` | `http://localhost:8080` |
| `app.interop.a2a.version` | `INTEROP_A2A_VERSION` | `0.1.0` |
| `app.interop.a2a.auth-mode` | `INTEROP_A2A_AUTH_MODE` | `only` |

> `agentDescription` 只有代码默认值，`application.yml` 未绑定环境变量（如需改需在配置中扩展）。

### 2.2 平台自有互操作卡

```bash
curl -s 'http://localhost:8080/interop/agent-card' -H "Authorization: Bearer $ACCESS_TOKEN"
```

返回 `protocol.interop.AgentCard`：`name` / `description` / `version`（`0.1.0`）/ `capabilities`（字符串列表，含 `a2a.agent-card`、`mcp.tools.list`、`mcp.tools.call` + 当前 MCP 工具名）/ `endpoints`（各 interop 端点路径映射）。这张卡服务于平台自有的 MCP surface（`/interop/mcp/**`），与真 A2A 发现是两条线。

---

## 3. JSON-RPC 单端点 `/interop/a2a`

所有 A2A 交互都 `POST` 到这一个端点（**需鉴权**）。请求是 JSON-RPC 2.0 信封，`method` 决定行为。

支持的方法（`A2aService.dispatch`）：

| method | 语义 | 代理到 agent-service |
|---|---|---|
| `message/send` | 发一条消息，触发一次 agent 运行 | `chat` skill → `POST /agent/run`（同步）；`deep-research` skill → `POST /agent/run/async`（异步 Task） |
| `message/stream` | 发一条消息并**真 SSE 流式**返回过程事件 | `chat` skill → 代理 conversation `/chat/stream`（token 级 artifact 流）；`deep-research` skill → 起异步任务 + 代理 agent `/agent/tasks/{id}/stream`（任务级状态流） |
| `tasks/get` | 按 id 轮询任务状态 | `GET /agent/tasks/{id}` |
| `tasks/cancel` | 取消未终态任务 | `DELETE /agent/tasks/{id}` |
| `tasks/pushNotificationConfig/set` \| `/get` | 为某 task 登记 / 查询 push 回调配置 | interop 侧存储（`A2aPushNotificationStore`） |

> `message/stream` 返回 `text/event-stream`（每帧是包着 A2A 事件的 JSON-RPC response）；其余方法返回 `application/json`。未列出的 method 返回 `-32601 Method not found`。

### 3.1 请求信封

```json
{
  "jsonrpc": "2.0",
  "id": "<string | number | null，原样回带>",
  "method": "message/send",
  "params": { ... }
}
```

`A2aController` 解析规则：

- `method` 缺失或非字符串 → `-32600 Invalid Request`。
- `id` 支持 string / number / null，响应原样回带且保持类型。

### 3.2 响应信封

```json
{ "jsonrpc": "2.0", "id": "...", "result": { ... } }   // 成功
{ "jsonrpc": "2.0", "id": "...", "error": { "code": -32001, "message": "...", "data": null } }  // 失败
```

`result` 与 `error` 互斥。错误码（`JsonRpcError`）：

| code | 含义 |
|---|---|
| `-32700` | Parse error |
| `-32600` | Invalid Request（`method` 缺失/非字符串） |
| `-32601` | Method not found |
| `-32602` | Invalid params（如 message 无文本、`tasks/*` 缺 `id`） |
| `-32603` | Internal error（下游 agent-service 调用失败等） |
| `-32001` | Task not found（A2A 扩展） |
| `-32002` | Task not cancelable（已终态 / 取消失败，A2A 扩展） |
| `-32003` | Push notification not supported（A2A 扩展） |

---

## 4. `message/send`

### 4.1 params 结构（`MessageSendParams`）

```json
{
  "message": {
    "role": "user",
    "parts": [ { "kind": "text", "text": "你的问题" } ],
    "messageId": "可选",
    "taskId": "可选",
    "contextId": "可选",
    "metadata": { "skill": "chat | deep-research" }
  },
  "configuration": {
    "pushNotificationConfig": { "url": "https://your/webhook", "token": "可选", "id": "可选" },
    "blocking": true,
    "acceptedOutputModes": ["text/plain"]
  },
  "metadata": {}
}
```

关键点（以 `A2aMessage` / `A2aService` 源码为准）：

- **文本来源**：`message.parts` 里所有 `kind == "text"` 的 `text` 拼接。本实现只支持 `text` part（`Part.kind` 判别字段）。文本为空 → `-32602 Invalid params`。
- **skill 选择**：`message.metadata.skill` 决定走哪个技能——`"deep-research"` 走异步 Task，其它（含缺省）都按 `chat` 同步处理。
- **push 回调**：`configuration.pushNotificationConfig`（`url` / `token` / `id`）仅 `deep-research` 路径用得上。**不再原样透传客户端 URL**：interop 把 agent 任务的 webhook 指向自己的 `/interop/a2a/push-callback`，任务终态时由 `A2aPushForwarder` 拉取任务、组成 **A2A Task 信封**回推你的 `url`，带 `X-A2A-Notification-Token`（回带你的 `token`）与强制的统一 v1 HMAC 信封。详见 §5.4。
- 其余字段（`blocking`、`acceptedOutputModes`、外层 `metadata`、`token`/`id` 等）当前被忽略。

### 4.2 chat（同步）

`chat` skill 同步代理到 `POST /agent/run`，把 `AgentRunReply.finalAnswer` 包成一条 **agent Message** 直接返回（不是 Task）。`contextId` 取入参，缺省则生成 UUID。

请求：

```bash
curl -s -X POST 'http://localhost:8080/interop/a2a' \
  -H 'X-Api-Key: dev-key-acme' \
  -H 'Content-Type: application/json' \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "message/send",
    "params": {
      "message": {
        "role": "user",
        "parts": [ { "kind": "text", "text": "用三句话介绍 LangChain4j" } ],
        "metadata": { "skill": "chat" }
      }
    }
  }'
```

响应（`result` 是一条 `A2aMessage`，`kind == "message"`）：

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": {
    "role": "agent",
    "parts": [ { "kind": "text", "text": "……最终回答……" } ],
    "messageId": "<uuid>",
    "contextId": "<uuid 或入参>",
    "kind": "message"
  }
}
```

### 4.3 deep-research（异步 Task）

`deep-research` skill 代理到 `POST /agent/run/async`，返回一个 **A2A Task**（`kind == "task"`，初始状态通常 `submitted` / `working`），随后用 `tasks/get` 轮询。

```bash
curl -s -X POST 'http://localhost:8080/interop/a2a' \
  -H 'X-Api-Key: dev-key-acme' \
  -H 'Content-Type: application/json' \
  -d '{
    "jsonrpc": "2.0",
    "id": "req-2",
    "method": "message/send",
    "params": {
      "message": {
        "role": "user",
        "parts": [ { "kind": "text", "text": "对比 PGVector / Milvus / Qdrant 三个向量库" } ],
        "metadata": { "skill": "deep-research" }
      },
      "configuration": {
        "pushNotificationConfig": { "url": "https://example.com/a2a/callback" }
      }
    }
  }'
```

响应（`result` 是 `A2aTask`）：

```json
{
  "jsonrpc": "2.0",
  "id": "req-2",
  "result": {
    "id": "<taskId>",
    "contextId": "<入参 contextId；缺省为服务端 UUID>",
    "status": { "state": "submitted", "timestamp": "2026-07-07T..." },
    "kind": "task"
  }
}
```

### 4.4 `message/stream`（真 SSE 流式）

同一 `/interop/a2a` 端点，`method` 换成 `message/stream`，响应变为 `text/event-stream`。每个 SSE 帧体是一个 **JSON-RPC response**，`result` 里是 A2A 流式事件：

- `status-update`（`kind=status-update`）：任务状态变化，`final=true` 标记最后一帧。
- `artifact-update`（`kind=artifact-update`）：产出增量。`append=true` 表示追加到同一 `artifactId`（chat skill 逐 token）。

两个 skill 的流式来源不同：

- **chat**：代理 conversation `/chat/stream`，**token 级** artifact 流——`WORKING` → 逐 token `artifact-update(append=true)` → `COMPLETED(final=true)`。
- **deep-research**：起异步任务后代理 agent `/agent/tasks/{id}/stream`，**任务级**状态流——`SUBMITTED` → `WORKING` → 终态 `artifact-update` + `COMPLETED/FAILED(final=true)`。

```bash
curl -N -X POST 'http://localhost:8080/interop/a2a' \
  -H 'X-Api-Key: dev-key-acme' \
  -H 'Content-Type: application/json' \
  -d '{
    "jsonrpc": "2.0",
    "id": "s-1",
    "method": "message/stream",
    "params": { "message": {
      "role": "user",
      "parts": [ { "kind": "text", "text": "用三句话介绍 LangChain4j" } ],
      "metadata": { "skill": "chat" }
    } }
  }'
```

流式帧示意（每行一个 `data:`）：

```
data: {"jsonrpc":"2.0","id":"s-1","result":{"taskId":"<id>","contextId":"<id>","status":{"state":"working","timestamp":"..."},"final":false,"kind":"status-update"}}
data: {"jsonrpc":"2.0","id":"s-1","result":{"taskId":"<id>","contextId":"<id>","artifact":{"artifactId":"<aid>","name":"answer","parts":[{"kind":"text","text":"Lang"}]},"append":true,"lastChunk":false,"kind":"artifact-update"}}
...
data: {"jsonrpc":"2.0","id":"s-1","result":{"taskId":"<id>","contextId":"<id>","status":{"state":"completed","timestamp":"..."},"final":true,"kind":"status-update"}}
```

> 客户端断开后，chat 流会关闭 interop→conversation 的活动 HTTP 响应；deep-research 流除关闭
> interop→agent SSE 外，还会调用任务取消 API。conversation 会停止向已关闭连接写出，但
> langchain4j 当前没有 provider 级取消句柄，已发出的模型调用只能等完成或超时。SSE 读超时由
> `INTEROP_STREAM_READ_TIMEOUT`（默认 120s）控制。

---

## 5. Task 生命周期与状态

### 5.1 A2A 状态与 agent 状态映射

A2A `TaskState`（wire value 用连字符形式）与 `agent-service` 内部状态的映射（`A2aTaskMapper`）：

| agent 状态 | A2A `state` |
|---|---|
| `PENDING` | `submitted` |
| `RUNNING` | `working` |
| `SUCCEEDED` | `completed` |
| `FAILED` | `failed` |
| `CANCELLED` | `canceled` |
| 其它 / null | `unknown` |

`TaskState` 全集：`submitted` / `working` / `input-required` / `completed` / `canceled` / `failed` / `unknown`。

**终态**（`A2aService.isTerminal`，判定是否可取消时用 agent 侧字符串）：`SUCCEEDED` / `FAILED` / `CANCELLED`。

`A2aTask` → status 组装规则：

- `timestamp` 取 agent 的 `updatedAt` → `createdAt` → 当前时间（首个非空）。
- 任务 `SUCCEEDED`：把结果（`AgentRunReply.finalAnswer`，或结果 `toString` 兜底）摊成一个文本 **artifact**（`name = "answer"`）挂到 `artifacts`。
- 任务 `FAILED`：`status.message` 只返回稳定的 `agent task failed`，不透传任务/provider 错误文本。
- `contextId` 取原始 A2A message，并以 `a2a-task-context.v1` 记录按 tenant/task 持久化；
  `message/send`、research stream、`tasks/get`、`tasks/cancel` 与 push 信封始终返回同一 context。
  仅迁移前创建、没有 context 记录的旧任务兼容回退为 `taskId`。

### 5.2 `tasks/get`

params：`{ "id": "<taskId>" }`（`historyLength` / `metadata` 被忽略）；缺 `id` → `-32602`；任务不存在 → `-32001`。

```bash
curl -s -X POST 'http://localhost:8080/interop/a2a' \
  -H 'X-Api-Key: dev-key-acme' \
  -H 'Content-Type: application/json' \
  -d '{ "jsonrpc": "2.0", "id": 3, "method": "tasks/get", "params": { "id": "<taskId>" } }'
```

终态成功响应示例：

```json
{
  "jsonrpc": "2.0",
  "id": 3,
  "result": {
    "id": "<taskId>",
    "contextId": "<taskId>",
    "status": { "state": "completed", "timestamp": "2026-07-07T..." },
    "artifacts": [
      { "artifactId": "<uuid>", "name": "answer", "parts": [ { "kind": "text", "text": "……" } ] }
    ],
    "kind": "task"
  }
}
```

### 5.3 `tasks/cancel`

params 同 `tasks/get`（只需 `id`）。行为：

- 任务不存在 → `-32001 Task not found`。
- 任务已终态（`SUCCEEDED`/`FAILED`/`CANCELLED`）→ `-32002 Task is already in a terminal state`。
- 下游取消失败 → `-32002 Task could not be canceled`。
- 成功 → 返回取消后重查的 `A2aTask`（state 通常 `canceled`）。

```bash
curl -s -X POST 'http://localhost:8080/interop/a2a' \
  -H 'X-Api-Key: dev-key-acme' \
  -H 'Content-Type: application/json' \
  -d '{ "jsonrpc": "2.0", "id": 4, "method": "tasks/cancel", "params": { "id": "<taskId>" } }'
```

### 5.4 push 通知（A2A 信封中继）

`deep-research` 任务终态时，若登记过 `pushNotificationConfig`，interop 会把结果**主动回推**你的 `url`。链路：

1. `message/send`（research）时 interop 把 agent 任务的 webhook 设成自己的 `/interop/a2a/push-callback`（内网直连，不经 edge-gateway），并按 `(tenantId, taskId)` 记下你的 push 配置；也可在 send 之后用 `tasks/pushNotificationConfig/set` 补登记。
2. 任务终态 → agent 回调 interop → `A2aPushForwarder` 拉取任务、映射成 **A2A Task 信封**（`kind=task` + `artifacts`）POST 到你的 `url`。
3. 请求头：`X-A2A-Notification-Token`（回带你 config 里的 `token`）、`X-Webhook-Event: a2a.task.finished`、`X-Webhook-Delivery`、`X-Webhook-Timestamp`、`X-Webhook-Signature: v1=...`。签名绑定 timestamp、delivery、event 与原始 body；接收方须校验时间窗并按 delivery 去重。
4. URL 必须命中预登记的 HTTPS origin，注册与每次投递都会重做 DNS/SSRF 校验；3xx 不跟随也不重试，普通 4xx 不重试，5xx/网络错误按 `push-max-retries`（默认 2）线性退避。

> 本地默认内存；生产设置 `INTEROP_STATE_STORE=redis`，Compose/Helm 默认 2 副本共享 Redis。
> push token 只以 AES-256-GCM 密文落库，`INTEROP_A2A_PUSH_ENCRYPTION_KEY` 必须是独立
> 32-byte base64 key，不得复用 `INTEROP_A2A_PUSH_HMAC_SECRET`。`set` 会先用 owner-scoped
> `tasks/get` 验证任务存在，不能为任意 taskId 植入回调。投递成功只清除 push 配置，保留 context。
> 完整协议见 [Webhook / Callback 安全接入](../平台工程/webhook-security.md)。

---

## 6. Live capability discovery（MCP 工具目录）

live discovery 影响的是 **MCP 工具目录**（`/interop/mcp/tools`、平台自有 agent-card 的 `capabilities` 列表），**不影响** `/.well-known/agent-card.json` 的两个 A2A skills（那是硬编码）。

机制（`InteropToolRegistry` + `AgentCapabilityClient`）：

- 默认**开启**（`app.interop.discovery-enabled=true`）：懒加载 + TTL 缓存，从 AgentScope
  `GET /agent/capabilities/registry` 拉取 `agent-capability-registry.v1`。只有 schema、64 位
  SHA-256 revision、非空且无重名 descriptor 全部通过才更新缓存；生产 LKG 持久化到 Redis，
  因而进程重启且 AgentScope 暂不可达时仍可恢复。
- 本地命中不访问 Redis。过期或重启后先检查 Redis 的内容指纹与剩余有效期。只有两者同时有效才直接复用，不能通过重启延长有效期。旧格式快照没有有效期证明，会尝试在线刷新。
- 同实例串行刷新并复查缓存。多实例可以同时发起发现，较慢实例发布冲突时改读已发布的目录。正常情况下更新在本地 TTL 到期后的首次读取生效。刷新失败时继续使用最近一次有效目录，至多退避一秒再试。故障期间旧目录可以超过 TTL，不能将工具目录用作授权依据。
- 置 `false` 关闭：只暴露 interop 本地 `platform.ping`，不复制 Java 静态 Agent 工具目录。

内建工具 `platform.ping` 恒在；AgentScope 工具示例包括 `platform.agent.run`、`platform.agent.run_async`、`platform.agent.dag.plan_run`、`platform.agent.dag.plan_run_async`。

配置（`InteropProperties`，`app.interop.*`）：

| 属性 | 环境变量 | 默认值 | 说明 |
|---|---|---|---|
| `app.interop.discovery-enabled` | `INTEROP_DISCOVERY_ENABLED` | `true` | live discovery 总开关（**默认开**） |
| `app.interop.agent-pool-size` | `INTEROP_AGENT_POOL_SIZE` | `16` | 单个 interop 实例到 AgentScope 的总连接数及每路由上限，至少 1 |
| `app.interop.agent-pool-acquire-timeout` | `INTEROP_AGENT_POOL_ACQUIRE_TIMEOUT` | `1s` | 等待空闲连接的上限，至少 1ms，受父请求剩余时间约束。连接与读取超时独立计时 |
| `app.interop.capability-ttl` | `INTEROP_CAPABILITY_TTL` | `60s` | discovery 缓存 TTL，过期触发懒刷新 |
| `app.interop.state-store` | `INTEROP_STATE_STORE` | `memory` | 本地 memory；生产必须为 redis |
| `app.interop.state-namespace` | `INTEROP_STATE_NAMESPACE` | `platform:interop:a2a` | A2A context Redis namespace |
| `app.interop.capability-registry-key` | `INTEROP_CAPABILITY_REGISTRY_KEY` | `platform:interop:capability-registry:v1` | capability LKG Redis key |
| `app.interop.agent-base-url` | `AGENT_BASE_URL` | `http://localhost:18085` | 代理到的 AgentScope 基址 |
| `app.interop.conversation-base-url` | `CONVERSATION_BASE_URL` | `http://localhost:8081` | `message/stream`（chat）代理的 conversation 基址 |
| `app.interop.connect-timeout` | `INTEROP_CONNECT_TIMEOUT` | `1s` | 出站连接超时 |
| `app.interop.read-timeout` | `INTEROP_READ_TIMEOUT` | `30s` | 出站读超时 |
| `app.interop.stream-read-timeout` | `INTEROP_STREAM_READ_TIMEOUT` | `120s` | `message/stream` 代理 SSE 的读超时 |
| `app.interop.a2a.push-callback-base-url` | `INTEROP_A2A_PUSH_CALLBACK_BASE_URL` | `http://localhost:8088` | push 中继回调基址（agent 任务 webhook 回到 interop 自己） |
| `app.interop.a2a.push-hmac-secret` | `INTEROP_A2A_PUSH_HMAC_SECRET` | 强开发占位值 | push 回推客户端的 v1 HMAC 密钥；至少 32 字节，否则启动失败 |
| `app.interop.a2a.push-encryption-key` | `INTEROP_A2A_PUSH_ENCRYPTION_KEY` | 空 | Redis 模式必填；独立 base64 AES-256 key |
| `spring.data.redis.url` | `SPRING_DATA_REDIS_URL` | `redis://localhost:6379/0` | 共享 A2A context 与 capability LKG |

> 旧 `GET /agent/capabilities` 仍保留原四项 JSON 供旧消费者；interop 只消费新 registry。

---

## 7. 鉴权与租户透传

调用链的身份传播：

```
外部客户端 ──Casdoor Bearer──▶ edge-gateway(:8080)
                              │ 校验 access token → 换发短时内部 JWT(X-Internal-Token)
                              ▼
                        interop-service(:8088)
                              │ interopAgentRestTemplate 挂 OutboundTenantForwarder + OutboundTraceForwarder
                              │ （内部 JWT + traceId 透传）
                              ▼
                        agent-service(:8085)  /agent/run · /agent/run/async · /agent/tasks/**
```

- 整栈默认是 Casdoor-only，对外凭证为 `Authorization: Bearer <access-token>`；只有 edge 运行 `dual`/legacy 模式时才接受 `X-Api-Key`。A2A card 与该模式同步。
- 唯一免鉴权路径：`GET /.well-known/agent-card.json`（纯静态元数据，无租户上下文亦可返回）。`POST /interop/a2a` 及其余 `/interop/**` 都需鉴权。
- 内部 JWT 承载的租户身份，经 `interopAgentRestTemplate`（`InteropConfig`，装了 `OutboundTenantForwarder`/`OutboundTraceForwarder`）透传给 agent-service，在下游还原进 `TenantContext`——A2A 任务因此天然按租户隔离。
- 服务直连 `interop-service`（:8088）时没有 edge-gateway 换发 JWT，需自行携带合法内部 JWT，一般仅用于排障。

---

## 8. 相关端点速查

| 端点 | 方法 | 鉴权 | 说明 |
|---|---|---|---|
| `/.well-known/agent-card.json` | GET | 免鉴权 | 真 A2A Agent Card 发现 |
| `/interop/agent-card` | GET | 需鉴权 | 平台自有互操作卡 |
| `/interop/a2a/agent-card` | GET | 需鉴权 | 平台自有互操作卡（别名） |
| `/interop/a2a` | POST | 需鉴权 | A2A JSON-RPC 单端点（`message/send`、`message/stream`、`tasks/get`、`tasks/cancel`、`tasks/pushNotificationConfig/set\|get`） |
| `/interop/a2a/push-callback` | POST | 内网直连 | A2A push 中继回调（agent 任务终态 webhook 回到 interop，非对外） |
| `/interop/mcp/tools` | GET | 需鉴权 | MCP 工具目录（受 live discovery 影响） |
| `/interop/mcp/tools/{toolName}` | GET | 需鉴权 | 单个 MCP 工具 descriptor |
| `/interop/mcp/call` | POST | 需鉴权 | 调用 MCP 工具 |

> 全部经 `edge-gateway`（:8080）访问；`interop-service` 直连端口为 :8088。

## 生产配置

对外暴露前，把 agent-card 元数据配成真实值（`interop-service` 环境变量）：

| 环境变量 | 作用 | 默认 |
|---|---|---|
| `INTEROP_A2A_AGENT_NAME` | agent-card `name` | `langchain4j-platform` |
| `INTEROP_A2A_AGENT_DESCRIPTION` | agent-card `description` | 见默认 |
| `INTEROP_A2A_BASE_URL` | agent-card `url` 前缀（对外可达的 A2A 端点基址） | `http://localhost:8080` |
| `INTEROP_A2A_VERSION` | agent-card `version` | `0.1.0` |
| `INTEROP_A2A_AUTH_MODE` | agent-card 安全声明：`only`/`dual`/`legacy` | `only` |
| `INTEROP_DISCOVERY_ENABLED` | live capability discovery（从 agent-service 动态拉能力） | `true` |
| `INTEROP_STATE_STORE` | A2A context/capability LKG store；生产为 `redis` | `memory` |
| `SPRING_DATA_REDIS_URL` | interop Redis URL | `redis://localhost:6379/0` |
| `INTEROP_A2A_PUSH_ENCRYPTION_KEY` | push token AES-256-GCM base64 key | Redis 模式必填 |
| `AGENT_BASE_URL` | interop→agent 内网地址 | `http://localhost:8085` |

鉴权：`/.well-known/agent-card.json` **免鉴权对外**（A2A 发现惯例，已在 edge-gateway 白名单）；`/interop/a2a` JSON-RPC 端点需 agent-card 声明的凭据。默认 Casdoor-only 使用 Bearer；`dual` 灰度模式可兼容专用 API key。

## 冒烟验证

栈起好后一键验证「发现 → chat → deep-research task 轮询」：

```bash
BASE_URL=http://localhost:8080 API_KEY=dev-key-acme bash deploy/smoke-a2a.sh
```

脚本依次：① 免鉴权拉 `/.well-known/agent-card.json` 并打印 name/version/skills；② `message/send`（chat skill）拿同步回复；③ `message/send`（`metadata.skill=deep-research`）拿 A2A Task → `tasks/get` 轮询到 `completed`。
