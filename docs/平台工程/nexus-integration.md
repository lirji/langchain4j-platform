# 从工作台接入 Nexus 推理

原配置继续使用 LiteLLM。候选实例与稳定实例分别配置独立地址、租户和业务数据，先用合成客服问题验收。保留现有 Casdoor 和内部 JWT 链路，Nexus 项目密钥只挂到模型调用服务。网关契约、用量核验和资源池规划见 [Ai-Infra 设计](https://github.com/lirji/ai-infra/blob/main/docs/AI_APPLICATION_INTEGRATION.md)。

## GPT 文本推理

本项目联动环境选用 GPT-4.1。组合顺序如下，最后一份配置固定型号。先更新 Ai-Infra 网关和 AgentScope 镜像，再使用新的 Java 服务镜像。已有双网关的本机入口是 http://127.0.0.1:19120/v1，容器内使用实际可达的 NEXUS_CHAT_URL。指定型号要求对应密钥所在的项目已经发布相同型号。使用 GET /v1/models 检查密钥可见的型号，未列出 gpt-4.1 时不要送业务请求。

~~~sh
docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.nexus.yml -f deploy/docker-compose.nexus-gpt.yml config -q
~~~

| 服务 | 独立映射文件 |
|---|---|
| 对话、AgentScope | NEXUS_CHAT_FILE、NEXUS_AGENT_FILE |
| 工作流、分析、知识文本 | NEXUS_WORKFLOW_FILE、NEXUS_ANALYTICS_FILE、NEXUS_KNOWLEDGE_TEXT_FILE |
| 评测与旧版 Agent | 开启 evaluation 或 legacy-agent 时分别提供 NEXUS_EVAL_FILE、NEXUS_LEGACY_FILE |

各文件继续使用下文的逻辑别名匹配租户和阶段。实际发出的文本请求统一指定 gpt-4.1。网关在预留和发出推理前检查密钥绑定，拒绝型号不匹配、非 OpenAI 出口及自动换模。应用不会在失败后转向 DeepSeek 或 Ollama。启用这一配置不会开启可选服务、改写项目发布或切换向量、重排、视觉和语音。模型切换前需排空旧任务。独立 Java 配置项为 platform.gateway.nexus-pinned-model，AgentScope 使用 NEXUS_PINNED_MODEL。

执行 python3 deploy/test-nexus-gpt.py 检查配置和密钥隔离。移除最后一层可恢复按项目发布选择型号。仅叠加下文的基础联动文件不会锁定 GPT。

## 启用候选实例

应用只读挂载 UTF-8 文件。每行用制表符分隔租户 ID、正整数项目号、项目密钥、可选别名。第四列省略表示本租户缺省路由。不同应用分开签发与挂载。以下仅为格式示意。

~~~text
demo	11	<对话项目密钥>	chat-default
demo	12	<分类项目密钥>	chat-fast
~~~

运行前核对容器内可达地址，使用可信内网或 TLS。完整推理地址以 /v1 结尾。容器内 localhost 仅指该容器。不要把供应商密钥填到映射文件中。密钥变更后滚动重载。租户精确匹配，匿名、缺少映射及密钥项目不符都会拒绝请求。

| 叠加文件 | 需要提供的配置 | 操作范围 |
|---|---|---|
| [对话与 Agent](../../deploy/docker-compose.nexus.yml) | NEXUS_CHAT_URL、NEXUS_CHAT_FILE、NEXUS_AGENT_FILE | conversation-service 与独立 AgentScope 实例。Java 输出默认 1024，Python 叠加配置 2048，禁用业务语义缓存 |
| [专用能力](../../deploy/docker-compose.nexus-media.yml) | NEXUS_EMBEDDING_URL、NEXUS_RERANK_URL、NEXUS_ASR_URL、NEXUS_TTS_URL、NEXUS_VISION_URL、NEXUS_KNOWLEDGE_FILE、NEXUS_VOICE_FILE、NEXUS_VISION_FILE、NEXUS_DIMENSIONS、NEXUS_COLLECTION | 知识、语音、视觉候选实例。分别用 embedding-default / rerank-default、asr-default / tts-default 和 vision-default 作第四列。每个能力指向已注册对应部署的网关 |

在本仓库根目录执行静态检查。可以只叠加本次要验证的一份文件。分离的 AgentScope worker 须与入口使用相同的映射和预算，详见 [AgentScope 配置](https://github.com/lirji/platform-agentscope/blob/main/docs/nexus.md)。

~~~sh
docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.nexus.yml -f deploy/docker-compose.nexus-media.yml config -q
~~~

独立启动 Spring 服务可设置 platform.gateway.nexus-bindings、platform.gateway.nexus-base-url 和 platform.gateway.nexus-max-output。保持 tenant-attribution=none，关闭原始请求响应日志。保留原有计量监听器与应用层装饰器。订阅流式回调前固定身份。业务调用的模型请求不自动切换到备用供应商。独立知识任务必须恢复可信 TenantContext，缺失时拒绝向量请求。

## 检索与对照

1. 在隔离知识库以 nexus-demo 类目导入 [合成指南](../../eval-service/src/main/resources/eval/nexus-customer-source.md)，验证测试账号的访问权限。另建不可见文档验证拒绝。更换向量模型必须指定从未使用的新集合及真实维度，单独重建并核对条数。保留原集合，禁止原地混写向量。
2. 将 [检索样本](../../eval-service/src/main/resources/eval/nexus-retrieval.json) 的来源名与实际 displayName#index 对齐，分别指定两个受信任的 targetBaseUrl，将 topK 设为 3、5、8，各调用 POST /eval/retrieval。两组采用相同问题和标注。部署叠加配置预留 8192 字节证据，按排序装入完整来源。NEXUS_RAG_BYTES 可调。仍须给系统提示、问题、历史与输出预留空间。对照时设置 CONVERSATION_RAG_POLICY=REQUIRED，检查引用时使用 STRICT_CITATION。
3. 开启 WORKSPACE_LEDGER_ENABLED，两个目标使用不同会话存储、独立测试身份和专用项目。限定 INTERNAL_SERVICE_TOKEN_ALLOWED_ORIGINS。每次使用新的隔离测试会话，避免历史污染。调用 POST /eval/dual-run，请求示例如下，替换成受信任的业务入口。禁止向模型网关发送业务 JWT。

~~~json
{"suiteName":"nexus-customer","candidateBaseUrl":"http://candidate-edge:8080","oracleBaseUrl":"http://stable-edge:8080","runs":1,"passRateTolerance":0,"averageScoreTolerance":0}
~~~

4. 工作台从模型事件打开「查看推理详情」。构建时用 VITE_NEXUS_CONSOLE_URL 指定正式控制台源，开发默认 http://127.0.0.1:19104。链接只带项目号与推理 UUID，目标独立授权。业务侧读取 GET /chat/workspace/traces/{workspaceTrace} 需要 usage.read 或管理员权限。对照报告、业务事件和项目用量交由 Ai-Infra 的 scripts/business_gate.py 核对。工作台显示的费用为应用估算，结算使用项目账单与供应商发票。
5. 使用原项目凭据查询 GET /v1/requests/{id}。未收到响应时按日志中的 requestKey 经 Idempotency-Key 头查询 GET /v1/requests/by-key。SDK 可能多次求值请求头，只有网关实际受理的键有记录。查询未命中时保留待核，不自动补发。

## 离线客服双跑

在 Ai-Infra 仓库执行 `scripts/test-business-replay`。本机需要已缓存的 Maven 依赖、JDK 21 和 Go。两个独立 Java 进程各自运行对话控制器和知识检索，第三个进程按客服套件各跑五题。测试对八份可见文档和两份干扰文档做入库、混合检索、引用与用量核验。离线报告使用分文档标注，线上样例仍使用原合成指南。默认关键词分词器保留中英文混合整词，并对连续中文片段生成二元词，使“退款时限是7天”可以被“退款时限”召回。

加 `--profiles` 时还需要 Docker Compose 和 AgentScope 本地开发环境。该检查读取三层 Compose 合并结果，逐一核对七个应用客户端固定的 GPT 型号、独立项目和版本。两个命令仅使用临时沙箱，输出的 SANDBOX 不能用于发布或结算。

客服套件为每道题指定 `"responseTextPath":"$.reply"`。结构断言 `expectedJsonPaths` 仍从完整响应读取。文本断言、语义比较、评审、嵌入和双跑评分只使用选中字段。缺失、空白或非字符串直接判失败。未指定路径的旧用例继续检查整个响应。比较已有快照时请用相同的字段范围重新生成基线，避免把整份 JSON 与回答文本混比。

## 回归与回退

执行 mvn -B test。三个仓库同机时从 Ai-Infra 执行 scripts/test-business，覆盖对话、检索提示、计量、结构化与流式、五种专用能力及 Python 工具请求。沙箱使用合成数据与模拟推理。真实效果、费用及容量另行实测。

发现租户错配、费用未知或质量下降时停止新流量进入候选实例。保留账本、任务预留和历史索引，排空在途任务，再切回稳定应用与原索引。撤下叠加文件并按原配置启动只影响后续请求。

## 失联与上下文预算

文本调用在 HTTP 边界记录操作号，遇到连接失败、断流、服务端错误或缺少计量时按原项目原键只读查单。客户端保留原错误，绝不据此再发推理或工具。已确认成功且用量完整的错误可由预算装饰器结算原预留，未确认时保留待核。流缺少结束帧按失败处理。对账报告仅证明计量，不能复原回答或确认工具交付。

在 GPT 叠加文件之后按需叠加 deploy/docker-compose.nexus-ledger.yml。NEXUS_EVENT_ROOT 必须指向绝对路径，提前按服务名创建只允许对应运行用户读写的目录。每个操作原子替换一份 JSON，包含操作号、请求号、项目、阶段、模型、用量及租户等字段的指纹，按敏感数据设定归档与保留周期。未配置时不落盘。查账见 Ai-Infra 的 scripts/business_ledger.py。

候选应用可单独启用 NEXUS_CONTEXT_WINDOW 和 NEXUS_RAG_BYTES，默认 0。前者保守按完整文本报文 UTF-8 字节、消息开销与输出预留核算，优先剔除最旧完整轮，保留系统、工具定义与当前轮，仍放不下则拒绝。后者在原证据上限内扣减当前问题，限制召回数并只放入完整片段。实际多模态 Token 与设备容量须独立实测。

### 限定文档的自适应检索

本机合成环境同时开启 RAG_HYBRID_BM25 和 RAG_QUERY_ADAPTIVE。前者在租户、类别和显式文档集合内用二值词频 BM25 替代重叠率，按 s/(1+s) 归一。后者在版本过滤和读授权后取前两条的分差。仅在 weighted_max 下应用分差。短单意图分差至少 0.025、复合问题分差至少 0.06 时可跳过重排。仅前两条接近且第三条与首条差距至少 0.06 时，只重排前两条并保留其余候选原序。其他情况在请求条数上最多增加三条重排候选。调用方指定的结果上限不变。启用重排硬阈值时保留全部候选。两个开关默认关闭，回退只需关闭并重启知识服务，不改变已有文档结构。调整融合策略、分词器或权重需重新校准分差。

### 有界两跳查询与个人反馈

在原有 POST `/rag/query` 请求中同时传 `entryDocumentId`、含入口的 `documentIds` 和 2 至 20 的 `topK`。入口正文用 `[[ref:文档ID]]` 引用范围内的目标。只解析首个命中，最多取八个不同的目标 ID。两次检索分别验证租户、版本、分类、可读范围和剩余时间。任何一跳没有可读命中都返回空结果。响应先返回入口，再返回目标，两跳正文去掉引用标记。未传入口沿用原查询。阶段指标 `rag.query.stage` 可按 entry 和 linked 区分两跳，禁止将正文和文档 ID 写入指标。

知识运营库已启用时，可同时配置 `RAG_QUERY_ADAPTIVE=true` 和 `RAG_QUERY_PERSONAL_RETRY=true`。后者默认关闭。只读本人当前租户反馈列表首屏 32 条中近七天同题的最新反馈。无答案或有误时恢复完整候选与重排，正向反馈或过期后恢复常规策略。反馈不新增文档授权、不生成答案、不自动发布。运营库访问耗时单独记录为 feedback。

### 应用、工具和工作流

Agent 实验室的同步、异步 DAG 均支持可视化编辑和 JSON 编辑，复用原执行权限检查。当前可编辑 1 至 6 个子任务。任务 ID 唯一，同层可并行。兼容旧草稿的 goal 字段，实际提交 description 和 dependsOn。循环、未知依赖和空说明均拦截。应用调用仍通过已有的应用密钥、成员绑定、智能体与资源固定版本校验。

GET `/interop/mcp/tools/{toolName}` 返回工具描述和 ETag。可将该值原样作为 POST `/interop/mcp/call` 的 If-Match。只允许单个精确版本，弱标签、通配符或版本变化均返回 412。缺省仍走原有工具发现和允许列表。指纹覆盖工具名、说明和入参模式，不覆盖工具后端实现。通过追踪上下文定位服务日志，日志只追加已发现的工具名、契约版本和成功状态。
