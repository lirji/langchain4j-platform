# 平台 Harness 架构审查与 OpenAI 接入建议

2026-12-12，Java 仓库基线 `0b86a48`，AgentScope 仓库基线 `7738cb7`。本文承接 [Coding Agent 的 Harness 实践](coding-agent-harness.md)，把审查范围从研发评测扩展到在线执行和业务结果。以下建议尚未实施，现行配置和发布权限保持不变。

优先解决三个问题：评分器能否发现错误修改，模型评审能否区分答案错误和评审故障，业务事件能否可靠送达。建议先修正评分，再用 OpenAI 做独立评审，同时用工作流终态通知验证跨服务恢复能力。只有建立可信基线，才能判断换模型、增加工具或引入多 Agent 的实际收益。

## 现有架构与职责

[平台首页](../../README.md)记录了默认 Agent 路径。Edge Gateway 和 interop 将 Agent 请求交给 Python AgentScope，原 Java agent-service 保留为整服务回滚目标。继续沿用 [AI Runtime 与领域服务边界](../架构边界/ai-runtime-boundaries.md) 和 [评测控制面边界](../架构边界/evaluation-control-plane.md)。

| 范围 | 现有基础 | 建议补齐的证据 |
| --- | --- | --- |
| 研发 Harness | 项目技能、Java 代码图、隔离工作树、GoldenCase、CI | 实际加载了哪些指令，候选修改通过了哪些独立行为测试 |
| 运行时 Harness | AgentScope 规划、工具策略、预算、DAG 恢复与诊断，Java 负责事务、权限及业务状态 | 恢复后业务副作用是否重复，失败请求是否有明确去向 |
| 评测 Harness | Java eval-service 负责 HTTP 和检索回归，Python evaluation 负责 Agent Shadow | 每项断言是否执行，哪个模型参与评审，样本与结果能否重放 |

三项职责沿用现有模块。下图虚线是建议增加的反馈路径。评测按需离线运行，保持 eval-service 默认不常驻、业务网关不开放评测路由。

```mermaid
flowchart LR
    E[Edge Gateway] --> A[AgentScope]
    A --> G[LiteLLM]
    A --> J[Java 领域服务]
    J --> G
    G --> D[现有模型]
    G -.-> O[OpenAI 候选路由]
    A -.-> T[脱敏执行轨迹]
    J -.-> T
    T -.-> Q[离线回放与独立验收]
    Q -.-> C[审核后的回归案例]
    C -.-> H[研发工具与 CI]
    H -.-> V[变更评审与发布门禁]
```

## 一、先校准 Coding Agent 评分

[历史报告](../qa/coding-agent-benchmark/2026-08-31-codex-v2/REPORT.md)中 20 项核心任务有 19 项通过、1 项超时。95% 描述当时评分规则下的通过率，无法单独说明业务正确率。按 [v2 清单](../qa/coding-agent-golden/manifest.json)逐项检查 verification、allowedPaths、rubricItems 和 baseRef，结果如下。

| 检查 | 结果 | 对实验的影响 |
| --- | ---: | --- |
| Maven 打包跳过测试 | 20/20 核心案例 | 能编译的错误实现可能通过 |
| 同时允许 docs/** 且认可该路径为评分证据 | 8/20 核心案例 | 仅改文档也可能得分 |
| 验证仅包含 git diff --check | 14/50 全部案例 | 包含功能和安全任务，格式检查无法证明功能 |
| 历史基线缺少根目录 AGENTS.md | 9/20 核心案例 | 不同任务的默认指令不同 |
| 历史基线包含当前项目 .agents 技能目录 | 0/20 核心案例 | 不能假设当前技能参与了历史回放 |

### 已复现的范围检查缺陷

[changedFiles](../../tools/coding-agent-eval/lib/git.mjs#L53) 的 Git 过滤器遗漏删除类型 D。[scoreCase](../../tools/coding-agent-eval/lib/scorer.mjs#L19) 根据文件路径判定 Rubric，强制条件只检查范围和验证命令。核心案例的范围分 30、验证分 50，两项之和已达到 80 分通过线。

在独立临时 Git 仓库跟踪 allowed.txt 和 outside.txt，修改前者、删除后者。仅允许前者，禁止后者，验证使用 git diff --check，Rubric 指向未修改的文件。调用 scoreCase 得到范围 30、验证 50、Rubric 0，总分 80，判定 pass。该实验使用合成样本，未对历史候选作违规推断。

建议把上述样本固化为回归测试，覆盖删除、跨目录重命名的源路径和目标路径、未跟踪新增文件。越界、关键行为不满足或必要验证未执行均不得判为通过。保留 v2 历史结果，v3 单独固定验证器、用例和数据摘要，重新建立基线。

### 隔离候选、参考实现和验证器

[工作树创建逻辑](../../tools/coding-agent-eval/lib/git.mjs#L63)使用同仓库的 detached worktree，Git 对象库共享，存在未来提交可见风险。此次未发现历史候选实际读取答案的证据。建议候选仅获得起始版本快照，评分端独立持有参考实现和隐藏测试。分别记录候选执行、验证命令的隔离条件。

[评测计划](../../tools/coding-agent-eval/lib/benchmark.mjs)记录 workflowVersion，[Codex 执行器](../../tools/coding-agent-eval/lib/candidate.mjs)指定 --ignore-user-config。版本标签本身不能证明技能已加载。建议记录实际生效的指令、技能和工具摘要，以及模型、推理强度、CLI、镜像、超时、依赖缓存和资源限制。无法确认的输入标记为未知。

先以[工作流终态事件](../qa/coding-agent-golden/cases/workflow-terminal-outbox.json)、租户查单、检索阈值做正反校准。独立验收应能拒绝已知错误版本并接受正确版本。缺依赖、测试不兼容、超时和业务断言失败分开报告。

## 二、用工作流通知验证执行可靠性

从 Flowable 提交事务，到 [Outbox Relay](../../workflow-service/src/main/java/com/lrj/platform/workflow/WorkflowTerminalEventRelay.java) 发布 Kafka，再到渠道发送，至少需要分别验证事务提交、事件发布和外部送达。

| 失败窗口 | 源码依据 | 建议验收 |
| --- | --- | --- |
| HTTP 投递失败却被标记为已处理 | [HTTP 分发器](../../channel-service/src/main/java/com/lrj/platform/channel/HttpChannelMessageDispatcher.java#L69)可返回 failed。[工作流监听器](../../channel-service/src/main/java/com/lrj/platform/channel/WorkflowTerminalKafkaListener.java#L61)和[异步任务监听器](../../channel-service/src/main/java/com/lrj/platform/channel/AsyncTaskLifecycleKafkaListener.java#L59)未检查返回值即标记完成 | 模拟 HTTP 失败和参数拒绝，确认失败可追踪，有重试或终止记录 |
| 渠道已接收，进程在标记前退出 | [回调服务](../../channel-service/src/main/java/com/lrj/platform/channel/ChannelCallbackService.java#L53)每次生成随机消息 ID | 在发送后中断并重放，核对下游请求标识和实际业务结果 |
| Kafka 已接收，Relay 尚未保存确认 | publish 与 markDelivered 分步执行 | 重投仍使用同一事件标识，核对渠道侧去重效果 |

以上为静态链路审查，尚未执行跨服务故障注入。建议用租户、来源事件、渠道和目标生成稳定投递标识。在本地事务中完成 Inbox 去重和投递任务入库，再由发送端记录送达、可重试、终止或结果未知。区分事件已接收和通知已送达。下游支持幂等时复用同一请求标识，结果未知且无法去重时先查证或人工核对，避免盲目重发。

## 三、通过 LiteLLM 试用 OpenAI

[Java 模型工厂](../../platform-gateway-client/src/main/java/com/lrj/platform/gateway/GatewayChatModelFactory.java)与 [Compose 中的 AgentScope](../../deploy/docker-compose.yml#L616)已使用 OpenAI 兼容协议。[LiteLLM 默认配置](../../deploy/litellm/config.yaml)将 chat-default 路由至 DeepSeek，备用为本地 Ollama。OpenAI 官方模型仅有注释示例。此处描述仓库默认配置，未核验外部部署覆盖或账户权限。

| 建议逻辑名 | 用途 | 初期策略 |
| --- | --- | --- |
| judge-openai | RAG 事实一致性、答案正确性、完整性 | 优先离线接入，以人工标注校准 |
| reasoning-openai | 复杂规划、分析和多工具任务 | 同一批任务对照默认模型 |
| critic-openai | 结果检查和重新规划决策 | 比较纠错收益、额外耗时和误判 |
| chat-openai | 普通对话对照 | 仅使用获准的脱敏样本做 Shadow |

保留 chat-default，先单独配置评审路由。OpenAI 原始凭据仅由模型网关通过密钥机制取得。建议将 Compose 中多个服务复用的管理密钥调整为按服务、用途授权的虚拟密钥，分开统计评测和业务费用。记录实际模型版本、回退、缓存命中与用量，回退样本单列。禁用新增路由前先将调用方切回原配置。

### 让评审故障与答案质量分开统计

[Python 评测 CLI](https://github.com/lirji/platform-agentscope/blob/7738cb7bedd1a31fd4260aa66b74572ca48d9ade/src/agentscope_platform/evaluation/cli.py)已有独立的 --judge-model 参数。Java [LlmEvalJudge](../../eval-service/src/main/java/com/lrj/platform/eval/LlmEvalJudge.java)复用默认聊天模型，取响应中的首个数字，调用异常则计零分。[EvalRunner](../../eval-service/src/main/java/com/lrj/platform/eval/EvalRunner.java#L134)在 Judge 关闭时跳过该断言。[配置类注释](../../eval-service/src/main/java/com/lrj/platform/eval/EvalConfig.java#L42)称默认关闭，[应用配置](../../eval-service/src/main/resources/application.yml#L27)实际默认开启。评测服务是否启动与启动后是否启用 Judge 是两个独立开关。

建议为 Java Judge 单独选择模型，严格校验结构化结果，分别记录正确性、证据一致性、完整性、依据和违规项。完成、跳过、超时、不可用、格式非法分别统计。强制评审未完成时阻止门禁通过，单独报告覆盖率。租户隔离、权限、SQL 限制和事务结果由确定性检查裁决。

## 四、把执行轨迹变成回归案例

1. **跨服务恢复。** 用 tenantId、runId、stepId、attemptId、toolCallId 和 traceId 关联已有 DAG 检查点与 Java 业务记录。重试沿用业务幂等键。退款已提交但生成回复超时时，先核对流程实例，再恢复后续步骤。
2. **工具策略。** 知识检索和查单受权限约束，SQL 保留只读凭据与查询限制，流程提交须幂等，审批沿用业务确认规则，外部发送核对投递结果。由 Java 领域服务执行最终校验。
3. **预算。** [Java 客户端](../../platform-gateway-client/src/main/java/com/lrj/platform/gateway/GatewayClientProperties.java)默认重试 3 次，LiteLLM 配置为 2 次，Compose 中 AgentScope 模型重试默认 0 次。按整次任务追踪实际请求、剩余时间、工具次数、重规划次数、Token 和费用，避免各层独立重试放大。复用 platform-metering。
4. **RAG 诊断。** 从入库、改写、授权过滤、召回、混排、重排追到引用与回答。用 Recall@K、MRR、NDCG 定位检索问题，用标注和独立评审检查上下文精度、事实一致性、答案与引用正确性。越权召回独立判定。
5. **门户与回放。** 在现有 Vue 门户按步骤展示耗时、调用结果、模型版本、验证结果和关联 Trace。仅保留必要的脱敏证据，不采集内部思维链、凭据或原始敏感载荷。失败样本经归因、最小化和审核后分别进入研发、HTTP/检索或 Agent Shadow 数据集，复验通过再走已有发布流程。

## 五、实施顺序与对照实验

| 阶段 | 建议交付 | 判断依据 |
| --- | --- | --- |
| P0 评分校准 | 修复范围检查，隔离答案，建立 v3 行为验收 | 错误版本被拒，正确版本通过，环境故障可区分 |
| P0 独立评审 | 接入 OpenAI 候选路由，校准 Judge | 报告人工一致性、评审覆盖率和故障率 |
| P0 可靠投递 | 工作流与异步通知故障注入 | 失败有去向，重放结果可核对 |
| P1 执行恢复 | 贯通任务轨迹、预算与业务结果 | 覆盖异步取消、超时恢复、多 Agent 重规划 |
| P1 持续回归 | 审核失败案例，按版本回放与对照 | 能定位退化样本及引入变化的版本 |

实验按以下三组分别开展。固定其余输入，保留独立测试集，重复运行并按任务配对比较。统一报告业务成功率、错误工具调用率、首次通过率、P95 耗时、Token、费用及缺失数据比例。

- **模型分工**：以 DeepSeek 完成规划、执行和检查为基线，分别试验仅替换检查、再替换规划、最后替换执行。保持独立评审标准一致。
- **编排方式**：比较单次调用、ReAct、DAG、DAG 加 Critic、再加 Replan，统计修复与引入错误的次数。
- **研发工具**：在相同项目约束下依次加入精简 Skills、代码图、独立行为测试反馈、只读评审。所有组使用同一套隐藏验收，避免把反馈变化与评分变化混在一起。

本次执行了数据集 validate、audit 和评测工具单测（38 项通过），并完成合成评分实验。未调用付费模型、开展上述对照实验或执行生产变更。真实模型评测和沙箱冒烟仍按[仓库指南](../../AGENTS.md)单独授权。
