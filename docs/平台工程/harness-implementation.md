# Harness 可靠性改造执行计划与技术评审

基线 `0117493`。[架构审查](platform-harness-review.md)保留原始发现。这里按风险列出实施顺序、验收与回滚。技术评审由实施者撰写，未作独立审批。

## 执行计划与替换理由

| 顺序 | 现行做法及问题 | 替换方案与预期收益 | 代价与验收 |
| --- | --- | --- | --- |
| 1 研发评测 | 路径过滤遗漏删除，重命名可能只暴露新路径。共享 Git 对象库可见未来提交 | 按删除和新增检查两端，隔离候选起始快照，必要证据缺失时拒绝通过。避免漏报越界和参考答案污染 | 快照多占空间，候选失去历史查询。用删除、跨目录移动、缺证据、未来提交不可读做反例 |
| 2 独立评审 | 同模型自评，提取首个数字，调用异常记零。分不清业务退化和评审故障 | 独立选择 LiteLLM 逻辑模型，严格校验评分，区分跳过、故障和低分。可单独试用 OpenAI | 强制评审受模型可用性影响。用模拟响应覆盖无效输出、超时、关闭和阈值零 |
| 3 渠道投递 | 消费者把正常返回当作成功，HTTP 失败仍可能写入去重记录 | 消费者检查明确回执，传递稳定消息标识，复用 Kafka 错误处理。失败可追踪，具备幂等能力的接收方可识别重投 | 未知结果重试可能重复发送。验证返回失败、拒绝、成功后重放和跨租户标识 |
| 4 恢复验证 | 单测只模拟抛异常，无法覆盖下游已收到但本地未确认 | 在真实服务对象间注入确认失败，比较重放标识与业务结果 | 本地替身无法证明第三方支持幂等。外部结果未知仍需核对 |
| 5 持续回归 | 历史编译通过可能掩盖错误，人工比对易漏 | 将反例作为版本化测试接入既有 CI，保留历史数据集和新规则的区分 | 需要维护独立验收与环境版本，不能把新结果直接并入历史通过率 |

## 选择边界与回滚策略

保留 Java 领域事务、AgentScope 编排、LiteLLM 网关和离线评测分工。引入第二个模型 SDK 会分散凭据、计量和回退配置。直接切换默认模型会同时改变业务和评审输入，无法归因。先用独立评审路由，仅允许脱敏样本。保留默认模型和可选评审语义，撤回试点先切回原路由再移除凭据。

渠道优先复用现有重试和死信设施。单靠稳定 ID 不能保证外部恰好一次。需要持久化 Inbox 和投递状态时，先确定事件保留期、接收方查询协议及幂等支持，再通过 database-migrations 扩展。回退消费者前暂停消费，核对已送达、未确认和死信记录，避免跨版本重复投递。

评分工具与业务服务独立提交，出现兼容问题时按提交回退。历史报告保留原版本，缺失验证证据时暂停使用相关通过率。真实模型运行、沙箱冒烟与生产发布沿用仓库授权边界。

## 第一批交付评审与验证

### 研发评测

[候选快照](../../tools/coding-agent-eval/lib/git.mjs)只打包起始提交和文件树。原有方案创建更快，但同一对象库中的后续提交可以被查询。新方案增加磁盘复制开销，保留 baseRef 与 Git diff 语义。文件列表达到截断上限时停止判分。快照只限制候选仓库可见的历史，不阻止进程访问其他宿主路径。模型执行与验证命令的权限仍须分别限制。

[评分规则](../../tools/coding-agent-eval/lib/scorer.mjs)版本 2 与数据集版本独立。历史 v2 清单保留为默认入口，单份汇总拒绝混用评分版本。路径证据只能证明涉及相应文件。[初版 v3.0 清单](../qa/coding-agent-golden/manifest-v3.0.json)在前三项引入[评分端测试](../../tools/coding-agent-eval/acceptance/)，其他 47 项沿用旧用例。测试摘要进入数据集摘要，候选退出后才在单独副本中装入测试，工作区不留测试文件。CI 核对两个数据集及其历史引用，常规 CI 不自动执行真实模型回放。

在隔离临时工作树对三个历史参考版本执行 Maven，再分别向每个副本引入单一错误，使用同一评分器重跑。三个参考版本均得 100 分，三个错误版本均因 JUnit 断言失败得 75 分并拒绝通过。以下结果用于校准测试，没有计入模型通过率。

| 案例 / 参考提交 | 注入错误 | 独立验收与局限 |
| --- | --- | --- |
| 检索阈值 daa6980 | 包含边界改为严格大于 | 验证重排阈值边界及零阈值兼容，未测真实模型排序质量 |
| 租户订单 84ae928 | 将订单租户参数固定为 alpha | 两个租户交替验证订单及客户关联的 JDBC 参数。依赖历史 SQL 写法，等价改写需要复核，不能替代 MySQL 集成测试 |
| 终态事件 ab47ab3 | 每次发布生成随机 ID | 模拟相同行再次领取，要求事件 ID 稳定。未覆盖真实 Broker 故障或数据库事务 |

[执行方式](coding-agent-playbook.md)使用独立清单选择试点。该版本仍依赖历史内部接口与 Surefire 日志。缺少输出证据时不会放行，构建脚本不可信时单靠日志不能证明测试未受篡改。后续应增加受控构建和黑盒验收。

### 模型评审

[独立 Judge](../../eval-service/src/main/java/com/lrj/platform/eval/LlmEvalJudge.java)通过既有网关选择别名。用严格单字段 JSON 替换任意文本取首个数字，避免把解释中的满分值当成实际得分。代价是仅返回裸数字的模型会判为格式错误。超时、不可用、非法结果与强制评审关闭分别报告，任务失败仍进入通过率分母。任一轮故障进入代表结果，防止两侧同时故障或后续轮次故障被相对门禁掩盖。

[OpenAI 离线试点](eval-guide.md)仅在显式叠加配置后生效。用占位凭据展开 Compose，核对原始密钥只注入 LiteLLM、评审服务使用独立别名和虚拟密钥、挂载指向生成配置。未验证实际账户授权、供应商响应、费用或人工一致性，不据此宣称模型效果提升。

### 渠道投递

[事件回推](../../channel-service/src/main/java/com/lrj/platform/channel/ChannelCallbackService.java)按租户、事件、渠道和目标生成稳定 UUID。HTTP 入口沿用随机 ID。两条 Kafka 监听路径均在回执检查后写去重记录。SENT 表示适配器报告成功，ACCEPTED 兼容原有关闭出站或挂起语义。后者仍会标记事件处理完成，没有新增延迟发送队列。

[失败恢复策略](../../channel-service/src/main/java/com/lrj/platform/channel/ChannelDeliveryRecoveryConfig.java)将拒绝、返回 FAILED、发送结果未知和确认写入异常直接交给已有死信恢复器。HTTP 适配器可能把网络超时转换成 FAILED，无法证明接收方未执行，所以此处放弃自动重发，代价是可恢复的瞬时故障也需要核对。其他异常沿用原有重试策略。启用前须确认死信主题、投递权限、告警和核对责任人。核对时先查下游消息标识和送达记录，结果不明时暂停重放。

[故障测试](../../channel-service/src/test/java/com/lrj/platform/channel/ChannelEventDeliveryTest.java)中原有实现两项失败，修复后两项通过。新增 HTTP 500 场景通过真实 RestTemplate 适配器、模拟 HTTP 服务和 Spring Kafka 错误处理器，验证首次失败调用恢复器且没有写成功标记。未连接真实 Kafka 或第三方渠道。现有去重存储仍按上游全局 eventId 工作，进程崩溃窗口仍存在。Webhook 和语音载荷携带消息 ID，飞书等接收方的幂等行为需要单独核验。

### 复验入口与发布边界

- 运行仓库指南中的五项必检，42 项 Node 测试、Java 代码图测试、工具及历史数据校验通过。另对 v3 运行 validate 和 audit，两版各 50 项。
- `mvn -B -pl channel-service,eval-service -am test` 共 357 项，352 项通过，Redis 预算和数据库迁移相关 5 项跳过。无失败或错误。
- 基础 Compose evaluation 配置、`bash deploy/test-production-cutover-config.sh`、`bash deploy/test-runtime-hardening-config.sh` 和 `python3 deploy/test-mybatis-boundary.py` 通过。
- [基线供应链检查](https://github.com/lirji/langchain4j-platform/actions/runs/48969676286)失败于依赖 SBOM 扫描。本批未变更依赖、镜像、扫描阈值或发布策略，生产发布继续暂停。

## 后续批次与准入

| 批次 | 下一步 | 进入下一阶段的条件 |
| --- | --- | --- |
| 运行恢复 | 在隔离环境验证真实 Kafka、持久去重、崩溃后恢复和外部结果查询，完善 Inbox、投递任务与明确可重试分类 | 证明消息重放没有重复业务结果，结果未知可追踪 |
| 跨服务观测 | 沿已有 AgentScope DAG 关联 Java 业务 ID、预算、调用次数和 Trace，在门户展示脱敏步骤与重试原因 | 异步取消、退款恢复和多 Agent 重规划均可从轨迹核对到业务结果 |
| 质量回归 | 审核真实失败样本，扩展其余历史用例，分开开展模型、编排、研发工具对照实验 | 固定模型、实际技能和数据摘要，报告评审覆盖率、人工一致性、P95 耗时与费用，再决定是否扩大路由 |

## 第二批技术评审：Kafka 出站恢复

第一批已能把异常交给死信处理，但进程可能在 HTTP 成功与写去重记录之间退出。即便消息 ID 不变，接收方也未必支持幂等。第二批采用单行投递登记，使用数据库唯一键决定首次发送权，提交后才开始外部调用。重复消费先核对载荷和状态。入站 Inbox 的过期租约允许自动接管，直接套用会让一个尚未结束的外部请求再次发出，因此出站状态不按超时自动重置。

以 Kafka 原事件或死信作为重放载体，登记表仅存身份、指纹、状态和核对信息。好处是减少消息正文和回调地址的持久化副本，代价是恢复依赖 Kafka 保留期。未知结果须核对，不能仅凭时间流逝决定重发。新增能力通过开关启用，默认路径保持不变。验收以同一事件的外部调用次数、跨租户隔离、不同载荷冲突、确认失败后的记录及管理员操作为准。

### 如何启用与核对

1. 先通过现有 migrate-channel 应用 [V4 增量迁移](../../database-migrations/src/main/resources/db/migration/channel/V4__outbound_delivery.sql)。确认应用账号可读写新表，核对事件与死信保留期、死信投递权限、告警、停机切换窗口及下游查询方式。迁移可先于应用上线。
2. 停止旧消费者，核对正在发送的请求、历史去重表和未确认事件。避免新旧实例交替处理同一分区。Compose 中 `CHANNEL_EVENTBUS_ENABLED=true` 开启消费，`CHANNEL_DELIVERY_ENABLED=true` 开启登记，整栈默认开启两项并使用 JDBC 去重。已有环境升级前先核对消费偏移和历史去重记录，需要延后切换时显式关闭两项。应用直接启动时 Kafka 对应 `PLATFORM_EVENTBUS_ENABLED`。使用历史 JDBC 去重的环境保留 `CHANNEL_DEDUP_STORE=jdbc`。切换前若仅有内存去重，须先核对历史偏移量。出站开关 `CHANNEL_OUTBOUND_ENABLED` 与这些配置独立，关闭时 ACCEPTED 仅表示受理。
3. [两个 Kafka 消费者](../../channel-service/src/main/java/com/lrj/platform/channel/WorkflowTerminalKafkaListener.java)保留升级前的全局 eventId 去重检查，登记模式的新记录由[投递登记表](../../channel-service/src/main/java/com/lrj/platform/channel/OutboundDeliveryJournal.java)独立判重。旧表没有租户维度，旧记录仍依赖上游事件 ID 全局唯一。新登记键区分租户大小写，同一租户同一事件换载荷或改目标将转入核对。HTTP 主动发送路径不变。
4. 通过受信任的内部身份访问[核对接口](../../channel-service/src/main/java/com/lrj/platform/channel/OutboundDeliveryController.java)。要求当前租户的 `channel.admin`，普通 channel 权限返回 403。默认 [Casdoor scope 白名单](../../edge-gateway/src/main/resources/application.yml)未传递该管理员权限，本次没有扩权。仅有默认 SSO 的环境需在启用前落实独立运维身份。

`GET /channel/deliveries?status=UNKNOWN&limit=50` 返回本租户最早更新的记录，最多 100 条。用 messageId 与 traceId 查证接收方实际业务结果。检查 SENDING 时必须排除仍在执行的请求。提交结论用 `POST /channel/deliveries/{key}/review`，其中 key、attempt 取自查询结果，evidence 为可追溯的工单编号。

```json
{"attempt":1,"delivered":true,"evidence":"OPS-204"}
```

| 当前状态 | 允许操作 | 结果 |
| --- | --- | --- |
| SENDING | 确认已送达 | SENT。缺乏证据或确定未发送时保持冻结，停机查证，接口禁止直接重发 |
| UNKNOWN | 确认已送达 | SENT，原事件重放时不再外发 |
| UNKNOWN | 有未送达证据，提交 delivered=false | READY，仅允许原事件再次领取，核对接口自身不发送 |
| READY | 受控重放同一 Kafka 原事件 | 新代次 SENDING，沿用原 messageId，不允许修改载荷 |
| SENT / ACCEPTED | 重复消费相同事件 | 跳过外发。ACCEPTED 不表示第三方确认 |

核对成功返回 204，跨租户、状态不符或代次过期返回 409，缺结论或工单号格式非法返回 400。表内只保留最近一次操作人摘要和证据编号，完整复核历史由工单持有。没有自动删除记录，保留期必须覆盖上游重放窗口。当前没有第三方统一查询协议，不能把 HTTP 成功等同于第三方业务已完成。

**回滚**时暂停消费并冻结重放，逐项查证 SENDING、UNKNOWN、READY，核对已提交偏移量和待处理死信。旧版不读取新表，不能直接关开关再回放历史。确认不会重复外发后切回旧消费逻辑，保留 V4 表供核对，不回退已执行迁移。

### 实测与证据边界

- `mvn -B -pl channel-service -am test` 共 203 项，201 项通过，2 项条件跳过（隔离 Kafka 测试与知识库 MySQL 排序规则测试）。数据库迁移、生产切换、运行加固、Compose 和 MyBatis 边界检查通过。
- [隔离验证脚本](../../deploy/test-channel-delivery.py)使用本地缓存的 MySQL 8.4.11、Kafka 3.7.1，绑定回环地址并清理本次容器。运行 `python3 deploy/test-channel-delivery.py`，4 项通过。覆盖两个独立连接并发领取、租户隔离、同键异参、权限、过期核对和未确认恢复。
- [Kafka 恢复实验](../../channel-service/src/test/java/com/lrj/platform/channel/KafkaDeliveryRecoveryTest.java)中真实 HTTP 接收后在写回确认前注入中断，重建消费者与登记对象，三个消费者依次读到偏移量 0，接收端仅收到一次。第二次消费被拦截，核对送达后第三次可提交偏移量。测试直接调用监听器，未执行操作系统强杀、真实第三方请求或线上死信回流。

## 第二批技术评审：观测与持续回归

**门户诊断。** 原通用时间线展示整段 JSON，难以区分执行片段、恢复和计费缺口。[诊断组件](../../capability-showcase-frontend/src/components/capability/DagDiagnosticEvent.vue)按 AgentScope v1 的模型、操作、汇总事件展示实际字段，关联任务、Trace、执行片段和调用标识。仅展示允许的字段，未知协议不回显原文。直接使用服务端片段汇总，避免重放或跨进程接管重复累计。未知费用保持未知，已知 Token 数不代表完整预算。沿用中央预算结算，不新增收费逻辑。

进入 Agent 任务流，填入 taskId，展开「关联标识」核对 Trace。缺少诊断事件时保持原通用时间线。前端 type-check、611 项测试、生产构建通过，构建仍提示部分分块超过 500 kB。在本机 Chrome 以模拟 SSE 数据验证 1280 和 390 像素视口下的任务输入、流式提交、关联标识展开、字段过滤与缺失费用提示。未使用线上会话或真实模型流量。

**研发评测。** 仅比较总通过率可能掩盖一个用例改善、另一个退化。[新增配对比较与失败计划](coding-agent-playbook.md)校验数据摘要、版本、事件链、终态和案例顺序，输出逐项变化及耗时差。超时不冒充业务退化，缺失用量不补零。重跑使用新计划保留来源摘要，不能覆盖原始结果。43 项评测工具测试、两版数据集校验及审计、Java 代码图检查通过。测试使用受控候选替身，模型执行仍需单独授权。

门户与评测工具可分别回退，均未改变服务端事件契约。后续仍需用获准的脱敏样本验证真实模型与人工评审一致性、跨服务取消和重规划的端到端结果，以及第三方渠道回执查询。现有试点只为三项历史任务加入评分端行为验收，其他任务按风险逐步补齐。

## 第三批技术评审与执行计划

按独立回滚单元推进。先用新旧实现对照校准研发验收，再核对合成问答的真实评分，最后升级影响面最大的嵌入式容器组件并重跑全仓测试。跨进程任务恢复和第三方回执仍需独立联验。

### 研发验收从 3 项扩到 6 项

旧用例只编译打包，租户选择错误和硬编码能力列表都能通过编译。[v3.1 清单](../qa/coding-agent-golden/manifest-v3.1.json)把六项行为验收集中到最前面。新增三项以真实调用结果为证据，生产路径才计入范围评分。每次回放在临时 worktree 中检出历史实现，评分器在单独副本注入测试。负对照只修改临时实现，三个负对照均编译成功并实际触发一次 JUnit 断言失败。

| 历史任务 | 注入缺陷 | 原实现 | 缺陷版 |
| --- | --- | ---: | ---: |
| 订单查询 588ddfb4 | 将含首尾空格的订单号直接传入客户端 | 100 | 75 |
| 缓存失效 75e68e29 | 清空另一租户的缓存 | 100 | 75 |
| 能力发现 6855ce09 | 用固定动作替换注册表返回值 | 100 | 75 |

通过线 80 分。项目五项必检通过，其中 Node 测试 43 项。v2、v3.0、v3.1 各 50 项均完成校验和历史引用审计。仍有 44 项沿用原验证。新增测试约束了 Java 接口形态，等价实现如果改变内部接口，需要人工复核。复现旧计划时选择 [v3.0 原清单](../qa/coding-agent-golden/manifest-v3.0.json)，保持旧顺序和摘要，避免跨版本配对。

### 重规划后跨进程恢复与取消

原有内存快照测试能验证恢复算法，无法发现跨语言字段映射、进程退出和旧租约写入问题。[Java 联验](../../async-task-service/src/test/java/com/lrj/platform/asynctask/DagCheckpointTest.java)在隔离 H2 上使用真实迁移、调度和检查点存储。[Python 子进程](../../async-task-service/src/test/resources/dag_recovery_worker.py)使用 AgentScope 的规划、执行和恢复实现，模型、评审与合成器用固定替身。子进程清空环境并通过管道交换协议 JSON。

1. 第一次规划完成后触发一次修订，第二个节点执行时直接退出进程。模拟租约到期，让新所有者领取任务，旧所有者读取返回 409。
2. 新进程恢复两个执行轮次，只执行第二个节点和一次评审，不重复规划或修订，检查点版本递增，截止时间不变，快照不含测试令牌。
3. 独立重跑，在新进程读完检查点、下一次写入前将任务转为取消。中央存储拒绝写入，返回 409，后续不能再领取。管道适配器收到拒绝后退出。

在项目根目录用已安装 AgentScope 的隔离解释器执行，实测相邻仓库版本为 `7738cb7`，9 项通过。

```bash
AGENTSCOPE_TEST_PYTHON="$PWD/../agentscope-platform/.venv/bin/python" \
  mvn -B -pl async-task-service -am test -Dtest=DagCheckpointTest -Dsurefire.failIfNoSpecifiedTests=false
```

不设置变量会跳过两项跨进程联验。测试直接调用存储层并模拟租约到期，尚未覆盖实际 HTTP 鉴权、用户取消请求到在途模型中断的传播、MySQL 故障切换或门户 SSE。仅增加测试，回退不改变任务协议或数据。

### 供应链第一步，统一嵌入式 Tomcat 补丁版本

基线 [CI 48972885076](https://github.com/lirji/langchain4j-platform/actions/runs/48972885076) 的 `target/trivy-dependencies.json` 按包、安装版本、漏洞编号、修复版本和级别去重，得到 HIGH 79、CRITICAL 18。Tomcat Embed Core 10.1.31 涉及 24 条，报告中 10.1 系列的最高修复要求为 10.1.58。

在[父 POM](../../pom.xml)覆盖 Spring Boot 管理的 tomcat.version，统一采用 Maven 仓库可解析的 10.1.63，保持 10.1 系列。集中更新避免各服务独立指定造成 core、EL、WebSocket 混用，代价是需要自行跟踪后续 Boot BOM 和容器兼容性。已从测试类路径确认三个组件版本相同。执行 `mvn -B -fae test`，26 个模块构建成功，1,724 项通过，30 项条件跳过。供应链配置、可观测性和 MyBatis 边界检查通过。

保留原 Trivy 门槛，实际剩余数量以新提交的聚合 SBOM 扫描为准。后续按依赖族分别验证 Bouncy Castle、Netty、Jackson 等升级。若容器不兼容，撤回版本覆盖后重建全部服务，旧版本已有扫描发现，生产继续 HOLD。

### OpenAI 合成问答校准

首轮严格 JSON 解析成功，但一个错误答案越过了 0.70 门槛。旧提示只定义分数两端，给了固定 85 分示例，缺少关键事实冲突的评分规则。[新提示](../../eval-service/src/main/java/com/lrj/platform/eval/LlmEvalJudge.java)去掉示例分，接受语义等价的改写，关键事实矛盾或违反明确禁令计零分。保留原分数范围、解析器、温度和阈值。这会影响所有启用该 Judge 的路由，切换前后应分别保存基线。

[十个虚构样本](../../eval-service/src/test/java/com/lrj/platform/eval/JudgeCalibrationTest.java)覆盖时间、金额、无证据推断、否定和响应内指令、数量关系。正负各五个，标签仅用于本地统计。两轮实测均为 gpt-4o-mini-2024-07-18。

| 提示 | 正确放行 | 正确拒绝 | 误放 | 误拒 | 未完成 | 总 Token |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 原版 | 5 | 4 | 1 | 0 | 0 | 1182 |
| 修改后 | 5 | 5 | 0 | 0 | 0 | 1612 |

首轮未通过全对断言且仅有汇总，无法追溯具体误放项。复测增加样本编号与分数记录，前五项均为 1，后五项均为 0。总用量增加约 36%。同一组小样本参与了调优，不能据此推断线上准确率、认定误放由示例分导致或证明模型优于其他供应商。下一步使用未参与调优的独立标注集，单列部分满足、拒答和跨语言样本。回滚时恢复原提示并重建评审基线。

[一次性校准脚本](../../deploy/calibrate-judge.py)仅在另行授权后运行 `python3 deploy/calibrate-judge.py --allow-paid-synthetic`。每次最多十次请求，使用环境变量 OPENAI_API_KEY。Java 通过实际 GatewayChatModelFactory 和一次性回环代理访问 OpenAI，客户端重试为零，代理不跟随重定向，首个上游故障后停止外发。离线验证了令牌、限次和故障停止。常规 CI 不请求外部模型。本次只用 OpenAI，授权的 20 次已用完。未经过生产 LiteLLM、租户虚拟密钥或业务数据。修改后重跑 eval-service 及上游，239 项通过、5 项条件跳过。

## 第四批执行计划与技术评审

从 1ccf35d 继续。先按上次聚合 SBOM 处理共享依赖，再验证 Java 与 Python 的 HTTP 任务协议，同时把任务租约与 Webhook 生命周期加入评分端行为验收。保持真实模型调用关闭。

### 任务租约与 Webhook 历史验收

旧版对租约只编译打包，两个 Webhook 案例只查差异空白。这些检查无法区分毫秒边界上的重复投递或误删。[v3.2 清单](../qa/coding-agent-golden/manifest-v3.2.json)将三项改为评分端 H2 验收，保留原有路径限制。以下实验分别在历史提交的临时工作树中运行，缺陷版仅改比较运算符。

| 历史实现 | 验收内容 | 注入的缺陷 |
| --- | --- | --- |
| c733b7cd | 两个独立存储实例先接管过期租约，再拒绝争抢 | 颠倒到期比较方向 |
| 7ba60b43 | 领取到期前不可抢占，到期可领取，重试须等到指定时刻 | 到期时仍多锁一毫秒 |
| a5b55531 | 清理仅删除早于截止时刻的已送达记录，保留待发、死信和临界行 | 连同截止时刻一起删除 |

三项原实现均为 100 分，三个缺陷版均触发 JUnit 断言失败并降至 75 分，低于 80 分门槛。共 9/50 项有评分端行为验收，剩余 41 项仍沿用原检查。测试覆盖顺序交错和时间边界，未模拟真实 MySQL 并发锁等待。四版清单校验和历史审计、43 项 Node 测试、工具包校验及 Java 代码图均通过。需要重放旧计划时选用 [v3.1 清单](../qa/coding-agent-golden/manifest-v3.1.json)。

### 从管道验证扩展到真实 HTTP 领取、恢复和取消

上一批的管道验证绕过了 HTTP 路由、短期令牌、请求序列化和终态回写。新增 [DagHttpRecoveryTest](../../async-task-service/src/test/java/com/lrj/platform/asynctask/DagHttpRecoveryTest.java) 启动随机回环端口的 Spring Boot 服务，在 H2 上通过项目迁移器只加载异步任务库，禁用测试类路径的通用 Flyway 自动扫描，避免其他服务同版本迁移冲突。[子进程](../../async-task-service/src/test/resources/dag_recovery_worker.py)调用 AgentScope 的 HttpAsyncTaskClient，使用测试用 worker JWT。Python 与 Java 回环客户端显式直连。初次测试遇到 502，指定直连后通过。保留管道测试用于区分存储与传输问题。

- 任务通过 Java 调度器入队，首个进程通过 HTTP 领取，重规划后在新节点中断。测试将租约置为过期。第二个进程领取到第 2 代租约，旧租约读取返回 409，接手进程恢复两轮计划并通过 PATCH 提交成功，Java 核对结果。
- 独立任务在接手进程准备保存检查点时暂停。跨租户同名用户和同租户其他用户发起 DELETE 均返回 404。所有者取消返回 200，后续保存返回 409，迟到的成功上报仍得到 CANCELLED 且结果为空。管道只同步取消时机。
- 使用相邻仓库 7738cb7 的解释器运行以下命令，共 10 项通过，无跳过。测试模型和工具仍为固定替身，尚未验证门户 SSE、外部在途模型中断和真实 MySQL 故障切换。撤回测试文件即可回滚，常规 CI 未设置解释器时跳过跨进程用例。

```bash
AGENTSCOPE_TEST_PYTHON="$PWD/../agentscope-platform/.venv/bin/python" \
  mvn -B -pl async-task-service -am test -Dtest=DagCheckpointTest,DagHttpRecoveryTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

### 按依赖族治理聚合 SBOM

第三批[扫描产物](https://github.com/lirji/langchain4j-platform/actions/runs/48977351873)已确认 Tomcat 相关 24 条全部消除，未新增发现，剩余严重 10 条、高危 63 条。下表按旧报告的包和安装版本统计，代表本次升级覆盖的范围。一个漏洞若对应两个安装版本，会分别计数。实际消除数量以新提交的聚合扫描为准。

| 依赖 | 原版本 → 目标版本 | 基线发现 | 替换理由与代价 |
| --- | --- | ---: | --- |
| Bouncy Castle | bcprov 1.78、1.81 → 1.85.2 | 8 | 通过官方 BOM 管理提供者和证书组件，避免不同入口各自选版。该 BOM 对 PKIX 和 util 指定 1.85。 |
| OpenNLP | 2.5.4 → 2.5.9 | 3 | 在 2.5 系列内修正传递版本，回归文档解析与检索。 |
| Netty | 4.1.114.Final → 4.1.139.Final | 20 | 统一 HTTP、HTTP/2、DNS 和 handler 版本，保留 4.1 兼容线。独立打包的 grpc-netty-shaded 另行验证。 |
| Jackson | 2.17.2 → 2.18.11 | 8 | 用完整 BOM 同步 core、databind 和各数据格式模块，跨小版本需检查日期及协议序列化。 |
| PostgreSQL JDBC | 42.7.4 → 42.7.12 | 3 | 保留驱动系列，不改数据库服务端。未连接线上库。 |
| jsoup | 1.21.2 → 1.23.2 | 1 | 更新 HTML 解析传递依赖，需关注正文提取差异。 |
| Snappy Java | 1.1.10.5 → 1.1.10.9 | 2 | 更新消息压缩实现，不改 Kafka 协议。不同部署架构的本地库仍需镜像测试。 |

[父 POM](../../pom.xml)统一约束已存在的依赖，子模块不新增直接依赖。没有更换 Spring Boot、Spring Cloud、持久化或模型框架。保留扫描失败门槛与生产 HOLD。后续将 Boot 与 Cloud 的兼容升级、Milvus 与 Qdrant 共用的 gRPC 升级分别评审。若出现兼容问题，按依赖族撤回对应属性或管理项、重建受影响服务并复扫，避免将同族组件拆开回退。

验证采用 `mvn -B -fae -T 2 test`，本地镜像下载握手失败后，本次运行通过临时 Maven settings 优先使用 Maven Central，保留原镜像作备用，未改个人或项目仓库配置。26 个模块构建成功，共 1,755 项，1,724 项通过、31 项条件跳过。另行设置解释器运行上述 10 项联验全部通过。已核对新测试类路径的实际版本。供应链策略、可观测性配置与 MyBatis 边界检查通过。

## 第五批执行计划与技术评审

基线 7d6f4b0 的[供应链扫描](https://github.com/lirji/langchain4j-platform/actions/runs/48979229647)剩余严重 3 条、高危 25 条。先独立校准评分端，再成组更新 Spring 与网关，最后验证向量客户端共享运行时、跨进程任务和消息重放。模型预算保持关闭。

### 让评测器本身接受行为验证

旧案例编译通过仍可能判错分数或读取错误数组元素。[v3.3 清单](../qa/coding-agent-golden/manifest-v3.3.json)增加两项离线 HTTP 响应验收。只使用 MockRestServiceServer，候选无需外网或模型密钥。

| 历史任务 | 验收 | 可复现的缺陷 |
| --- | --- | --- |
| 语义容差 48f461c0 | 等于阈值通过、无关答案失败、中文部分重合通过 | 小于改为小于等于，恰好满分也被拒绝 |
| JSON 路径 bf33984b | 第二项数值匹配、次序互换、缺项、非法 JSON | 将路径缺失与值不等的或条件改为与条件，错值被放行 |

中文样本首次回放因纯文本未指定编码而失败，改为显式 UTF-8 后独立重放。历史原实现各 100 分，缺陷版各 75 分，均触发 JUnit 断言。当前 11/50 项使用独立行为测试，其余 39 项仍沿用旧检查。旧计划继续使用 [v3.2 清单](../qa/coding-agent-golden/manifest-v3.2.json)。语义样本验证的是原有分词与阈值逻辑，不用于推断真实 Judge 质量。

五版清单均完成校验和历史审计，工具包检查、43 项 Node 测试与 Java 代码图检查通过。

### Spring 兼容升级和剩余风险

旧基线的 Boot 3.3.5、Cloud 2023.0.3 同时影响网关、集中配置、消息客户端和服务端。分别强制覆盖 Spring Web、Security、Data 容易让自动配置与实际加载的组件偏离。[兼容矩阵](https://spring.io/projects/spring-cloud/)将 Boot 3.5.x 与 Cloud 2025.0.x 配对。本次保留 Java 21、Boot 3 和 Jackson 2，采用 3.5.16 与 2025.0.3，先缩小后续大版本迁移的排查范围。

**维护边界。** [Boot 发布说明](https://spring.io/blog/2026/06/25/spring-boot-3-5-16-available-now/)明确 3.5.16 是该系列最后一个开源版本，[Cloud 公告](https://spring.io/blog/2026/06/11/spring-cloud-2025-0-3-aka-northfields-has-been-released/)给出的 2025.0.x 开源支持截止日为 2026-06-30。本批只能作为过渡。当前 Spring Framework 6.2.19 仍落在 [Spring MVC 公告](https://spring.io/security/cve-2026-47884)与 [WebFlux 公告](https://spring.io/security/cve-2026-47892)的受影响范围。6.2 系列修复需要企业支持，公共修复从 7.0.9 开始。下一步需成套评估 Boot 4、匹配的 Cloud 与 Framework 7，重点验证 Jackson、MyBatis、Flowable 和 IAM SDK。本次不单独覆盖 Spring 主版本，保留生产 HOLD。

| 调整 | 原因与预期收益 | 验证与兼容代价 |
| --- | --- | --- |
| Config Server 4.3.4、Gateway 4.3.5 | 使用 Cloud BOM 覆盖上批配置服务和网关的修复要求 | 按[迁移说明](https://github.com/spring-cloud/spring-cloud-release/wiki/Spring-Cloud-2025.0-Release-Notes)采用 WebFlux 专用 starter 与配置前缀 |
| Jackson BOM 2.21.8、HttpClient 5.6.5、HttpCore 5.4.4 | 避免沿用旧版序列化模块和 HTTP/2 核心，按 HttpClient 上游 POM 配套 | 回归 JSON、跨语言检查点、文件解析和网关，保留 S3 URLConnection 客户端 |
| Kafka Clients 3.9.2、Spring Kafka 3.3.16 | 统一到 Boot 管理版本，随客户端改用 at.yawk.lz4 实现 | 保留既有代理版本和事件契约。隔离 MySQL 8.4.11 与 Kafka 3.7.1 的渠道恢复测试 4 项通过 |
| Guava 33.7.2-jre、Junrar 7.6.1 | 在父级统一工具库和压缩文档依赖 | 以聚合 SBOM 和解析测试复核，扫描条数不能代替业务验证 |
| Elasticsearch 客户端保留 8.13.4 | 原 BOM 实际解析为 8.13.4，旧注释写成约 8.15。新 BOM 会自动升至 8.18.8，超前于部署的 8.15.3 集群 | 显式固定原客户端，集群与客户端升级另行联验 |

**网关运行时验证。** 仓库内路由、CORS、HTTP 连接池从 `spring.cloud.gateway.*` 迁到 `spring.cloud.gateway.server.webflux.*`，原有 EDGE 环境变量和业务地址不变。[Spring 上下文测试](../../edge-gateway/src/test/java/com/lrj/platform/edge/GatewayCorsTest.java)核对 15 条路由顺序、4 个非默认连接参数以及允许和拒绝的跨域请求。外部 Config Server 若另有旧前缀覆盖，升级时需同步迁移并核对可信代理配置。未扩大转发头信任范围。回滚时将网关配置、starter、父 POM 和外部配置一起恢复，旧版扫描风险仍须处理。

### 数据库握手等待回归

原有[静默握手测试](../../knowledge-service/src/test/java/com/lrj/platform/knowledge/ingest/job/IngestionDatasourceBudgetTest.java)升级后并行耗时约 4.14 秒、串行约 4.20 秒，均超过 4 秒上限。用回环 TCP 接收连接但不返回握手，连接池获取预算 3 秒，连接与读取超时各 200 毫秒。在同一台机器对照两版 HikariCP、两版 Connector/J 和两种属性类型，观测的是连接池启动失败耗时，包含重试和初始化开销。

| HikariCP | Connector/J | 整数属性 | 字符串属性 |
| --- | --- | ---: | ---: |
| 5.1.0 | 8.3.0 | 1626 ms | 1646 ms |
| 5.1.0 | 9.7.0 | 1626 ms | 1698 ms |
| 6.3.3 | 8.3.0 | 4446 ms | 1700 ms |
| 6.3.3 | 9.7.0 | 4493 ms | 1530 ms |

HikariCP 6.3.3 的 DriverDataSource 保留属性原类型，整数无法被按字符串读取的驱动参数正常识别。[入库数据源](../../knowledge-service/src/main/java/com/lrj/platform/knowledge/ingest/job/IngestionJobConfig.java)改为传递十进制毫秒字符串，保留正数校验、原超时值和测试上限。旧连接池也支持该形式，框架回滚时可保留此修复。

修复后的原始静默握手用例实测 1.38 秒，低于原 4 秒上限。计时取自本地 Surefire 单例记录，只证明本机本轮运行满足约束。

### 向量客户端共享 gRPC 运行时

此前为避免 Milvus 与 Qdrant 传递版本混用而统一锁定 gRPC 1.59.1，仍有 grpc-netty-shaded 的扫描发现。该组件内嵌的网络代码不会随外部 Netty BOM 一起升级。选择 Qdrant Java 1.17.0 POM 声明的 1.75.0，保留 Protobuf 3.25.8。经测试类路径核对，API、Core、Stub、Protobuf 和 Netty Shaded 等组件均解析到同一版本。

[双客户端测试](../../knowledge-service/src/test/java/com/lrj/platform/knowledge/GrpcVectorClientCompatibilityTest.java)在同一回环 TCP 连接上，分别用 Milvus 2.5.9 和 Qdrant 1.17.0 的生成桩调用版本查询与集合列表，验证序列化、服务注册和返回值。服务端使用固定响应，不涉及真实向量库、TLS、数据建索引或服务端版本升级。若联调出现问题，整体撤回 gRPC BOM 变更，不单独降级 shaded 包，保留双客户端回归测试并重扫。

### 第五批验证与发布边界

最终设置 AGENTSCOPE_TEST_PYTHON 后串行运行 `mvn -B -fae test`，本地沿用临时 Maven Central settings。26 个模块构建成功，1,757 项中 1,729 项通过、28 项条件跳过，包含跨进程任务与实际 HTTP 联验。另用 `python3 deploy/test-channel-delivery.py` 验证隔离渠道。生产切换、运行加固、迁移、供应链配置、可观测性、MyBatis 边界与 AgentScope 契约检查通过。未调用付费模型，未进行生产部署。最终剩余风险以本次 main 提交的聚合 Trivy 产物为准。

**空目录复验。** 首次提交 c99d12a 的本地增量测试通过，远程四个 Java 工作流在编译 platform-security 测试时失败。手写 HttpRequest 替身未实现 Spring 6.2 的 getAttributes，旧 class 文件掩盖了接口变化。[出站拦截器测试](../../platform-security/src/test/java/com/lrj/platform/security/OutboundHttpResilienceInterceptorTest.java)改用 Spring Test 自带的 MockClientHttpRequest，保留请求方法、地址和原断言。将暂存区跟踪文件导出至空目录，依次执行 test-compile、全仓 test 与 `-Dmaven.test.skip=true package`，26 个模块全部成功。测试为 1,729 项通过、28 项条件跳过，包含拦截器 4 项。以后处理类似框架升级时，空目录编译可排除增量缓存误判。

### 复扫发现与 LZ4 修复

[21735c7 扫描产物](https://github.com/lirji/langchain4j-platform/actions/runs/48981794892)从上一批的 28 条变为 6 条，但严重项从 3 条增至 4 条。按组件名与漏洞编号比较，原有两项 Spring Web 严重发现仍存在，Config Server 的严重项已消除。[CVE-2026-47890 官方公告](https://spring.io/security/cve-2026-47890)同时涉及 MVC 和 WebFlux 6.2.19，因而又出现两条严重发现。另有 pgvector 适配器与 LZ4 各一条高危。

对照公告检查生产源码，未找到 Spring 的 FragmentsRendering 或响应式视图片段渲染用法。抽查 [会话流](../../conversation-service/src/main/java/com/lrj/platform/conversation/StreamingConversationController.java)、[任务流](../../async-task-service/src/main/java/com/lrj/platform/asynctask/AsyncTaskSseService.java) 和 [Agent 事件](../../agent-service/src/main/java/com/lrj/platform/agent/async/AgentTaskSseService.java)使用文本或数据对象。静态检查不能证明全部部署路径均不受影响，继续保留扫描和发布限制。

Kafka 3.9.2 引入 at.yawk.lz4 的 1.10.1，旧坐标 org.lz4 的版本治理无法覆盖它。按复扫的修复要求在父 POM 管理新坐标 1.11.4，保持生产压缩配置不变。[渠道恢复测试](../../channel-service/src/test/java/com/lrj/platform/channel/KafkaDeliveryRecoveryTest.java)按 none 和 lz4 分开构造事件，隔离租户与主题，检查每种编码的三次重读只产生一次 HTTP 外发。回退依赖管理会恢复旧扫描发现，需重新评估风险。

LZ4 更新后复测 platform-eventbus、async-task-service、workflow-service、channel-service 及上游，431 项通过、9 项条件跳过。另行启动隔离 MySQL 和 Kafka，5 项通过，两种压缩模式均验证成功。未改生产配置。

## 第六批执行计划与技术评审

### 背景与执行顺序

基线 `9c2d69c` 的聚合依赖扫描报告 5 条发现。Spring WebMVC 和 WebFlux 共 4 条严重发现，其中 CVE-2026-47890 按两个组件各计一次。另有一条高危发现涉及 LangChain4j pgvector 元数据过滤。依赖命中不能直接推断线上可利用性，本批以替换受影响版本和验证真实调用路径为目标。

1. 在只包含 Git 索引的空目录编译 26 个模块，按 [Boot 迁移指南](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide) 对齐 Web、Kafka、JDBC、健康检查与测试模块。
2. 通过旧协议样本、网关请求、追踪开关、数据库迁移及消息重读测试检查兼容性。保留 Java 21、现有租户校验、消息主题和数据库迁移文件。
3. 用本地缓存镜像验证真实 pgvector 读写和 Kafka 投递，完成全仓测试、打包、生成聚合 SBOM。核对远端扫描和镜像构建，生产发布单独审批。

### 替换理由与取舍

| 原方案及问题 | 本批选择与收益 | 边界 |
| --- | --- | --- |
| Boot 3.5.16 与 Framework 6.2.19 仍命中 [47884](https://spring.io/security/cve-2026-47884)、[47890](https://spring.io/security/cve-2026-47890)、[47892](https://spring.io/security/cve-2026-47892) | 按 [Cloud 兼容矩阵](https://spring.io/projects/spring-cloud/) 同步迁移 Boot 4.0.10、Cloud 2025.1.5、Framework 7.0.11。由 Boot 管理 Tomcat、Netty、Jackson 和 PostgreSQL 驱动，减少跨代混装 | 外部 ES 集群仍在 8.x，客户端维持 8.13.4，继续由 EsGateway 管理。MyBatis-Spring 升为 4.0.0，保留现有 Mapper XML |
| pgvector 1.13.1-beta23 命中 CVE-2026-55405。单独升级适配器可能使 embedding 接口与核心库错配 | 统一 LangChain4j 1.16.3 与 1.16.3-beta26，启用 Boot 4 starter，Qdrant 回归同一 BOM。真实数据库验证带单引号的作者名、同向量不同元数据、跨租户和重连查询 | 不改变默认向量库，不重建业务索引。测试覆盖 VECTOR 模式，生产数据规模和混合检索性能仍需单独验证 |
| Jackson 3 默认拒绝将缺失的基本类型读为零，旧任务响应缺少 leaseEpoch，Agent 查询、摄取和工作流通知受影响 | 仅在 AsyncTask 响应的 leaseEpoch 显式恢复零值，双版本测试拒绝负数。协议模块只增加可选注解依赖 | 保留旧业务代码注入的 Jackson 2 ObjectMapper，HTTP 默认使用 Jackson 3。后续按业务模块迁移旧 mapper，再移除已弃用的 spring-boot-jackson2 |
| Boot 4 的追踪导出开关无法保证禁用链路传播，旧配置地址也已迁移 | 保留原有 Compose 总开关，在自动装配时过滤关闭状态的追踪配置，低优先级映射 OTLP 地址。显式配置的新地址优先 | 过滤依据为 Boot 的追踪包名，后续框架升级必须运行 TracingCompatibilityTest。测试不向外部采集器发数据 |
| Boot 管理的测试库 H2 2.4.240 在 Flyway 迁移连接关闭后报 CHECK 约束失效 | 测试范围固定 H2 2.5.252。鉴权逻辑删除和 RBAC 迁移 14 项对照中，旧版本 11 项报错，新版本全部通过。保留原 SQL、连接生命周期和断言 | Flyway 提示其已验证的 H2 版本为 2.3.232。H2 只做测试，仍需真实数据库联验 |

### 验收与回滚

使用 `mvn -B test`、`mvn -B -Dmaven.test.skip=true package` 验证全仓。额外运行 [pgvector 脚本](../../deploy/test-pgvector.sh) 和 [渠道恢复脚本](../../deploy/test-channel-delivery.py)，分别执行 `bash deploy/test-pgvector.sh` 和 `python3 deploy/test-channel-delivery.py`。两者只用本机缓存的镜像和临时数据库。前者需要 pgvector/pgvector:pg16，后者需要 mysql:8.4.11 及脚本指定的 Kafka 镜像。常规 CI 不拉取这些测试镜像。

如出现任务反序列化失败、网关路由变化、追踪意外开启或消息重复投递，暂停推广，整体回退本批依赖、适配代码和配置，使用同一基线重新打包。没有业务 DDL 或格式迁移需要逆转。回退到 9c2d69c 会重新引入已知风险，仍需保留供应链门禁。

### 第六批实测记录

- 本地 CycloneDX 聚合清单排除测试范围后含 472 个组件。WebMVC 与 WebFlux 均为 7.0.11，pgvector 适配器为 1.16.3-beta26，PostgreSQL 驱动为 42.7.14。版本对照覆盖前次 5 条发现，最终风险判定仍以远端扫描为准。
- Boot 4 下 Kafka 4.1.2 客户端与临时 Kafka 3.7.1、MySQL 8.4.11 完成 5 项渠道恢复验证。另用 `mvn -pl platform-eventbus -am -Pkafka-it test` 验证重复投递与失败重投。初次测试结束时 JVM 清理临时目录和 broker 写检查点发生竞争，改为测试类结束即关闭上下文，复测 2 项通过且未再出现该错误。
- 用 Java 21 启动打包的 Agent、知识、会话、分析、视觉、评测及边缘网关，回环随机端口的 `/actuator/health/liveness` 均返回 HTTP 200 和 UP。首次按默认配置启动时，知识、会话和分析服务连接本机 MySQL 的请求被拒。复测将知识注册表和会话画像切到 in-memory，关闭图谱、NL2SQL、配置中心和 Redis 健康检查。只验证本地启动与存活，不代表外部 IAM、业务库或模型已就绪。
- 评测入口迁移到通用 URI 解析器后，显式校验 HTTP(S) 和主机名，测试本地文件、相对路径与 FTP 在发送前被拒。未使用付费模型，也未向模型提交业务内容。
- 仅用跟踪文件在空目录编译并测试，26 模块成功，1,733 项通过，29 项按条件跳过，含 AgentScope 跨进程 DAG 恢复。默认跳过的 pgvector 联验另行运行 1 项通过。全仓打包成功。5 版 GoldenCase 清单验证与审计、43 项 Node 测试、Java 代码图、供应链配置、可观测性和 MyBatis 边界检查通过。

### 第六批追加评审与执行计划 · 运行镜像

[首次 main 复扫](https://github.com/lirji/langchain4j-platform/actions/runs/48985247157) 的聚合依赖 Trivy 报告从 5 条降至 0 条，统计口径仍为已有修复版本的 HIGH、CRITICAL。镜像矩阵随后暴露了 JAR 清单之外的系统包问题。以 auth-service 为例，Ubuntu 26.04 的 libc-bin、libc6、libc-gconv-modules-extra、locales 各命中 CVE-2026-136270，报告版本为 2.43-2ubuntu2.7，修复版本为 2.43-2ubuntu2.8。前端 nginx:1.27-alpine 运行层有 80 条包级发现，同一个漏洞可能涉及多个包。

1. 17 个 Java 镜像统一使用 [Temurin 官方镜像](https://github.com/docker-library/official-images/blob/master/library/eclipse-temurin) 的 21-jre-resolute 系列，保留当前 Ubuntu 26.04 和 JRE 21。在复制 JAR 和切换运行用户前用签名仓库更新已安装的 4 个 glibc 包，减少等待上游重打包的时间。知识服务的 OCR 和 slim 两条路径继承同一基础层。
2. 前端运行层换用 [NGINX 官方镜像](https://github.com/docker-library/official-images/blob/master/library/nginx) 的 1.30-alpine 系列，并应用该分支的 Alpine 软件包更新。保留现有构建参数、CSP 模板和入口。外部冻结单体的本地对照环境不在 18 个交付镜像内。
3. 服务各自用模块目录作为 Docker 上下文，保持独立构建。用 `bash deploy/test-supply-chain-config.sh` 比较各 Java 镜像的补丁步骤，避免只更新部分服务。一次性副本中删除 order-service 的更新选项后，门禁准确指出该模块。继续按原阈值复扫所有镜像。

构建新增系统仓库访问，镜像分支标签和包版本随时间更新，已有缓存不会自动获取下一次修复。发布前应从干净环境构建并核对实际镜像摘要和扫描证据。如包升级导致启动回归，可单独撤销镜像变更保留 Java 依赖修复。旧镜像仍有扫描发现，不得直接放行。

前端运行层独立构建后，使用测试域名运行官方入口，确认 envsubst 渲染模板且 `nginx -t` 成功。供应链配置、可观测性与 MyBatis 边界检查均通过。Java 成品镜像和前端完整镜像以新提交的 CI 构建及扫描结果为准。

## 第七批执行计划与技术评审

[第六批最终 CI](https://github.com/lirji/langchain4j-platform/actions/runs/48986393275) 已核对 1 份聚合依赖报告和 18 份镜像报告。沿用有修复版本的 HIGH、CRITICAL 口径，19 份报告均无发现。该结果只覆盖 17c3c4d 当时的扫描与构建环境。

### 第一步 · 迁移评测服务的 JSON 边界

旧版评测服务的 HTTP 层使用 Boot 4 默认的 Jackson 3，文件层和 Judge 使用 Jackson 2。维护两套异常处理和日期配置容易让同一用例在接口和文件里表现不同。现在 eval-service 使用 Jackson 3，套件、快照、报告与影子报告读写使用注入的 mapper，Judge 单独使用不可变配置，继续拒绝重复字段、尾随 JSON、非整数和越界分值。Jackson 3 的解析异常不再由 IOException 捕获，文件边界显式映射为原有错误类别，外部文件损坏时禁止回退到内置基线。

在只有 Jackson 3 自动装配的测试上下文中验证错误路径，并核对报告可回读和 ISO 时间格式。执行 `mvn -B -pl eval-service -am test` 后 244 项通过，5 项条件跳过。测试使用本地替身，没有对外发送评审请求。共享脱敏组件仍依赖 Jackson 2，保留平台兼容层。若历史报告或接口校验出现回归，可单独回退本次 eval-service 改动，不需要转换存量文件。

### 第二步 · 用真实容器装配替换三项编译验收

评测服务打包后用本地替身地址启动，存活探针返回 200 和 UP。历史缺陷仍需独立评分。仅执行 package 不会创建 Spring 上下文，无法区分缺少注入构造器、开关未生效和正常启动。[v3.4 清单](../qa/coding-agent-golden/manifest-v3.4.json) 在相同 50 项中将行为验收提升到 14 项。新测试注入离线替身，未启动业务栈。

| 案例 | 独立验收 | 历史修复提交 |
| --- | --- | --- |
| eval-constructor-wiring | 从 Spring 获取 EvalRunner，验证 Judge 通过后由低分 embedding 拒绝，两个替身都收到请求 | abafac1 |
| channel-publisher-conditional | 交换注册顺序，检查缺省、关闭、开启时恰有一个正确类型的发布器 | 8a16282 |
| knowledge-graph-conditional | 提供存储与实体链接器替身，交换控制器与查询服务注册顺序，检查开关同时控制二者 | 0ede7e4 |

在隔离工作树逐一执行 score，修复提交均得 100 分。将主代码恢复到对应 baseRef 的逻辑，保留无行为影响的注释使路径分和范围分可比，三个缺陷版均得 75 分。逐一核对 Surefire，均由 HarnessAcceptanceTest 断言失败，未通过 80 分门槛。六版清单验证及审计、43 项 Node 测试与 Java 代码图通过。旧计划使用[归档 v3.3 清单](../qa/coding-agent-golden/manifest-v3.3.json)，不能混用摘要。其余 36 项仍沿用历史检查。

### 第三步 · 拆分镜像任务下载的 JAR

上轮 [17c3c4d 工作流](https://github.com/lirji/langchain4j-platform/actions/runs/48986393275) 的 java-supply-chain 归档为 1,285,617,940 字节。18 个扫描任务各下载一次，按归档大小计算约 23.14 GB，不含重试和协议开销。前端不需要 Java 产物，17 个 Java 镜像各只复制一个 JAR。

继续单次构建和扫描，保留完整归档用于审计和标签证明。额外上传 17 个按模块及提交命名的 JAR 归档。扫描和标签镜像构建从同一工作流下载对应产物，前端跳过下载。预计矩阵下载量接近全部可执行 JAR 大小之和，代价是多一次分件上传及 30 天的额外存储。按归档字节数衡量传输，任务排队和外部镜像拉取仍影响耗时。

本地解析两个矩阵，确认 17 个落盘路径逐一匹配 Dockerfile，前端均跳过。分别在临时副本中去掉迁移器的 -exec 后缀、把摘要错误改成告警，配置检查都按预期失败。若制品缺失、摘要不符或上传成本不可接受，停止发布，可单独回退本次 CI 拆分，恢复全量下载。未修改 Trivy 阈值、标签授权或签名条件。

## 第八批执行计划与技术评审

[第七批工作流](https://github.com/lirji/langchain4j-platform/actions/runs/48988752568) 的 17 份单服务归档合计 1,386,804,808 字节。按同次构建的完整归档计算，原矩阵需下载 18 × 1,285,619,240 字节，拆分后减少 94.01%。该比例只衡量归档下载量，未计上传和留存成本。

执行顺序为先迁移共享组件并对照旧格式，再用隔离工作树验证历史缺陷，最后跑全量构建、独立集成测试和 main 扫描。任何预算边界偏移、旧消费者无法读取、脱敏失败返回原值或历史缺陷误通过均阻断对应变更。

### 共享 JSON 处理迁至 Jackson 3

Boot 4 默认装配 Jackson 3。共享库继续直接注入 Jackson 2 时，即使业务模块已完成迁移，启动时仍需要旧版解析器。先移除共享生产代码对旧版 databind 的直接引用，让后续业务模块可以逐个退出兼容层。

| 组件 | 替换原因和收益 | 回归依据 |
| --- | --- | --- |
| platform-security | 公开负载转换失败时要拦住新版异常，防止把原始对象交给下游 | getter 抛错返回 `[REDACTED-unserializable]`，嵌套字段仍脱敏 |
| platform-audit | 知识同步曾用来源解析器构造日志器。注入统一的 AuditLogger 后，来源格式变化可独立于审计输出 | 仅装配新版解析器写日志，旧版读取日志行。知识同步另验两代解析器并存 |
| platform-eventbus | 发布端切换后旧消费者仍需读取事件，避免要求所有服务同步发布 | 嵌入式 Kafka 实测旧版读取，单测检查时间格式及序列化失败时未发送 |
| platform-metering | 计量按序列化字节数预留，通用写入默认值变化会放宽准入 | 对照旧版字节上限，低于所需值 1 字节即拒绝。两种长度的 base64 使用相同图像额度 |

含中文和表情符号的测试请求，旧版预留 4,440，新版默认预留 4,432。新版把 UTF-16 代理对合并写成 UTF-8 字节。仅在计量专用 JsonMapper 关闭 `COMBINE_UNICODE_SURROGATES_IN_UTF8` 后恢复到 4,440，其他组件沿用默认配置。这里测量的是本地预留量，实际模型消耗仍以供应商回执为准。

8 个业务模块的 60 个生产 Java 文件仍引用旧版 databind，暂留 spring-boot-jackson2。共用的 Jackson 注解包继续使用。直接构造脱敏器、日志器或 Kafka 发布器的仓外 Java 调用方须调整 ObjectMapper 类型并重新编译。本批未变更 HTTP 接口、数据库或部署参数。若出现兼容问题，整批回退共享组件及其调用方的迁移提交并重新构建，无需回迁数据。

### GoldenCase v3.5 的独立验收

[v3.5 清单](../qa/coding-agent-golden/manifest-v3.5.json) 保持 50 项，独立行为验收由 14 项增至 17 项。默认 v2 不变。只检查编译无法发现以下三种行为变化。

| 历史修复 | 验收方法 | 缺陷对照 |
| --- | --- | --- |
| 90fea9e | 交换客户端注册顺序，验证默认、仅开级联、仅开 RAG 三种组合 | 恢复原条件后客户端或入口选择错误 |
| e7ce0d7 | 隐藏 H2、关闭图谱，要求内存查询可启动且无 DataSource | 恢复自动装配后找不到数据库驱动 |
| fffa859 | 经 Spring 配置及查询入口将关键词权重从 1 调到 0.25 | 去掉乘法后得分仍为 0.8，预期为 0.2 |

隔离回放时，前两项还原修复前逻辑，第三项保留签名并删除权重计算。三组修复版均得 100 分，各缺陷版均得 75 分且有一项 JUnit 断言失败。分数用于验证评分器能否检出这些回归，未执行模型评测。复现旧报告时，plan、run 和 report 统一指定归档的 [v3.4 清单](../qa/coding-agent-golden/manifest-v3.4.json)。

### 本地验证结果

从 Git 索引导出干净副本，依次执行 Maven 的 test-compile、test 和 `-Dmaven.test.skip=true package`，26 个模块成功，1,739 项通过、29 项条件跳过。另行执行 `mvn -pl platform-eventbus -am -Pkafka-it test` 和 `python3 deploy/test-channel-delivery.py`，分别通过 2 项和 5 项。agent-service、knowledge-service、conversation-service 的打包产物在隔离配置下启动，存活端点均返回 HTTP 200 和 UP。该检查未验证生产外部依赖连通性。

v2 及 v3.0 至 v3.5 的清单校验与历史审计、43 项 Node 测试、Java 代码图谱测试、供应链配置、可观测性配置及 MyBatis 边界检查通过。下一步按业务模块对照旧版协议，继续为余下 33 项补充独立验收。

## 第九批执行计划与技术评审

### 迁移顺序与收益

第八批已迁移共享 JSON 处理。第九批先检查业务模块对旧解析器的直接引用，再对照跨版本读写、异常和签名，最后回放历史缺陷并跑全仓门禁。优先选择能用本地替身或隔离实例验证的四个服务。

这四个服务原来同时使用 Boot 4 的 Web JSON 和旧版业务解析器。单独调整 Web 配置无法覆盖手工解析的流式响应、缓存条目及回调。将十个生产文件迁到 Jackson 3 后，四个服务不再直接引用旧版 databind。仓内仍有 50 个生产文件使用旧版，分布在知识服务 22 个、渠道服务 12 个、互操作服务 9 个、异步任务服务 7 个。保留兼容依赖，本批没有缩减运行包体积的目标。

| 服务 | 需要防止的回归 | 改动与验证 |
| --- | --- | --- |
| agent-service | DAG 重规划丢失上轮计划，或 MCP 将非法工具名隐式转换为字符串后分发 | 调整序列化异常类型。工具名限定为非空字符串，null、数值、布尔、对象、数组均在调用前拒绝。合法工具参数及缺省空对象继续按原协议处理 |
| conversation-service | 滚动升级期间旧缓存无法读取，或影子流把数字当文本 | 经缓存读写入口用两代解析器双向验证问题、浮点向量和回复。保留 SSE 序号与文本类型校验 |
| voice-service | 语音请求中的换行、引号、表情变形，解析异常丢失调用阶段 | 回环 HTTP 服务验证转写、空值和合成请求。百炼适配器显式捕获 JacksonException，畸形 JSON 仍保留供应商和操作名 |
| workflow-service | 工作流通知可解析但签名失效 | 用旧解析器检查新回调的实例、租户、状态和回复，用接收端实际收到的原文验签，避免重编码改变签名输入 |

旧调用方若把数字等当作 MCP 工具名，需要改传字符串。直接构造相关 Java 类的仓外代码需更新解析器类型并重编译。未变更缓存键、表结构、HTTP 路由和签名算法。跨版本读写或验签失败时暂停上线，回退业务迁移提交并重建四个服务，可保留已有缓存和上一批共享库。

### GoldenCase v3.6 的独立验收

[v3.6 清单](../qa/coding-agent-golden/manifest-v3.6.json) 将独立行为验收从 17 项增至 20 项，总数仍为 50。只跑候选提交自带的测试，可能遗漏能编译且字段类型正确的语义错误。下列对照每次只改一处生产逻辑，保留原有方法签名和测试。

| 历史修复 | 验收边界 | 对照变更 |
| --- | --- | --- |
| 2ebf09c | 从 ReAct 决策入口向回环服务发送请求，检查 JSON 模式、含引号的决策文本及普通聊天默认行为 | 决策入口改用普通模型，报文缺少 json_object |
| 2eeb78f | 模拟图片服务，核对原始字节对应的 Base64、说明、OCR 文本及 HTTP 500 降级 | 将说明误填到 OCR 字段 |
| d552818 | 检查工作流回调的头部优先级、空白回退、嵌套回复和目标路由 | 消息体实例号覆盖头部标识 |

隔离工作树的三个修复版均为 100 分，三个对照版均为 75 分，低于 80 分阈值。每个对照均实际运行一次独立测试，出现一次断言失败、零执行错误。该结果衡量这三种缺陷的检出能力。未对真实模型执行评测。对比旧报告时统一使用 [v3.5 归档](../qa/coding-agent-golden/manifest-v3.5.json)，默认 v2 保持不变。

### 第九批验证与限制

- Git 索引副本运行 Maven test-compile、test、package，26 模块成功，1,743 项通过、29 项条件跳过。另以 flowable-it 配置运行工作流幂等和终态发件箱原子性测试，10 项通过。
- 开发共享 Redis 拒绝现有项目凭据，未修改共享账号或权限。为集成测试增加本机端口参数，默认仍为 46379。另用本地 Redis 7 镜像、随机端口和临时凭据运行最终版本的 RedisSemanticCacheStoreIntegrationTest，4 项通过，实例已停止。验证覆盖缓存行为，共享实例认证仍待环境维护。
- agent-service、conversation-service、voice-service 的 JAR 在隔离配置下启动，存活端点均返回 HTTP 200 和 UP。语音功能显式开启并指定回环地址。未连接真实语音供应商，未做生产 MySQL 联调。
- v2 和 v3.0 至 v3.6 全部清单校验及历史审计、43 项 Node 测试、Java 代码图谱、供应链配置、可观测性配置和 MyBatis 边界检查通过。

## 第十批执行计划与技术评审

### 异步任务、渠道和互操作的 JSON 迁移

先回放旧数据和确认错误协议，再验证隔离数据库、消息代理和打包服务，最后执行历史对照和全仓门禁。三个服务中共 28 个生产文件原先直接引用 Jackson 2。改用 Boot 4 的 Jackson 3 后，这些文件与 Web 层采用同一代类型，减少双重装配，并将异常转换限制在对应的输入边界。知识服务仍有 22 个生产文件直接引用旧版，暂留兼容依赖。

| 服务 | 迁移风险 | 实施与验证 |
| --- | --- | --- |
| async-task-service | 滚动升级时中继与生产者可能版本不同 | 新中继读取旧版生成的事件。用旧版读取新版 JDBC 事务发件箱，核对事件号、结果和 ISO 时间；终态重复更新仍只有一条记录 |
| channel-service | 摘要取决于序列化文本。字段顺序、转义或空值变化会让重试被判为冲突 | 保持出站 Map 按键排序。用旧版构造飞书、钉钉入站记录和已发送回调，覆盖空值、嵌套字段、斜杠和表情。重放后入站仍为一条，已发送回调不会再次外发 |
| interop-service | Web 请求树与业务解析类型不同。参数错误可能误报内部故障，旧上下文可能失去版本和时间信息 | 流式与普通消息共用参数校验。用旧版数据读取 A2A 状态，检查提交给 Redis 脚本的版本参数，新记录可由旧版反序列化 |

**错误复现与修正。** 用 MockMvc 向 `POST /interop/a2a` 发送 `{"jsonrpc":"2.0","id":"007","method":"message/send","params":{"message":"invalid"}}`。迁移初版中，Jackson 3 的 MismatchedInputException 越过了原有的 IllegalArgumentException 分支，实测返回 -32603。现在仅在参数转换处将结构错误映射为 -32602，返回稳定提示。对 message/send 和 message/stream 分别用字符串 "007" 和整数 7 验证，响应保留原 ID 类型，不回显测试输入或 Java 类型。

**边界与回滚。** 旧数据按现有结构读取，无需改表、重算摘要或清空去重记录。仓外 Java 调用方需更新解析器类型，直接创建 A2aController 时改用两个服务参数。发现旧消息无法读取、重放冲突或错误码回归时，暂停切换并回退 926ee4b，重建三个服务。外部发送结果未知的记录继续人工核对，避免盲目重投。

### GoldenCase v3.7 的独立验收

[v3.7 清单](../qa/coding-agent-golden/manifest-v3.7.json) 在 50 项历史任务中启用 23 项独立行为验收，默认 v2 保持不变。以下对照在隔离工作树逐项执行，修复版均为 100 分，各自只改一处逻辑的缺陷版均为 75 分。每个缺陷版有一次 JUnit 断言失败，零执行错误。

| 历史提交 | 验收方法 | 注入的缺陷 |
| --- | --- | --- |
| a6b3f16 | 连扫两次超时任务，检查新任务、工作流、调度上下文和事件续读 | 移除任务类型过滤 |
| 43c9f68 | 对照 Agent Card 和工具清单，验证缺参、未知工具、异步 DAG 路由与回调地址 | 将 DAG 调用发给普通异步执行器 |
| 1437a04 | 模拟飞书 Webhook，核对地址覆盖、文本结构、缺少地址和上游 500 | 把消息类型从 text 改成 post |

**历史构建修正。** 43c9f68 的父 POM 声明了当时尚不存在的 eval-service 和 edge-gateway。首次回放两版均为 75 分，Maven 未启动 JUnit，这组数据不能判断代码行为。评分器对该用例、固定 baseRef、目标模块及 `-f harness-interop.xml` 组合，在临时副本独占创建聚合入口，加载 platform-protocol、platform-security、platform-observability 和 interop-service。原父 POM 继续提供依赖和插件。候选目录不写入，同名文件存在时拒绝覆盖。评分仍要求实际执行独立测试且无跳过。旧报告可统一指定 [v3.6 归档](../qa/coding-agent-golden/manifest-v3.6.json) 回放。

### 本批验证

- 从 Git 索引导出独立副本，26 个 Maven 模块编译、测试、打包通过。默认套件通过 1,748 项，条件跳过 29 项。
- 使用本地临时 MySQL 和 Kafka 执行 `deploy/test-channel-delivery.py`，通过 6 项。另用临时 MySQL 执行 InboundInboxStoreTest，通过 12 项。包含默认套件的重复用例，不能直接累加。
- 三个服务以隔离内存配置运行 JAR，存活端点均返回 HTTP 200 和 UP。A2A 状态以 Redis 客户端替身检查序列化和脚本参数，未验证真实 Redis 并发执行。
- v2 和 v3.0 至 v3.7 的清单及历史审计、44 项 Node 测试、Java 代码图谱、供应链配置、可观测性配置和 MyBatis 边界检查通过。未使用真实模型或外部聊天渠道。

## 第十一批执行计划与技术评审

### 为什么现在移除 Jackson 2 自动装配

第十批结束后，知识服务仍有 22 个生产文件直接使用 Jackson 2。共享安全模块为此向下游传递 spring-boot-jackson2 和旧版序列化依赖。升级时要同时维护两套解析器及其异常、时间和空值行为，测试也可能因为额外注册旧 Bean 而掩盖装配错误。

本批先迁移知识服务的持久化、解析子进程、搜索和同步代码，再删除共享安全模块对旧装配、databind 和 jsr310 的直接依赖，最后用历史数据、隔离 Redis 和实际打包产物检查兼容性。保留两代共用的 Jackson 注解。异步任务、渠道、互操作、知识模块的旧时间模块显式限定为测试依赖，供跨版本读取对照使用。第三方库仍可携带旧版实现，不能据此宣布所有 Jackson 2 二进制依赖已经消失。

### 迁移风险与验证

| 边界 | 复现或风险 | 处理方式及收益 |
| --- | --- | --- |
| 文档注册表和增量知识源 | 旧数据允许缺少 deleted。新版默认拒绝为空的原始布尔类型，Redis 旧文档与 HTTP 增量页均重现读取失败 | 仅这两个字段沿用默认 false。显式删除仍生效，缺失信息不推断删除。分页读取器单独禁止小数转整数，空版本号和小数版本号均拒绝 |
| Redis 清理进度 | 旧记录缺字段、时间表示或 JSON 键序不同，重新序列化得到的字符串可能与库中不同 | 再读一次 HGET 比较完整 DocumentInfo，再由 Lua 原子核对刚读出的原文和进度。代价是每次提交多一次 Redis 读取。首次推进成功，重复推进以及同版本元数据变化均拒绝 |
| 元数据和写入批次 | 表情符号的 UTF-8 写入策略会改变预算边界，两处独立计量容易漂移 | 共用计量函数，局部保留旧代理对转义。按旧版算出的整文和批次上限允许通过，分别减少 1 字节均拒绝 |
| 预处理快照与幂等 | 旧快照可能包含数字时间戳，改写后会改变对象摘要 | 先验证存储原文的摘要，再读取。新旧读写器交叉验证时间、元数据和向量。质量与运维请求的 SHA-256 与旧版样本一致 |
| 解析子进程和搜索 | Jackson 3 异常不再属于 IOException。无效结果可能绕开已有错误分类 | 明确限制嵌套深度 32、单字符串长度 16 Mi 字符，拒绝未知字段和尾随数据，解析失败仍归入 PROCESS_FAILED。ES 适配器继续沿用 UncheckedIOException |

**真实 Redis 并发验证。** 使用本机已有 Redis 7 镜像、随机回环端口和临时账号。A2A 两个仓储实例同时以版本 1 更新旧版记录，只有一个成功。旧版本重试被拒绝，旧解析器能读取胜出的版本 2，过期时间在约定范围内，其他租户不可见。另验文档注册表的版本提交、墓碑、扫描和清理。可在隔离实例设置 A2A_REDIS_TEST、DEV_INFRA_SMOKE、GC_REDIS_TEST 为 true，提供 LC4J_REDIS_PASSWORD 与 GC_REDIS_PASSWORD，使用 `-Dtest.redis.port` 指定端口。测试仅清理随机命名空间，不需要修改共享实例的 ACL。

**防止回退。** `deploy/test-supply-chain-config.sh` 检查模块 POM 和生产 Java 源码，禁止重新引入旧自动装配和直接引用旧版 core、databind、datatype。临时副本分别加入旧依赖和旧 import，检查均按预期失败。该检查不覆盖第三方传递依赖，仍须核对 SBOM 和打包产物。

### GoldenCase v3.8 的独立验收

[当前清单](../qa/coding-agent-golden/manifest-v3.json) 将 50 项历史任务中的独立行为验收从 23 项增至 26 项。默认 v2 不变，旧报告使用 [v3.7 归档](../qa/coding-agent-golden/manifest-v3.7.json)。三个历史修复版均为 100 分，对应缺陷版均为 75 分。每个缺陷版均执行到独立 JUnit 断言，未将构建错误计作检出。

| 历史提交 | 验收方法 | 对照缺陷 |
| --- | --- | --- |
| 9795d9c | H2 中重建图存储实例，按含下划线的来源前缀删除，检查其他租户、相似来源和重复删除 | 省略 LIKE 字面量转义 |
| ce04c56 | 校验图片数据 URI、文字说明、OCR 和空输入，检查纯 OCR 内容能否独立入库准备 | 用图片说明覆盖 OCR 文本 |
| 8a6ae7f | 经过过滤器检查四个角色的查询、摄取与健康探针，核对 HTTP 状态及过滤链是否继续 | 后台执行角色错误放行业务请求 |

### 验证结论与回滚

在隔离的源码快照上完成 26 个模块的 Maven 编译、测试和打包，1,753 项通过，31 项按条件跳过。单独启用隔离 Redis 后 8 项聚焦测试通过，嵌入式 Kafka 另验 2 项。Coding Agent 的套件校验、清单校验、仓库审计、44 项 Node 测试、Java 代码图测试，以及供应链、可观测性和 MyBatis 边界检查均通过。

检查 17 个可执行 JAR，均无 spring-boot-jackson2 和 jackson-datatype-jsr310。其中 16 个仍包含 Jackson 2 databind。依赖树确认 jjwt-jackson 0.12.6 仍依赖 jackson-databind 2.21.8，直接全局排除会影响 JWT 的 JSON 处理，暂时保留。知识、认证、智能体、异步任务、渠道、互操作、对话、评测和语音服务在本机隔离配置下启动，存活探针均返回 HTTP 200 和 UP。探针只能验证进程启动，未验证生产流量或共享基础设施。

HTTP 路由和 Compose 配置不变。直接向 Java 构造器传入旧 ObjectMapper 的调用方需要改用新版类型并重新编译。若灰度期间出现时间戳偏移、摘要不一致或清理进度异常，暂停受影响的写入与清理任务，回退迁移提交 0e1171f 的代码和依赖，重新打包，复核旧快照和版本进度后恢复。保留原始记录，禁止通过清空 Redis 消除冲突。

## 第十二至二十一批性能改造计划与技术评审

本轮以 9db92cb 为基线。先修复会影响答案归属的问题，再减少可证明重复的计算。评估收益时，分别记录检索调用次数、组件耗时和用户请求耗时。

| 批次 | 方案与验收 | 本轮状态 |
|---|---|---|
| 12 | 建立可独立复跑的 Redis 组件基线，校验分页结果并输出分位数 | 已完成组件实验，对话 HTTP 基线见第 21 批 |
| 13 | 隔离会话和历史快照，禁止个性化对话复用租户答案 | 已完成 |
| 14 | 共享答案如需恢复，限定公开无状态 FAQ，绑定知识和权限版本，覆盖撤权、删除、通知丢失和乱序 | 暂缓，当前对话无需依赖失效通知保证正确性 |
| 15 | 同一次检索复用完全相同文本的向量，仍逐分区过滤 | 已完成，可独立于 14 验证 |
| 16 | 文档分页引入 Redis 有序索引，先验证旧数据回填、并发更新、同时间排序和授权后总数 | 已完成，按配置启用 |
| 17 | 网关限流评估响应式 Redis，核对事件循环阻塞、超时行为和原子计数 | 已完成组件验证 |
| 18 | 传播请求截止时间，验证客户端取消后下游任务与连接能释放 | 已验证并行召回和流式取消信号，远端连接释放待实测 |
| 19 | 根据命中率评估本地与分布式两级缓存，先测版本一致性和故障降级 | 已完成公共能力目录验证 |
| 20 | 检查 Agent HTTP 客户端复用，测连接池等待、连接数和租户身份隔离 | 已完成 interop 到 AgentScope 的单机验证 |
| 21 | 固定数据集与并发度，比较端到端 P50、P95、错误率和模型调用量，多轮稳定后再设回归阈值 | 已验证对话 HTTP 链路，延迟阈值待稳定 |

### Redis 基线如何复测

本机准备 Java 21、Maven、Docker 和已有的 `redis:7-alpine` 镜像。仓库根目录运行 `bash tools/performance/redis-baseline.sh`。脚本使用独立容器和随机回环端口，不拉取镜像，不连接业务 Redis。每档预热 20 次，单线程采样 60 次，升序取第 30 和 57 项。缺少任一场景的三档输出会失败。

| 组件 | 记录数 | 首轮 P50 / P95（毫秒） | 复测 P50 / P95（毫秒） |
|---|---:|---:|---:|
| 旧语义桶查找 | 10 | 15.04 / 66.24 | 1.32 / 1.77 |
| 旧语义桶查找 | 100 | 15.61 / 44.80 | 4.08 / 14.03 |
| 旧语义桶查找 | 1,000 | 106.59 / 421.34 | 10.36 / 36.06 |
| 文档首页 | 100 | 4.72 / 23.47 | 2.27 / 2.99 |
| 文档首页 | 1,000 | 21.91 / 50.79 | 5.55 / 42.32 |
| 文档首页 | 10,000 | 65.93 / 344.95 | 32.53 / 59.90 |

两轮测量运行相同组件逻辑，机器负载未控制，差值不能归因于改造。语义桶计时从已有查询向量开始。文档用合成数据直接填充旧 Redis Hash，调用 `DocumentService.listPaged(false, 1, 20)`，校验总数、页长和首条 ID，不含文档授权与 HTTP。即使只取 20 条，读取和排序全量记录的代价也随集合增大。下一批需分别验证旧 Hash 和新索引，避免只测新写入数据。

### 为什么调整答案缓存与记忆键

原实现对相似问题直接返回同租户答案，跳过当轮检索和生成。回归实验中，第二个用户拿到了第一个用户的回复。单独禁用该缓存仍会让使用相同 chatId 的用户共享短期历史。缩短桶 TTL 也无法区分用户。

同步对话现在绕过旧答案桶，保留清理接口。同步、流式、自动路由、画像对话与影子历史统一按可信租户、用户和会话号定位窗口。各段独立编码，避免分隔符碰撞。内存画像用结构化所有者键。测试验证两名用户使用 default 连续三次同问分别拿到预设的三次生成结果，执行三次检索增强，未写回旧桶。该方案减少一次旧缓存查找，但原本可命中的请求会重新生成，延迟和模型费用可能上升。多个终端若共用同一服务身份和会话号，仍视为同一会话。

### 为什么只在检索请求内复用向量

原逻辑在每个分区重新向量化全部查询变体。现在 `VectorRetrievalSource.retrieve` 使用方法内映射，按非空原文复用 `embed(String)`，避免批量文档编码与查询编码的前缀差异。保留分区、类目过滤、原始召回顺序和重复变体权重。请求结束即释放，无跨用户缓存或失效协议。

本地计数模型四个不同变体，单库保持 4 次，租户库加公共库从 8 次降至 4 次。回归用例包含三个非空变体、其中一个重复，双库从 6 次降至 2 次，仍执行 6 次分区查询。第二次请求重新计算。这些数字只描述查询编码调用，未测线上延迟或账单。

### 验证与发布边界

`mvn -B -fae -pl conversation-service,knowledge-service -am test` 共 960 项，938 项通过，22 项按条件跳过。加强断言后复跑 7 个测试类，38 项通过。两轮 Redis 组件实验均完成。工程工具套件及清单审计、44 项 Node 测试、Java 代码图测试与 27 项跨仓契约校验通过。

HTTP 和 Compose 契约不变。自定义 Java 历史读取器须增加 userId 并重新编译。切换前排空旧对话实例，避免混跑。旧短期键缺少所有者，升级后从空窗口开始，不自动回填，不清库。长期画像表不变。观察每请求模型调用量、延迟和错误率。向量优化可单独回退 7a10926。对话服务只回退至保留用户隔离的构建，否则先停止受影响入口，禁止直接恢复旧键或租户答案复用。

## 第十六批技术评审与执行记录

### 为什么用有序索引

原分页接口每次调用 HVALS，传输并反序列化分区内所有文档和墓碑，再过滤、排序、切片。即使只要 20 条，也要处理一万条记录。直接用 HSCAN 无法保持全局排序和准确总数。以毫秒时间作为 ZSET 分值则会合并同一毫秒内的不同上传时刻。

本批保留原 Hash 作为唯一元数据来源。首次访问使用原 Java 比较器排序，按时间降序、空时间最后、同刻 ID 升序生成整数排名。Redis ZSET 只存排名和文档 ID，额外保存一个状态成员。后续请求在一次 Lua 调用内计算总数和边界，通过 ZRANGE 和逐项 HGET 取回本页。热查询复杂度为 O(log N + size)，返回元数据数量最多为请求页大小，接口上限 100。跨页请求之间仍允许发生写入，不承诺跨请求快照。

### 一致性与适用范围

- 冷请求先领取唯一构建令牌，再从旧 Hash 读取。每批最多写入 256 个 ID，只有令牌仍然有效才继续。全部完成后将令牌替换为就绪标记。构建超时 60 秒，就绪索引保留一小时。其他并发冷请求使用原全量路径，仍有重复读和排序成本。
- put、commitVersion、retireVersion 和 remove 在原写入脚本内先失效索引。并发旧构建无法复活已失效的顺序。发现页内 ID 缺失或已退役时丢弃索引并重建。GC 扫描仍只覆盖原文档键。
- 公共库及关闭文档授权的普通库可使用索引。shadow 和 enforce 下的普通库继续全量判权，防止提前切页影响审计与可见总数。不缓存授权结果。
- 额外空间为每个已访问分区 O(N)。写后第一次查询仍需 O(N log N) 排序并回写索引。频繁写入、冷租户较多或 Redis 内存不足时建议保持关闭。
- 配置 `RAG_DOCUMENT_PAGE_INDEX_GENERATION` 默认空，保持原行为。多键脚本仅面向单机 Redis。旧写入方无法失效新索引，各实例混用不同代号或直接写 Hash 也会导致顺序或总数过期。启用、停用和换代见[操作步骤](../对话与检索/rag-guide.md#文档分页索引)。无数据库迁移，无需清库。

### 实验与结果

运行 `bash tools/performance/redis-baseline.sh`。同一独立 Redis、同一组合成旧 Hash，依次测量原路径、首次构建以及已就绪索引。首页 20 条，每条热路径预热 20 次、采样 60 次。冷构建只测一次，包含返回当页。实验覆盖组件和本地 Docker 通信，不含 HTTP、外部授权或生产并发。

| 分区文档数 | 原路径 P50 / P95（ms） | 首次构建（ms） | 索引就绪 P50 / P95（ms） |
|---:|---:|---:|---:|
| 100 | 9.23 / 29.75 | 69.85 | 2.37 / 4.75 |
| 1,000 | 14.37 / 41.76 | 89.86 | 3.23 / 11.33 |
| 10,000 | 64.72 / 289.25 | 231.17 | 1.32 / 1.69 |

表中数据来自最终代码单独复测。早期试跑与其他工程校验并行，100 条时原路径和索引 P95 分别为 32.97 和 90.73 ms，10,000 条时分别为 701.85 和 3.38 ms。两轮负载不同，最终代码还增加了页内墓碑检查。小集合收益不稳定，不能据此承诺线上加速倍数。大集合稳定减少的是每次返回的文档数，万条首页由 10,000 条降到 20 条。

改造前 9 项分页单测与 1 项真实 Redis 特征测试通过。改造后独立 Redis 实验验证旧 Hash、相同和纳秒级时间、空时间、跨批末页、租户、空集合、墓碑恢复、四条写路径、并发回填失效、shadow 审计和 enforce 可见总数。知识服务及上游模块执行 `mvn -B -fae -pl knowledge-service -am test`，769 项通过，16 项按条件跳过。Compose 渲染、供应链与可观测性配置检查、工程工具审计、44 项 Node 测试和代码图测试通过。

## 第十七批技术评审与执行记录

### 为什么替换网关的同步限流调用

原 `EdgeRateLimitFilter.consume` 在返回 Mono 前调用 `StringRedisTemplate.execute`。同一个 WebFlux 事件循环需要服务多个连接，等待 Redis 时会连带推迟其他请求。把调用包进延迟执行的 Mono 仍会阻塞订阅线程。把同步操作迁移到工作线程需要额外管理线程和排队容量。当前网关已经具备响应式 Redis 客户端，因此直接用它执行原 Lua，无新增服务、依赖或线程池。

### 改造边界

1. 平台共享库把桶键、QPM、时间戳、Lua 参数和返回值解析集中到 `RedisRateLimiterRegistry.Bucket`。同步入口继续可用，Redis 数据布局、过期时间、补桶和扣减算法保持不变。
2. 网关增加 `EdgeRateLimitDecisions`，订阅后才计算时间戳。Redis 路径通过 `ReactiveStringRedisTemplate` 等待结果。本地桶仍在进程中判定。鉴权顺序、租户和 IP 分桶、429 响应体、Retry-After 与剩余额度响应头保持原契约。直接构造过滤器的 Java 测试需改传判定适配器。
3. 将超时与异常处理限定在 Redis 判定内。超时可能发生在服务端扣减之后，因此不做业务重试。客户端取消会停止等待，不能撤销已提交的命令。下游异常继续向外传播，避免转发两次。
4. 延续故障放行策略，增加不带租户或 IP 标签的计数器 `edge.rate.limit.redis.fallback`。新增默认 1 秒的等待上限，Redis 长尾时可能比旧客户端更早放行，尤其需关注登录和渠道入口。该值是初始运维选择，尚未根据线上分位数校准。配置与回滚见[网关运维说明](../参考/operations.md)。

### 实验设计和效果

改造前在独立 Redis 对原过滤器跑 512 次请求，吞吐量为 782.8 次/秒。为控制机器负载波动，改造后又以同一过滤器分别调用同步和响应式 Redis 客户端。每轮使用一个新容器，两个客户端共享连接工厂和 Lua。同步对照通过方法引用在订阅时执行同步调用。单事件循环、最多 32 个在途请求，每种客户端预热 64 次后测 512 次。每次判定前向同一事件循环投递探针，统计探针从入队到执行的等待时长。复测命令为 `PERF_GATEWAY_ONLY=1 bash tools/performance/redis-baseline.sh`，连跑三轮。

| 轮次 | 同步判定/秒 | 响应式判定/秒 | 同步排队 P95（ms） | 响应式排队 P95（ms） |
|---|---:|---:|---:|---:|
| 1 | 241.0 | 4,554.9 | 329.85 | 4.02 |
| 2 | 549.7 | 3,419.8 | 139.31 | 4.26 |
| 3 | 849.8 | 9,365.1 | 76.03 | 2.97 |

三轮中位吞吐量从 549.7 提升到 4,554.9 次/秒。固定先同步后响应式，JIT、连接预热和本机 Docker 负载均可能影响倍数。实验用模拟交换对象和空下游，只评估过滤器与 Redis 通信。探针延迟不等于 HTTP 响应时间，线上容量需要单独压测。

每轮另对同一桶提交 64 次请求，配额 5，均放行 5 次、返回 59 次带 Retry-After 的 429，故障放行计数为零。随后同步客户端消费同一桶也被拒绝。单测另覆盖延迟订阅、超时取消、连接异常、缺失结果、客户端取消及下游错误。执行 `mvn -B -pl edge-gateway -am test`，145 项通过，2 项 Casdoor JWKS 集成用例按条件跳过。

## 第十八批技术评审与执行记录

### 为什么要替换无限等待

第十七批只限制网关 Redis 判定的等待时间。进入 Servlet 服务后，已有过滤器解析绝对截止时间，出站 HTTP 拦截器会传播该值。但对话访问知识库默认只等 3 秒，传给知识库的预算可能有 30 秒。召回工作线程没有继承请求截止时间，调度线程又在完成队列上无限等待。调用方即使已降级，后续分区检索、向量计算或重排仍可能消耗资源。

### 方案与取舍

1. 在对话服务专用的知识库 RestTemplate 中，写出截止头前将子调用预算限制在父请求剩余时间和正数读取超时之内。沿用平台出站拦截器的本地上限，不增加重试。无论成功或抛错都恢复父上下文。子调用先到期、父请求仍有余额时，维持原有空上下文降级。
2. 并行召回在提交和出队时检查时间。工作线程继承租户、日志上下文和绝对截止时间，退出时清除。每次等候只使用同一截止时间的剩余量，避免多路召回逐个叠加超时。超时返回 504，复用已有 finally 取消未完成任务并清理队列。没有请求上下文的后台调用保留原行为。
3. 查询扩展、向量编码与查库、ES 公共库查询、版本核对、判权、重排以及对话的模型生成、校验和影子观察前设置检查点。结果过期不交付部分召回，不放宽权限过滤。
4. 流式对话在检索后计算 SSE 剩余时间。模型回调恢复并归还执行线程原有的截止时间。连接关闭、容器超时或过期回调均使用现有取消路径，包含迟到的 SDK 句柄。已提交的流通过关闭连接结束，不能再写 HTTP 504。默认入站预算为 30 秒，可能缩短旧版最长 120 秒的流式会话，长生成客户端应显式传递绝对截止时间。

### 实验、边界和回滚

先用旧实现运行新增用例，复现工作线程丢失截止时间、过期任务仍启动、检索过期仍调用模型和 SSE 未继承预算等六处失败。固定一个工作线程、一个队列槽，首个模拟源阻塞 3 秒，第二个源排队，请求预算 500 毫秒。`ParallelRetrievalExecutorTest.expiryInterruptsRunningTaskAndDiscardsQueuedTask` 在改造前用时 3.015 秒且断言失败，改造后聚焦运行用时 0.505 秒，断言 504、首个任务观察到中断、第二个任务未启动、后续请求仍能执行。用例耗时取自 Surefire，不能外推为正常接口的延迟改善。

另外用 MockRestServiceServer 检查上游较短预算不被覆盖、读取上限生效和 I/O 失败后父预算恢复。测试覆盖 SDK 取消句柄、线程复用、过期事件只关闭一次、向量编码后过期跳过查库。未发送真实模型请求。线程中断和 SDK 取消是协作式操作，阻塞中的第三方客户端可能继续占用连接直到自身超时。同步 HTTP 对端断开不一定即时通知应用。持久化异步作业仍按原生命周期执行，不能因发起请求结束自动撤销。

上线观察知识库 504、RAG 降级、正常结束的 SSE 比例和下游在途数。服务间需对时。若合法长请求提前终止，先核对请求头、读取超时和默认预算。需要回滚时恢复 c5256cc 对应的对话及知识服务构建和配套共享库，保留第十七批网关限流与既有入站检查。无数据库、Redis 或 Compose 迁移。

最终执行 `mvn -B -fae -pl conversation-service,knowledge-service -am test`，947 项通过，23 项按条件跳过。工程工具清单与仓库审计、44 项 Node 测试、Java 代码图及 27 项跨仓契约校验通过。

## 第十九批技术评审与执行记录

### 为什么先优化公共工具目录

`InteropToolRegistry` 已有本地 TTL 和 Redis 最近有效快照。原路径在热读取时无需访问 Redis，瓶颈在冷启动与过期刷新。多个线程会同时读取快照、请求 AgentScope 并无条件回写。重启后把没有采集时间的旧快照当作刚更新的目录，其他实例已更新时也无法复用其剩余有效期。

核对 AgentScope 的 `api/routes.py` 后确认，`/agent/capabilities/registry` 返回公共描述符，未按调用者生成个性化结果。当前缓存限定于这份目录。若将来按租户、角色或用户返回不同内容，必须先按可信身份划分缓存范围。用户答案、文档权限、A2A 任务状态、限流和预算扣减均未引入本地副本。

### 方案与取舍

- **实例内合并刷新**。本地快照命中时无锁返回。未命中时一个请求负责刷新，其他请求等待后重新检查，最多等待 30 秒且不超过本次请求剩余时间。等待者超时不取消其他请求的刷新。故障时最多退避一秒，避免连续访问故障依赖。
- **跨实例复用**。保留 Redis 原键中的 v1 JSON 作为最近有效目录。另一个有 TTL 的键保存内容指纹。通过 Lua 一次读取原值、指纹与剩余 TTL，本地以读取前的单调时间为起点，最多复用剩余时长。无证明的旧记录只作回退。内容指纹用于比较字节是否一致，不用于鉴权或推断 revision 顺序。
- **写入冲突**。发布前原子比较读取时的内容指纹和当前有效标记。其他实例已发布时重新读取胜出的目录。已知冲突后重读失败则临时只提供 ping，不将落败的结果写入本地。没有引入跨实例分布式锁，同一时刻多个副本仍可能各发一次发现请求。先成功发布的有效结果获胜，无法用哈希值判定哪个上游版本更新。
- **降级与边界**。Redis 读取失败时仍可在线发现，但缺少比较依据时不写共享快照。持久化失败时使用本地已校验结果。发现失败时沿用最近有效目录，无可用目录则仅返回 ping。正常更新在本地过期后可见，故障期间允许继续使用旧目录，不能依靠目录缓存即时撤销工具权限。

### 实验与效果

在本机运行 `PERF_CAPABILITY_ONLY=1 bash tools/performance/redis-baseline.sh`，使用独立 Redis、32 个同步起跑的调用线程、固定延迟 150 毫秒的发现桩，随后执行 1,000 次顺序读取。测试未访问真实模型或业务数据。

| 指标 | 改造前 | 改造后三轮 |
|---|---:|---:|
| 单实例 32 个并发冷请求触发的发现调用 | 32 | 每轮 1 |
| 1,000 次热读取新增发现调用 | 0 | 每轮 0 |
| 返回正确目录的冷请求 | 32 | 每轮 32 |

在该场景下每轮少发 31 次发现请求，减少约 96.9%。该数字衡量回源次数，不能用作接口延迟或生产命中率。改造后的计数器断言覆盖 1 次在线发现、1,031 次本地复用以及新实例 1 次 Redis 命中。真实 Redis 实验还覆盖慢实例冲突、旧实例改写、短 TTL 到期和损坏 JSON 恢复。两实例竞争由测试控制先后顺序，没有模拟多机网络分区。

`mvn -B -fae -pl interop-service -am test` 共 171 项通过，1 项 A2A Redis 测试按条件跳过，已用独立 Redis 补跑通过。另有工具清单校验与仓库审计、44 项 Node 测试、Java 代码图和 27 项跨仓契约检查通过。

### 上线与回滚

现有 Redis 模式自动使用共享快照，内存模式只合并实例内刷新。无新增依赖或数据库迁移。上线前确认 Redis 旁键权限，按[运维说明](../参考/operations.md)观察四类查询增量。混跑期间旧实例仍可直接覆盖原键，完成升级前不保证所有写入方执行条件发布。需回滚时恢复 70984af 的 interop-service。旧版可直接读取原键，旁键会自行过期，无需清库或切换 A2A 状态存储。

## 第二十批技术评审与执行记录

### 为什么单独调整 AgentScope 客户端

在基线 `90649de` 上，`HttpAgentInteropClient` 的任务提交和 `HttpAgentCapabilityClient` 的能力发现已经共用一个 RestTemplate。单地址 32 并发时，服务端只观察到 5 个源端口和 5 个同时处理的请求。下游每次用时 120 毫秒，最后一组至少要等前六组完成。建连与读取超时无法限制领取连接前的等待。扩大所有服务的连接池会同时增加其他下游的负载，本批只调整 interop 到 AgentScope 的调用。

### 改造与边界

- 继续使用 Boot 管理版本的 Apache HttpClient 5。由 Spring 销毁请求工厂并关闭客户端。每实例总量与单路由默认均为 16，让 32 个请求能分两批处理，同时保留下游并发上限。SSE 和 push 客户端不变。
- 等待空闲连接默认最多 1 秒。若父请求剩余预算更短，按请求复制配置缩短等待。连接和读取仍分别默认 1 秒和 30 秒。已经发出的请求仍可能超过父请求预算，不能据此承诺全程硬超时。
- 保留共享熔断与并发限制、逐请求签发的 JWT 和 Trace 转发。关闭客户端 Cookie 存储和自动重试。短暂故障可能直接返回调用方，应关注失败率，避免盲目重提任务。
- Python 侧仅做源码核对。Platform 客户端在实例内持有 AsyncClient，BudgetAuthorityClient 在每次预算请求中创建客户端。后者若要复用，需要单独验证事件循环、关闭时机和身份隔离。本批未修改 Python 仓库。

### 可复现实验与效果

```bash
mvn -pl interop-service -am test
mvn -pl interop-service -am -Dtest=AgentHttpPoolBenchmark -Dsurefire.failIfNoSpecifiedTests=false test
```

本机回环 HTTP 服务固定等待 120 毫秒并返回一个字节。先预热一次，再用 32 个虚拟线程同时发 GET，连续三轮。每轮 P95 取耗时升序第 31 项。基线在改造前运行相同负载，使用当时的四参数模板工厂。新版本传入独立请求工厂。未调用模型、数据库或真实 Agent。

| 版本 | 每轮源端口数 | 服务端峰值并发 | 三轮客户端 P95（毫秒） | 成功请求 |
|---|---:|---:|---|---:|
| 90649de | 5 | 5 | 857、874、866 | 96/96 |
| 3555660 | 16 | 16 | 247、247、251 | 96/96 |

三轮 P95 中位数下降约 71.5%。耗时包含连接等待、网络与服务处理，未单独采集租借耗时。增益来自允许更多请求同时到达下游。真实模型延迟、限流和多副本竞争需要另测。

`AgentHttpPoolTest` 将容量压到 1。占满连接后，第二次请求分别受 150 毫秒本地上限和 200 毫秒父预算约束，在到达服务端前因连接租借超时退出。首个请求完成后再次调用成功。另验证读取超时、非法配置，以及两个租户和匿名请求复用同一源端口时 JWT、Trace 和 Cookie 隔离。模块及依赖 176 项通过，条件跳过的 Redis 集成测试在隔离 Redis 中补跑通过。

### 调参与回滚

先按实例数乘以 `INTEROP_AGENT_POOL_SIZE` 估算下游连接峰值，再观察连接租借超时、下游 429、5xx 和 P95。若下游饱和，先将连接数降至 5 并重启 interop。若仅短暂排队且下游仍有余量，可调整 `INTEROP_AGENT_POOL_ACQUIRE_TIMEOUT`。恢复原 Cookie、重试和等待策略需回退代码提交 `3555660`。无数据迁移。

## 第二十一批技术评审与执行记录

### 为什么增加对话 HTTP 基线

前几批分别测了 Redis、目录刷新和连接池。单看组件耗时，无法判断请求是否真的经过了授权、检索和模型生成。尤其是知识库失败时，对话仍可能返回 HTTP 200。若仅记录状态码，返回缺少依据的答案也可能让 P95 降低。本批将响应内容、下游调用量与耗时放在同一次实验中校验，保留原有组件基线用于定位瓶颈。

### 复测方法

在仓库根目录使用 JDK 21 运行。常规测试只跑统计与校验逻辑，耗时实验需要显式指定。

```bash
mvn -pl conversation-service -am -Dtest=ChatHttpBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false test
mvn -pl conversation-service -am -Dtest=ChatHttpBenchmark -Dsurefire.failIfNoSpecifiedTests=false test
```

- [ChatHttpBenchmark](../../conversation-service/src/test/java/com/lrj/platform/conversation/ChatHttpBenchmark.java) 在回环随机端口启动真实 Spring Boot 对话服务。客户端携带临时签发的内部 JWT 调用 `POST /chat`，经过身份校验、知识查询、提示词组装、LangChain4j 客户端和响应处理。记忆与预算使用内存实现，关闭历史改写、画像、路由、级联、接地检查和影子请求。
- 知识库与模型是本地 HTTP 测试服务，分别等待 10 和 40 毫秒。知识库验证出站 JWT，按租户与问题返回不同证据。模型检查提示词中的问题和证据，返回对应标记。客户端再检查租户、用户、会话和答案。全程无需真实模型密钥。
- 4 道虚构问题 × 2 个租户 × 6 次重复，每组 48 个独立会话。每次启动先跑 8 个预热请求，排除 `CHAT round=0`。随后交替运行 1 和 8 个客户端线程，各 3 轮。客户端不重试，5 秒超时。
- 从客户端发起 HTTP 请求计至完整收包，不含线程池等待和 JWT 生成。对正确结果按耗时升序取第 ⌈百分比 × 样本数⌉ 项。超时、非 200、无效 JSON 或内容不匹配都计入错误率。每组先打印 `CHAT` 统计，再断言零错误、检索和模型调用总量各等于请求数。总量校验无法定位一次漏调与另一次重复调用互相抵消的情况。

### 本机实测与决策

以 `84b869a` 的业务代码为基线，独立启动 3 次，每种并发各有 9 轮。下表取各轮分位数的中位数，范围为各轮 P95 的最小值到最大值。

| 客户端并发 | 请求数 | P50（ms） | P95（ms） | P95 范围（ms） | 错误率 | 检索 / 模型调用 |
|---:|---:|---:|---:|---:|---:|---:|
| 1 | 432 | 62.36 | 74.33 | 68.84–92.58 | 0% | 432 / 432 |
| 8 | 432 | 63.39 | 79.15 | 70.99–107.19 | 0% | 432 / 432 |

并发升至 8 时，P50 中位数增加 1.03 毫秒，P95 中位数增加 4.82 毫秒。组间差异小于同组跨轮波动，不能据此归因于某个组件。暂时只对正确性和调用总量做硬性检查。后续在固定资源的执行机上对基线和候选版本交替复测，确认自然波动后再选延迟阈值。

本次覆盖对话服务 HTTP 入口到响应，未经过 edge-gateway、真实检索引擎、外部模型或 Redis。结果用于重复比较同一负载下的 Java 调用开销，不能用于生产容量承诺或推算上一批连接池改造的收益。仅新增测试，停跑手工基线无需改动服务配置。需要移除时可回退 `ae68b90`。

## 多租户内存检索基准

在 Java 21 下单独执行三次，每次启动一个 Maven 进程。

```bash
mvn -pl knowledge-service -am test -Dtest=TenantRetrievalBenchmark -Dperf.tenant=true -Dsurefire.failIfNoSpecifiedTests=false
```

同机对比以 `17c6f62` 加同一基准类为起点。表中各项分别取三次运行的中位数。写入预先构造好 8192 个片段，均分给四个租户，每轮新建镜像，预热 3 批后测 9 批。分配量只统计写入线程在 add 期间分配的字节。

| 指标 | 逐条复制 | 分区批量快照 |
| --- | ---: | ---: |
| 单批写入 ms | 5.528 | 1.327 |
| 单批分配字节 | 33,718,864 | 200,736 |
| 查询 P50 ms | 2.920 | 2.129 |
| 查询 P95 ms | 6.934 | 5.438 |
| 查询 P99 ms | 9.134 | 9.637 |

混合负载使用本地哈希向量模型、内存向量库和关键词分支。每租户 512 个基础片段，四个租户各有一个读线程，另一个线程每轮交替向关键词镜像追加和删除 256 个片段。预热 20 轮后记录 400 次查询，每次检查租户、五条命中及文档归属。P99 波动较大，无法据此认定尾延迟有改善。该基准不覆盖外部模型、网络、持久化索引或线上容量。
