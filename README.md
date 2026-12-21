<p align="center"><a href="docs/assets/logo.svg"><img src="docs/assets/banner.svg" width="100%" alt="LangChain4j Platform — Enterprise AI &amp; Multi-Agent Platform"></a></p>

<p align="center"><strong>面向 Java 团队的多租户 AI 应用平台，连接知识检索、智能体和业务审批。</strong></p>
<p align="center">
  <img alt="Java 21" src="https://img.shields.io/badge/Java-21-d97706">
  <img alt="Spring Boot 4.0.10" src="https://img.shields.io/badge/Spring_Boot-4.0.10-398239">
  <img alt="LangChain4j 1.16.3" src="https://img.shields.io/badge/LangChain4j-1.16.3-2463ae">
</p>
<p align="center">
  <a href="#快速开始">快速开始</a> · <a href="#检索示例">检索示例</a> · <a href="#核心能力">核心能力</a> · <a href="#系统架构">系统架构</a> · <a href="#开发文档">开发文档</a>
</p>
<p align="center"><strong>简体中文</strong> · <a href="README_EN.md">English</a></p>

**“这笔订单符合退款条件吗？”** 客服助手可以检索退款政策，按订单号查询当前租户的订单，再把条款和订单状态放在一起解释。默认工具只能读取数据。要发起退款，还需启用对应工具、获得绑定具体参数的确认并提供幂等键，审批交给业务流程。

[Nexus 推理接入、检索对照与回退](docs/平台工程/nexus-integration.md)

## 门户实览

| 开发者中心 | 知识检索与来源 |
| :---: | :---: |
| [![开发者中心](docs/assets/screenshots/overview.png)](docs/assets/screenshots/overview.png) | [![知识检索与来源](docs/assets/screenshots/rag.png)](docs/assets/screenshots/rag.png) |

<details>
<summary>查看对话、编排、数据分析和任务中心</summary>

| 对话草稿 | 多智能体 DAG 编排 |
| :---: | :---: |
| [![对话草稿](docs/assets/screenshots/chat.png)](docs/assets/screenshots/chat.png) | [![多智能体 DAG 编排](docs/assets/screenshots/agent.png)](docs/assets/screenshots/agent.png) |

| ChatBI 表结构 | 异步任务中心 |
| :---: | :---: |
| [![ChatBI 表结构](docs/assets/screenshots/analytics.png)](docs/assets/screenshots/analytics.png) | [![异步任务中心](docs/assets/screenshots/tasks.png)](docs/assets/screenshots/tasks.png) |

</details>

开发者中心展示本地静态目录。检索截图来自隔离环境中上传的虚构退款政策，使用哈希向量。对话与 DAG 为提交前草稿。

## 快速开始

[预览界面](#预览开发者中心) · [运行整栈](#运行完整平台) · [只开发 Java 模块](#本地开发)

### 预览开发者中心

只需 Git、Node.js 22 或 24、npm 和 Bash。以下命令仅在本机预览静态目录，关闭登录守卫和在线发现。请勿用于部署或输入凭据。

```bash
git clone https://github.com/lirji/langchain4j-platform.git
cd langchain4j-platform/capability-showcase-frontend
npm ci --no-audit --no-fund
VITE_AUTH_MODE=apikey VITE_REQUIRE_LOGIN=false VITE_LIVE_DISCOVERY=false \
  npm run dev -- --host 127.0.0.1 --port 5178 --strictPort
```

打开[开发者中心](http://127.0.0.1:5178/developer)，按 `/` 搜索 `rag.query`，选择“知识检索”查看查询表单。执行请求需要网关和授权。按 Ctrl+C 停止。

### 运行完整平台

需要 Git、Bash、JDK 21、Maven、Python 3、curl、Docker 和 Compose v2。使用独立开发环境，启动脚本会构建镜像、运行数据库迁移并移除同一 Compose 项目的孤立容器。

从三个仓库的父目录开始。已完成预览可跳过第一条克隆命令。

**1. 准备三个同级目录。** IAM SDK 尚未发布到公共 Maven 仓库。保留完整 Git 历史，脚本按锁定提交安装 SDK、校验 Agent 契约。

```bash
git clone https://github.com/lirji/langchain4j-platform.git
git clone https://github.com/lirji/platform-agentscope.git agentscope-platform
git clone https://github.com/lirji/auth-platform.git
cd langchain4j-platform
bash deploy/install-auth-sdk.sh
bash deploy/sync-agent-contracts.sh
cp -n deploy/.env.example deploy/.env
```

**2. 配置登录与模型。** 先阅读[本地运行手册](docs/参考/platform-guide.md#本地运行)和[环境模板](deploy/.env.example)，凭据留在仓库外。

- **身份** · 默认 `EDGE_CASDOOR_ENABLED=true`、`EDGE_CASDOOR_MODE=only`。准备外部 [Casdoor](deploy/README-multitenant-login.md) 组织、应用、回调及 JWKS。确保 `SHOWCASE_CASDOOR_TENANTS` 包含登录组织，`CASDOOR_JWKS` 可从网关容器访问。业务请求需要有效的 Bearer Token。
- **模型** · 默认聊天从环境读取 `DEEPSEEK_API_KEY`。在 `deploy/.env` 设置 `BAILIAN_CREDENTIAL_CSV` 指向本地百炼凭据文件，供向量化、重排与视觉使用。不使用语音时，在启动前执行 `export VOICE_ENABLED=false`。真实请求可能计费。

**3. 启动并检查。** [标准脚本](deploy/start-all.sh)包含 MySQL、Redis、Qdrant、Elasticsearch 等基础设施。已有共享环境请先按 [dev-infra 指南](deploy/dev-infra/README.md)初始化，再使用 `--dev-infra`。

```bash
bash deploy/start-all.sh
curl -fsS http://localhost:18085/health
curl -s -o /dev/null -w '%{http_code}\n' -X POST http://localhost:18080/chat \
  -H 'Content-Type: application/json' -d '{}'
```

AgentScope 健康检查应成功，网关未认证请求应返回 **401**。以脚本实际输出端口为准，直接使用基础 Compose 的网关默认端口为 8080。

## 检索示例

用有上传和检索权限的账号登录[工作台](http://localhost:8093)，在[知识库](capability-showcase-frontend/README.md#知识库文档入库与来源核对)上传一份包含 `Refunds require a receipt.` 的文本文件。HTTP 202 表示已受理。等任务变为 **READY** 后，在同一租户下查询。将有效的 Casdoor 访问令牌通过本地环境变量 `ACCESS_TOKEN` 提供。

```bash
curl -fsS "http://localhost:${EDGE_HOST_PORT:-18080}/rag/query" \
  -H "Authorization: Bearer ${ACCESS_TOKEN:?Set ACCESS_TOKEN}" \
  -H 'Content-Type: application/json' \
  -d '{"query":"Refunds require a receipt.","topK":3}'
```

检查[响应](platform-protocol/src/main/java/com/lrj/platform/protocol/knowledge/KnowledgeQueryReply.java)的 `tenantId`，在 `hits` 中核对 `docId`、`version` 和 `text`。空列表也可能返回 200，请先确认任务状态和文档可见性。

## 核心能力

| 场景 | 工作方式 |
| --- | --- |
| [企业知识库](docs/对话与检索/可靠入库接入.md) | 解析、选择性 OCR、分块与向量化。向量、本地 BM25、Elasticsearch BM25 和 GraphRAG 可参与召回，RRF 融合后重排。 |
| [多智能体](https://github.com/lirji/platform-agentscope) | ReAct 调用工具，Planner 将问题拆为 DAG，独立节点并行，Critic 评审结果并触发重规划。还支持串联、投票、反思。 |
| [长期记忆](docs/对话与检索/memory-guide.md) | 整栈 Docker 默认启用 AgentScope 多轮对话、自动提取与语义重排。用户确认后画像进入召回，可修正、固定、遗忘或停用。 |
| [ChatBI](docs/对话与检索/nl2sql-guide.md) 与 [流程](docs/Agent编排/workflow-guide.md) | Analyst 探表、生成 SQL 并解释结果。Process 汇集订单、知识和流程证据。 |
| [MCP](docs/互操作渠道/mcp-guide.md) 与 [A2A](docs/互操作渠道/a2a-guide.md) | MCP 工具接口、A2A Agent Card、流式消息及推送中继，支持钉钉与飞书事件桥接。 |
| [多模态](docs/多模态语音/vision-guide.md) | 图像描述与图片检索。视觉默认开启。[语音](docs/多模态语音/voice-guide.md)在基础 Compose 中默认关闭，环境模板会开启。 |

## 系统架构

![Java and Python request paths](docs/assets/architecture.svg)

[本仓库](docs/参考/platform-guide.md#系统架构)负责身份、数据、事务与任务状态。[Python 编排仓库](https://github.com/lirji/platform-agentscope)默认接收 `/agent/**`，通过 HTTP 调用 Java 领域服务。Java `agent-service` 保留用于[整服务回滚](docs/Agent编排/agentscope-full-cutover.md)。[LiteLLM](deploy/litellm/config.yaml) 负责聊天路由和故障回退，回退需要本机 Ollama 和 llama3.1。Embedding 和 Rerank 可直连独立端点。

[网关路由](edge-gateway/src/main/resources/application.yml)将 `/rag/ingestions` 和 `/rag/query` 分别发往入库和查询地址。两者默认指向同一知识服务，拆分部署时可独立扩容。

### 工程实践与边界

- **发布知识版本** · 按原始字节去重，新版本提交前旧版本仍可查。本地默认将入库任务和原文保存在内存中。[生产分离部署](deploy/docker-compose.knowledge-split.yml)需配置 JDBC 任务库与 S3 兼容存储，不可混用同步与异步写入协议。
- **恢复任务** · 基础配置为 inline。完成[中央迁移](docs/平台工程/database-migrations.md)并部署[只读 API / worker](deploy/docker-compose.readonly-worker.yml)后，按租约与检查点恢复符合条件的计算节点。工具及其下游重新运行，累计预算不重置。
- **权限控制** · 内部 JWT 传递身份与租户。[文档级 ReBAC](docs/平台工程/rbac-and-public-kb.md) 默认关闭（`RAG_AUTHZ_MODE=disabled`）。MCP 客户端、Browser 和 Code 沙箱需另行配置。
- **质量与交付** · 结合 Trace、SSE、Token 用量与[评测](eval-service/)定位退化，费用估算需价格配置。Shadow 用于对照实验。[供应链流程](docs/平台工程/software-supply-chain.md)涵盖 SBOM、镜像扫描和签名，生产容量及发布需独立验收。

<details>
<summary>整栈升级与模型调用成本</summary>

整栈默认开启 Java和 AgentScope 追踪、Agent V2 接口、渠道内部事件及投递登记。网关灰度分流和渠道外发仍关闭。渠道默认用 JDBC 去重，已有环境升级前请核对 Kafka 偏移与去重记录。需要延后切换时，设 `CHANNEL_EVENTBUS_ENABLED=false`、`CHANNEL_EVENTS_ENABLED=false`、`CHANNEL_DELIVERY_ENABLED=false`，保留原有 `CHANNEL_DEDUP_STORE`。

`/chat/cascade` 的启发式检查通过后会多调用一次模型自评，可用 `CHAT_CASCADE_SELF_RATING=false` 关闭。语音和图片检索由标准启动脚本加载百炼配置后启用。

</details>

## 本地开发

只开发 Java 模块时，先完成[运行完整平台](#运行完整平台)第 1 步的仓库准备和 SDK 安装。用 IntelliJ IDEA 打开根目录的 `pom.xml`，将项目 SDK 和 Maven 导入器设为 JDK 21。在仓库根目录执行以下命令。

```bash
mvn validate                       # 校验所有模块的 POM
mvn -DskipTests package            # 打包所有模块，跳过测试执行
mvn -pl knowledge-service -am test # 测试知识服务及其依赖模块
mvn -Pcontract validate            # 仅校验启用契约测试后的项目配置
```

日常开发可使用默认配置。运行 Java 契约测试或排查 IDEA 源码目录警告，参见[契约测试与 IDEA 导入](CONTRIBUTING.md#契约测试与-idea-导入)。

## 开发文档

| 从哪里开始 | 代码与指南 |
| --- | --- |
| Java 21 · Spring Boot · LangChain4j | [版本](pom.xml) · [网关](edge-gateway/) · [知识](knowledge-service/) · [中央任务](async-task-service/) · [共享协议](platform-protocol/) |
| Python 3.12–3.13 · FastAPI · AgentScope | [依赖](https://github.com/lirji/platform-agentscope/blob/main/pyproject.toml) · [运行诊断](https://github.com/lirji/platform-agentscope/blob/main/docs/dag-diagnostics.md) |
| Vue 3 · TypeScript · Vite | [门户开发](capability-showcase-frontend/README.md) · [依赖](capability-showcase-frontend/package.json) |
| 集成与验证 | [文档索引](docs/README.md) · [API 速查](docs/参考/api-reference.md) · [业务场景](docs/scenarios.md) · [Harness 评审](docs/平台工程/harness-implementation.md) |
| 部署 | [Compose](deploy/docker-compose.yml) · [Helm](deploy/helm/README.md) · [CI](.github/workflows/) |

**只想看实现？** 从[检索链路](docs/对话与检索/rag-guide.md)或 [DAG 调度](https://github.com/lirji/platform-agentscope/blob/main/docs/dag-orchestration.md)开始，无需模型凭据。

## 参与项目

[路线图](ROADMAP.md) · [变更记录](CHANGELOG.md) · [贡献指南](CONTRIBUTING.md) · [提交问题](https://github.com/lirji/langchain4j-platform/issues/new/choose) · [安全报告](SECURITY.md)

感谢 [LangChain4j](https://github.com/langchain4j/langchain4j)、[AgentScope](https://github.com/agentscope-ai/agentscope) 和 [Spring Boot](https://github.com/spring-projects/spring-boot) 社区。

**许可证** · 本仓库尚未声明开源许可证。关联项目的许可证仅适用于相应项目。
