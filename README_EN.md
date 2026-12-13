<p align="center"><a href="docs/assets/logo.svg"><img src="docs/assets/banner.svg" width="100%" alt="LangChain4j Platform — Enterprise AI &amp; Multi-Agent Platform"></a></p>

<p align="center"><strong>Build AI applications that connect enterprise knowledge, workflows and multi-agent teams.</strong></p>
<p align="center">
  <img alt="Java 21" src="https://img.shields.io/badge/Java-21-d97706">
  <img alt="Spring Boot 4.0.10" src="https://img.shields.io/badge/Spring_Boot-4.0.10-398239">
  <img alt="LangChain4j 1.16.3" src="https://img.shields.io/badge/LangChain4j-1.16.3-2463ae">
  <img alt="AgentScope 2.0.5" src="https://img.shields.io/badge/AgentScope-2.0.5-6854af">
  <a href="https://github.com/lirji/langchain4j-platform/actions/workflows/supply-chain.yml"><img alt="Java CI on main" src="https://img.shields.io/github/actions/workflow/status/lirji/langchain4j-platform/supply-chain.yml?branch=main&amp;label=Java%20CI"></a>
</p>
<p align="center">
  <a href="#quick-start">Quick start</a> · <a href="#local-development">Local development</a> · <a href="#capabilities">Capabilities</a> · <a href="#architecture">Architecture</a> · <a href="#developer-guide">Developer guide</a>
</p>
<p align="center"><a href="README.md">简体中文</a> · <strong>English</strong></p>

**“Is this order eligible for a refund?”** A support agent can retrieve the policy, look up the order within the caller’s tenant and explain how the terms apply. Tools are read-only by default. Starting a refund requires an enabled tool, confirmation bound to the exact arguments and an idempotency key. The business workflow handles approval.

## Portal tour

| Portal overview | Knowledge search |
| :---: | :---: |
| [![Portal overview](docs/assets/screenshots/overview.png)](docs/assets/screenshots/overview.png) | [![Knowledge search](docs/assets/screenshots/rag.png)](docs/assets/screenshots/rag.png) |

| Chat draft | DAG editor |
| :---: | :---: |
| [![Chat draft](docs/assets/screenshots/chat.png)](docs/assets/screenshots/chat.png) | [![DAG editor](docs/assets/screenshots/agent.png)](docs/assets/screenshots/agent.png) |

| ChatBI schema | Task monitor |
| :---: | :---: |
| [![ChatBI schema](docs/assets/screenshots/analytics.png)](docs/assets/screenshots/analytics.png) | [![Task monitor](docs/assets/screenshots/tasks.png)](docs/assets/screenshots/tasks.png) |

Captured in Chromium on 2026-12-13 using an isolated local stack. Select an image to enlarge. The search hit comes from an uploaded fictional policy using hash embeddings. Chat and DAG inputs are drafts. No model calls were made for these captures.

## Quick start

**Exploring the code?** Start with [retrieval](docs/对话与检索/rag-guide.md) or [DAG scheduling](https://github.com/lirji/platform-agentscope/blob/main/docs/dag-orchestration.md). Neither guide requires a model key.

**Running the stack locally** requires Git, Bash, JDK 21, Maven, Python 3, Docker and Compose v2. Use an isolated development environment. The launcher builds images, runs database migrations and removes orphan containers in the same Compose project.

**1. Clone three sibling repositories.** The IAM SDK is unavailable from public Maven repositories. Keep the Git history so the scripts can install the pinned SDK and verify the agent contracts.
```bash
git clone https://github.com/lirji/langchain4j-platform.git
git clone https://github.com/lirji/platform-agentscope.git agentscope-platform
git clone https://github.com/lirji/auth-platform.git
cd langchain4j-platform
bash deploy/install-auth-sdk.sh
bash deploy/sync-agent-contracts.sh
cp -n deploy/.env.example deploy/.env
```

**2. Configure identity and models.** Read the [local setup guide](docs/参考/platform-guide.md#本地运行) and [environment template](deploy/.env.example). Keep credentials outside the repository.

- **Identity** · Defaults are `EDGE_CASDOOR_ENABLED=true` and `EDGE_CASDOOR_MODE=only`. Configure an external [Casdoor](docs/平台工程/公网化-OIDC-改造方案.md) organization, application, callback and JWKS. Business endpoints require a valid bearer token.
- **Models** · Default chat reads `DEEPSEEK_API_KEY` from the environment. In `deploy/.env`, point `BAILIAN_CREDENTIAL_CSV` to a local Bailian credentials file for embeddings, reranking and vision. Run `export VOICE_ENABLED=false` before launch to skip voice. Live requests may incur charges.

**3. Start and verify.** The [launcher](deploy/start-all.sh) includes MySQL, Redis, Qdrant and Elasticsearch. For shared infrastructure, follow the [dev-infra setup](deploy/dev-infra/README.md) before using `--dev-infra`.
```bash
bash deploy/start-all.sh
curl -fsS http://localhost:18085/health
curl -s -o /dev/null -w '%{http_code}\n' -X POST http://localhost:18080/chat \
  -H 'Content-Type: application/json' -d '{}'
```

Expect a healthy AgentScope response and **401** for anonymous chat. Use the ports printed by the launcher. Bare Compose maps the gateway to 8080 by default. Sign in to the [portal](http://localhost:8093), upload a non-sensitive document, wait for **READY**, then search for one sentence and check its source. HTTP 202 only acknowledges receipt.

## Local development

For Java development, clone the repositories and install the SDK as described in [Quick start](#quick-start), step 1. Open the root `pom.xml` in IntelliJ IDEA and use JDK 21 for both the project SDK and the Maven importer. Run these commands from the repository root.

```bash
mvn validate                       # Validate all module POMs
mvn -DskipTests package            # Package all modules without running tests
mvn -pl knowledge-service -am test # Test the knowledge service and its dependencies
mvn -Pcontract validate            # Validate the contract profile without running tests
```

Use the default profile for everyday development. See [Contract tests and IDEA import](CONTRIBUTING.md#contract-tests-and-idea-import) to run Java contract tests or troubleshoot source root warnings.

## Capabilities

| Use case | How it works |
| --- | --- |
| [Knowledge base](docs/对话与检索/可靠入库接入.md) | Parse, selectively OCR, chunk and embed documents. Fuse vector, local BM25, Elasticsearch BM25 and GraphRAG candidates with RRF, then rerank. |
| [Multi-agent teams](https://github.com/lirji/platform-agentscope) | ReAct calls tools. A planner builds a DAG, independent nodes run in parallel and a critic can trigger replanning. Chain, vote and reflection are also available. |
| [Long-term memory](docs/对话与检索/memory-guide.md) | Stream chat over SSE with conversation context. Users confirm profile entries before recall and can correct, pin, forget or disable them. |
| [ChatBI](docs/对话与检索/nl2sql-guide.md) and [workflows](docs/Agent编排/workflow-guide.md) | Analyst inspects schemas, generates SQL and explains results. Process combines order, policy and workflow evidence. |
| [MCP](docs/互操作渠道/mcp-guide.md) and [A2A](docs/互操作渠道/a2a-guide.md) | Tool interfaces, agent cards, streaming and push relays, plus DingTalk and Feishu event bridges. |
| [Multimodal](docs/多模态语音/vision-guide.md) | Image captions and image retrieval. Vision defaults on. The environment template enables [voice](docs/多模态语音/voice-guide.md), which bare Compose disables by default. |

## Architecture
![Java and Python request paths](docs/assets/architecture.svg)

[This repository](docs/参考/platform-guide.md#系统架构) owns identity, data, transactions and task state. The [Python orchestrator](https://github.com/lirji/platform-agentscope) handles `/agent/**` by default and calls Java domain services over HTTP. Java `agent-service` remains available for [service rollback](docs/Agent编排/agentscope-full-cutover.md). [LiteLLM](deploy/litellm/config.yaml) routes chat requests. Its fallback requires a local Ollama instance with llama3.1. Embeddings and reranking can use separate endpoints.

### Engineering choices and limits

- **Document versions** · Deduplication compares raw bytes. The old version stays searchable until commit. Local ingestion tasks and source files default to memory. [Split production roles](deploy/docker-compose.knowledge-split.yml) require a JDBC task store and S3-compatible storage. Keep synchronous and asynchronous write protocols separate.
- **Recovery** · The base setup runs inline. After [central migrations](docs/平台工程/database-migrations.md) and [read-only API/worker deployment](deploy/docker-compose.readonly-worker.yml), leases and checkpoints support recovery of eligible compute nodes. Workers rerun tools and their descendants without resetting accumulated budgets.
- **Authorization** · Internal JWTs carry tenant and caller identity. [Document ReBAC](docs/平台工程/rbac-and-public-kb.md) defaults off. The MCP client and browser/code sandboxes need separate configuration.
- **Quality and delivery** · Correlate traces, SSE, token counts and [evaluations](eval-service/) to diagnose regressions. Cost estimates require pricing. Use shadow runs for experiments. [Supply chain workflows](docs/平台工程/software-supply-chain.md) cover SBOMs, image scans and signing. Production capacity and release readiness need separate validation.

## Developer guide

Most linked guides are in Chinese.

| Starting point | Code and guides |
| --- | --- |
| Java 21 · Spring Boot · LangChain4j | [Versions](pom.xml) · [Gateway](edge-gateway/) · [Knowledge](knowledge-service/) · [Tasks](async-task-service/) · [Contracts](platform-protocol/) |
| Python 3.12–3.13 · FastAPI · AgentScope | [Dependencies](https://github.com/lirji/platform-agentscope/blob/main/pyproject.toml) · [Diagnostics](https://github.com/lirji/platform-agentscope/blob/main/docs/dag-diagnostics.md) |
| Vue 3 · TypeScript · Vite | [Portal development](capability-showcase-frontend/README.md) · [Dependencies](capability-showcase-frontend/package.json) |
| Integration and testing | [Documentation](docs/README.md) · [API reference](docs/参考/api-reference.md) · [Use cases](docs/scenarios.md) · [Harness review](docs/平台工程/harness-implementation.md) |

## Community

[Roadmap](ROADMAP.md) · [Changelog](CHANGELOG.md) · [Contributing](CONTRIBUTING.md) · [Issues](https://github.com/lirji/langchain4j-platform/issues/new/choose) · [Security](SECURITY.md)

Thanks to the [LangChain4j](https://github.com/langchain4j/langchain4j), [AgentScope](https://github.com/agentscope-ai/agentscope) and [Spring Boot](https://github.com/spring-projects/spring-boot) communities.

**License** · This repository has no declared open-source license. Related projects have their own licensing terms.
