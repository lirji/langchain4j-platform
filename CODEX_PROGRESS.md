# Codex Progress
## 2026-12-29 · 非生产新入库默认 v9

从 a24de00 在 feat/default-v9-chunking 修改普通文本、同步文件和异步文件的默认分块。使用 v9 整文规划，普通索引继续保留表头行锚、代码空白还原及父文。设置 RAG_INGESTION_PROCESSING_VERSION=knowledge-structured-v8 可显式回退。已绑定快照不重算，历史索引不迁移。生产自动选择 v8，受管归档和路由不自动启用。见[可靠入库](docs/对话与检索/可靠入库接入.md#新入库默认版本)。

Maven knowledge-service 及上游测试通过，知识服务 830 项中 30 项条件跳过，默认值、回退和生产拒绝的 3 项配置测试通过。三套 Compose 的默认与回退渲染以及生产切换、运行加固、迁移和供应链配置检查通过。没有部署或切换常驻服务。

## 2026-12-29 · Chunking v9 第十七批隔离验收

从 f0a71c0 在 feat/v9-managed-authority 接入 Casdoor 网关意图、后台分角色 HTTP 授权和 JDBC 过期租约接管，默认关闭。合成身份联验中，对照完成登记，向量写后调岗的任务转人工并保留准备快照。补充可选单次 GPT 引用检查，隔离 ES 启动探针重试上限改为 180。[可靠入库接入与迁移](docs/对话与检索/可靠入库接入.md)记录角色、密钥边界与只读回执命令。管理端 Redis 核对、CLI、网关与安全模块通过。真实组织、来源身份、历史授权、原子关系写、独立审批与留存仍待验。禁止开启管理提交或解封。未更新常驻实例，默认 v8，v9 生产 HOLD。

## 2026-12-28 · Chunking v8 首批实施

从 15a6068 在 feat/chunking-integrity 实现字素窗口、隐藏内容过滤、结构化父子切片、分区融合、按需上下文、编辑权复核与快照兼容校验。[格式边界](docs/对话与检索/知识库文档支持范围.md)与[查询和迁移说明](docs/对话与检索/可靠入库接入.md)已同步。知识库、会话与依赖测试共 1077 项，跳过 30，失败及错误为 0。补充同名章节隔离和合并公式告警后定向复验 70 项通过，含隔离真实 ES。未迁移索引、切换生产或验证模型与硬件。

## 第三十九至六十八阶段 · 多任务与知识运营
基线 88ecd21，分支 feat/product-workbench。实现 dfe5258、ab2101a、4bd1845，覆盖标签、表格、对话、模型对比、知识运营、统计、审计和多端布局。会话、知识及上游 Maven 995 项通过、24 项跳过，分派版本校验补测 14 项通过。前端 665 项测试、类型检查、构建和模拟 Chrome 回归通过。本机更新会话服务、知识服务和前端。范围与数据限制见[交付与扩展](docs/平台工程/企业工作台交付与扩展.md)。

## 第二十九至三十八阶段 · 运营工作台
基线 51a220c，分支 feat/workspace-operations。完成首页与提醒、列表和抽屉、配置与知识运营、部门和智能体统计、搜索与偏好。前端类型检查、660 项测试、生产构建和 Chrome 模拟交互通过，9 页覆盖 1366、390、320 像素。账号、会话、网关与上游模块 Maven 测试及打包通过。部署范围为本机账号、会话、前端三个服务。详见[交付与扩展](docs/平台工程/企业工作台交付与扩展.md)。

## 第二十一至二十八阶段 · 业务工作台布局
基线 f2a1ba9，分支 feat/workspace-layout。已调整导航、首页、查询、运营、配置、知识、权限和审批布局。前端类型检查、659 项测试和生产构建通过。Chrome 模拟验收覆盖手机、桌面、深色主题、键盘操作、审批返回与部门预算定位。仅需更新本机前端容器。范围和真实身份验收边界见[交付与扩展](docs/平台工程/企业工作台交付与扩展.md)。

## 第二十阶段 · 列表分页与流程办理记录
基线 8b4204e，分支 feat/workflow-receipts。长列表默认每页 10 条，通知按页已读，审批跨页定位，流程记录支持查本人详情。657 项前端测试、类型检查、构建和桌面及手机 Chrome 模拟验收通过。workflow-service 及上游模块测试 267 项通过、5 项跳过，另跑嵌入式 Flowable 分页与隔离测试通过。接口、部署顺序和真实验证范围见[交付与扩展](docs/平台工程/企业工作台交付与扩展.md)。

## 第十九阶段 · 权限、审批与治理
基线 28cfc6a，分支 feat/governance-journey。已完成本地权限来源、授权差异与冲突重读、审批待办定位和部门预算复核筛选。前端类型检查、654 项测试、生产构建通过。Chrome 模拟接口核对桌面、手机及凭据切换。后续真实角色与并发验收见[交付与扩展](docs/平台工程/企业工作台交付与扩展.md)。

## 第十八阶段 · 运营数据与费用分析
基线 e16df87，分支 feat/operations-reports。已串联当日预算、模型调用概览、趋势、排行、明细与失败定位。前端类型检查、651 项测试及构建通过，Chrome 模拟接口验证 1366 和 390 像素布局。真实多角色及计费验证边界见[交付与扩展](docs/平台工程/企业工作台交付与扩展.md)。上一阶段 Java CI 在下载 IAM SDK 父 POM 时遇到 Maven Central 429。下一轮聚焦权限、审批和治理。

## 第十七阶段 · 智能体调试与应用发布
基线 20cd176，分支 feat/studio-journey。配置、调试、发布和密钥管理已分步展示。644 项前端测试通过，Chrome 用模拟数据核对草稿、生效版和依赖限制。下一轮聚焦运营数据、费用分析及可视化，真实角色验收与扩展见[交付与扩展](docs/平台工程/企业工作台交付与扩展.md)。

## 第十六阶段 · 知识运营体验
基线 ce177c8，分支 feat/knowledge-journey。集合、文档列表、上传与检索结果已串联。642 项前端测试通过。已用 Chrome 验证窄屏交互，真实文件与跨角色联调见[交付与扩展](docs/平台工程/企业工作台交付与扩展.md)。下一轮聚焦智能体配置、调试与发布。

## 第十五阶段 · 运营工作台体验
基线 d4b11d6，分支 feat/operator-workbench。首页、业务搜索、任务名称、通知筛选与告警定位已落地。前端 641 项通过，Chrome 用拦截数据覆盖桌面及 390 像素宽度。真实角色联调及后续设计见[交付与扩展](docs/平台工程/企业工作台交付与扩展.md)。

## 第十四阶段 · 企业治理
基线 a728020，分支 feat/workspace-governance。部门日请求预算及复核、定向密钥、调试链路、站内告警已接入。本机网关、对话和前端镜像 513b68d，检查与扩展见[交付与扩展](docs/平台工程/企业工作台交付与扩展.md)。未修改真实部门预算及应用密钥。

## 第十三阶段 · 集合检索与反馈
基线 fe9c499，分支 feat/workspace-knowledge-feedback。知识服务及前端已在本机更新至 5ef0967，已核对并启用现有 V12 入库数据库。反馈读取从 503 恢复至 200，无 ingest 权限访问收件箱返回 403。真实身份、写入及在线模型验收范围见[交付与扩展](docs/平台工程/企业工作台交付与扩展.md)。

## 企业工作台第七至十二阶段
基线 386b1ef，分支 feat/workspace-7-12。第七至十二阶段首版已实施。953d395 通过 Maven 构建、前端 635 项测试、浏览器模拟回归及本机 Docker 四服务更新。真实 SSO 登录后业务链路、付费模型和外部 MCP 待验收。交付边界与后续扩展见[交付与扩展](docs/平台工程/企业工作台交付与扩展.md)。

## 企业工作台五批改造
基线 0e15dd8，分支 feat/enterprise-console。依次实施表格/知识/审批/重试、模型与智能体、运营治理、Prompt 与应用、插件与通知。复用本机 lc4jshots 与独立迁移流程。五批首版已实现，详见[交付与扩展](docs/平台工程/企业工作台交付与扩展.md)。第一批独立 MySQL、第二批模型路由测试、第三批 Redis 限额、第四批密钥轮换均通过。工作台 266c58d 已完成 Maven 全量构建、633 项前端测试及本机 Docker 部署；V8 迁移成功，独立 worker 健康。验收范围与扩展项见上文链接。下文为历史任务记录。

- 当前任务：`knowledge-content-dedup`，异步文件内容去重、前端反馈、必要验证及本机部署已通过；Git 最终交付核对恢复入口和 refs。
- 唯一恢复入口：[PROGRESS_STATE](docs/delivery/knowledge-content-dedup/PROGRESS_STATE.md)。前任务[增强失败保护](docs/delivery/ingestion-context-failfast/PROGRESS_STATE.md)已交付至 main `5c1704f`；[知识库前端/OCR](docs/delivery/knowledge-ingestion-ui/PROGRESS_STATE.md)的验证与部署证据保留。
- 本机知识服务/前端/V12 migrator 运行 `6a562be`，网关保持 `c1eedd1`；OCR 仍默认开启，36 个原入库任务保留。
- 前任务 [Docker 部署记录](docs/delivery/docker-latest-20261019/PROGRESS_STATE.md) 保留；此次只更新知识服务、前端和知识库迁移器，其他原镜像/容器保持。
- 前任务 [解析优化状态](docs/delivery/knowledge-parsing-hardening/PROGRESS_STATE.md) 的生产供应链 HOLD 保持，不执行生产部署。
- [知识库文档支持范围](docs/对话与检索/知识库文档支持范围.md) 已同步默认 OCR；[业务评估检查点](docs/delivery/business-assessment-20261014/CODEX_PROGRESS.md) 独立归档，不续做相邻任务。
- 独立文档任务 `ai-framework-assessment-20261020`：[讨论记录](docs/平台工程/AI框架选型与LangChain4j评估-20261020.md)与文档索引已写入；9 个仓库链接、版本、默认 AgentScope 路由及差异格式核对通过，仅保存讨论，不执行升级或迁移。任务分支 `feat/ai-framework-assessment-docs`，基线 `7bb3a65`；Git 交付状态按该分支与 `origin/main` 的包含关系核对，不续做其他交付任务。

## 独立任务：README 个人作品展示（2026-10-20）

- 目标：更新根 README，展示本仓库与独立 AgentScope 项目的最新已实现能力、协作架构、工程亮点、运行和文档入口；公开内容不含本机路径或登录凭据。
- 范围与授权：仅文档；AgentScope 仓库只读取证。沿用独立任务分支、验证后正常合并推送 `origin/main` 的持续授权，不执行部署。
- 仓库与基线：当前仓库 `langchain4j-platform`，分支 `docs/readme-project-showcase`，起点 `919ec70`；AgentScope 取证基线 `7738cb7`，公开仓库名 `lirji/platform-agentscope`。开始时两个工作树均干净。
- 计划：核对两个仓库 → 重写展示首页 → 校验链接、默认配置、版本和 Markdown → 提交、合并、推送并核对。
- 已完成：两仓库作品定位、协作架构、能力表、近期迭代、技术栈、代码组织和启动入口；纳入可靠入库、默认 OCR、内容去重、记忆治理、DAG 恢复与诊断，并区分默认能力和可选扩展。仅改 `README.md`、`docs/README.md`、`docs/doc-map.md` 和本检查点。
- 验证：164 个链接/锚点检查通过，GitHub 三个关联仓库公开且基线匹配；Markdown 结构、两段 Bash 语法、Mermaid flowchart 解析和 `git diff --check` 通过；版本、路由、IAM 构建依赖、端口及恢复角色已核对。纯文档变更不重跑业务测试。
- 证据与恢复：`target/readme-project-showcase/` 保存校验、文件指纹与 Git 交付结果；Git 是否已完成以 `delivery.json` 及任务分支/main/`origin/main` 的包含关系核对，避免重复提交。无运行服务、无新建 worktree；预览和校验产物可清理，旧任务数据及其他工作树保留。
- CI 边界：基线 `919ec70` 的 Coding Agent Kit CI 通过、供应链工作流失败；本任务不改代码/流水线，不将文档验证视为生产发布准入。新提交 CI 实际状态记录于交付结果。
- 已核实两个展示仓库均为 GitHub 公开仓库；IAM SDK 尚未发布公共 Maven，首页已补固定版本依赖准备。无部署、模型调用或 AgentScope 仓库修改。规范采用根 AGENTS、`project-documentation`、`task-git-delivery`；旧任务恢复入口保持。

## 独立任务 Harness 可靠性改造（2026-12-12）

基线 0117493，分支 feat/harness-reliability。[执行计划与技术评审](docs/平台工程/harness-implementation.md)。开始评分器、独立评审、渠道重放与持续回归，保留前任务状态。

第一批完成评分修复与快照、OpenAI 可选评审、Kafka 回执与恢复、v3 三个校准案例。验证与后续批次见同一份[技术评审](docs/平台工程/harness-implementation.md)。两版数据集校验、42 项工具测试、Java 352 项通过和 5 项跳过。已核对基线供应链扫描失败，生产发布 HOLD。未执行外部模型、沙箱冒烟或部署。

第二批从 5f7e63b 继续，分支 feat/harness-delivery-recovery。先验证 Kafka 出站在确认丢失、并发重放、租户冲突下的外部发送次数，使用隔离的本地测试资源。继续保留生产发布 HOLD。

第二批已实现渠道 V4 登记、租户核对、门户 DAG 诊断与研发评测配对重跑。隔离 MySQL/Kafka 4 项通过，同一偏移量三次消费仅一次 HTTP 请求。Java 常规 201 项通过、2 项条件跳过，前端 611 项和评测工具 43 项通过。详见[技术评审与恢复边界](docs/平台工程/harness-implementation.md)。开关默认关闭，未改生产权限，未运行付费模型。第三方回执核查、获准样本的真实对照和跨服务取消/重规划联验仍待验证。提交与远程 CI 以任务分支和 main 实际状态为准。

第三批从 67e91f1 继续，分支 feat/harness-judge-calibration。[技术评审](docs/平台工程/harness-implementation.md)记录 v3.1 六项行为验收、两个 Python 进程与 Java H2 的恢复和取消验证、Tomcat 10.1.63 补丁及 OpenAI 校准。全仓 1,724 项通过、30 项条件跳过，提示调整后 eval 及上游 239 项通过。仅 OpenAI，合成样本两轮 9/10、10/10，20 次授权已用完，不自动重跑。后续优先复核新 SBOM、补齐 44 项行为验收并联验 HTTP 取消传播。生产仍 HOLD，远程交付和 CI 状态按 main 实际提交核对。

第四批基线 1ccf35d，分支 feat/harness-dependency-http。[技术评审与复现](docs/平台工程/harness-implementation.md)记录七组依赖升级、HTTP 领取和取消、v3.2 的 9/50 项行为验收。26 个模块构建成功，1,724 项通过、31 项条件跳过，跨进程专项 10 项通过，Node 43 项通过。未使用付费模型，未改相邻仓库。后续依据本批 main 扫描产物安排框架和 gRPC 升级，继续补齐 41 项历史任务。生产 HOLD，未部署。

第五批从 7d6f4b0 继续，分支 feat/harness-spring-baseline。[执行与技术评审](docs/平台工程/harness-implementation.md)记录 Spring 过渡版本、网关迁移、数据库握手超时修复、向量客户端 gRPC 与 v3.3 评分端验收。26 个模块成功，1,729 项通过、28 项条件跳过，另有隔离渠道 4 项和 Node 43 项通过。付费模型未调用。后续以 main 聚合扫描为准，优先评审 Boot 4 配套迁移和 pgvector 兼容版本，仍有 39 项历史验收待补。生产 HOLD。

第五批补充复验。c99d12a 首次 CI 发现手写 HttpRequest 测试替身与 Spring 6.2 不兼容，已切换至 MockClientHttpRequest。在仅含 Git 跟踪文件的空目录重新编译、运行全仓测试并打包，全部成功。远程 CI 核对以修复后的 main 提交为准。

第五批复扫补充。21735c7 还剩 4 条 Spring 严重发现与 2 条高危。已将 Kafka 的 LZ4 升到 1.11.4，受影响模块 431 项通过、9 项条件跳过，隔离联验 5 项通过。查看后续 main 的扫描结果确认剩余风险。技术评审已记录新增 Spring 公告、静态核对范围和升级约束。生产继续 HOLD。

第六批从 9c2d69c 继续，分支 feat/harness-boot4。[技术评审](docs/平台工程/harness-implementation.md)记录 Boot 4.0.10、Framework 7.0.11、Cloud 2025.1.5 和 LangChain4j 1.16.3 的迁移、兼容性修复及回滚。26 模块编译、测试、打包通过，1,733 项通过、29 项条件跳过。另验 pgvector 1 项、渠道恢复 5 项、嵌入式 Kafka 2 项、7 个打包服务存活端点。未调用付费模型。下一步核对 main 的依赖与镜像扫描，生产 HOLD。后续逐模块迁移 Jackson 2 兼容层，继续补 39 项历史验收。

第六批复扫。f31bacb 的聚合依赖发现从 5 条降到 0 条。首次进入镜像矩阵后，Java 运行层的 Ubuntu glibc 和前端 Alpine 软件包仍有发现。分支 fix/harness-runtime-images 统一 17 个 Java 补丁层并更新前端 NGINX 运行层，补上配置一致性检查。具体证据和回滚见[第六批追加评审](docs/平台工程/harness-implementation.md)。以最新 main 的 18 项镜像复扫为准，未执行生产部署。

第七批从 17c3c4d 继续，分支 feat/harness-eval-ci。上批聚合依赖及 18 个镜像复扫通过。[技术评审](docs/平台工程/harness-implementation.md)记录评测模块 Jackson 3 迁移、GoldenCase v3.4 和镜像任务单服务制品分发。评测及上游 244 项通过、5 项条件跳过，打包启动通过。三组历史修复与缺陷分别得 100 和 75 分，独立行为验收达 14/50。未调用付费模型。后续核对 main 制品分发和复扫，继续处理 36 项历史验收和共享 Jackson 2 依赖。未执行部署。

第八批从 f4d6cc0 继续，分支 feat/harness-shared-json。第七批 main 四项工作流通过，镜像矩阵按归档字节计算减少 94.01% 下载量。0293d8d 迁移四处共享 JSON 处理，修正含表情符号请求的预留偏差。26 模块编译、测试、打包成功，1,739 项通过、29 项条件跳过，另验 Kafka 2 项、渠道恢复 5 项和三个打包服务。GoldenCase v3.5 独立验收达 17/50，新增三组修复版均得 100 分，缺陷版均得 75 分。[技术评审](docs/平台工程/harness-implementation.md)记录证据和回滚。下一步核对 main 扫描，继续迁移 8 个业务模块并补充余下 33 项验收。未调用付费模型，未部署。

第九批从 5177948 继续，分支 feat/harness-runtime-json。上批 main 所有工作流及 19 份扫描报告通过。本批 b5d1a32 迁移智能体、对话、语音和工作流的 JSON 处理，保留其他四个服务的旧版兼容层。GoldenCase v3.6 独立验收达 20/50，三组回放均区分修复与缺陷。26 模块测试通过 1,743 项、跳过 29 项，另验 Flowable 10 项、隔离 Redis 4 项及三个打包服务。共享 Redis 的原有凭据被拒，未改共享配置。见[第九批评审](docs/平台工程/harness-implementation.md)。下一步核对 main 扫描，继续迁移剩余 50 个生产文件并补充 30 项验收。未调用付费模型，未部署。

第十批从 d29dbed 继续，分支 feat/harness-delivery-json。第九批 main 三项工作流和 19 份扫描报告通过。926ee4b 完成异步任务、渠道和互操作 28 个生产文件的 JSON 迁移，修正 A2A 非法参数错误码。26 模块构建成功，1,748 项通过、29 项条件跳过。另验渠道投递 6 项、入站 12 项、三个打包服务。GoldenCase v3.7 独立验收达 23/50，三组修复版与缺陷版分别为 100 和 75 分。见[第十批技术评审](docs/平台工程/harness-implementation.md)。下一步核对 main 扫描，迁移知识服务剩余 22 个生产文件，继续补充 27 项历史验收。未调用付费模型，未部署。

第十一批从 2ffd6cf 继续，分支 feat/harness-knowledge-json。第十批 main 三项工作流和 19 份扫描报告通过。0e1171f 完成知识服务最后 22 个生产文件的 Jackson 3 迁移，移除旧版 Boot 自动装配，保留 JWT 传递依赖。26 模块构建成功，1,753 项通过、31 项条件跳过。另验隔离 Redis、嵌入式 Kafka、17 个可执行包及 9 个服务启动。GoldenCase v3.8 独立验收达 26/50，三组修复版与缺陷版分别为 100 和 75 分。见[第十一批技术评审](docs/平台工程/harness-implementation.md#第十一批执行计划与技术评审)。下一步核对 main 扫描，继续补充剩余 24 项历史验收。未调用付费模型，未部署。

2026-12-13 性能改造从 9db92cb 继续，分支 feat/harness-performance-isolation。5341672 建立独立 Redis 基线，ad7bcc5 隔离会话并停止复用租户答案，7a10926 复用请求内查询向量。两个服务与上游 938 项通过、22 项跳过，加强断言后 38 项通过。两轮组件实验、工程工具检查和跨仓契约通过。详见 docs/平台工程/harness-implementation.md。下一项是文档分页索引，需兼顾旧数据和授权后总数。共享 FAQ 版本协议待有明确复用场景再启用。

2026-12-13 第十六批从 6bf966b 继续，分支 perf/redis-document-pages，代码 d2629f3。Redis 文档分页索引默认关闭，启用需统一代号并排空旧写入方。真实 Redis 验证万条文档取 20 条，原路径 P95 289.25 ms，索引就绪 P95 1.69 ms，首次构建 231.17 ms。知识服务与上游 769 项通过、16 项跳过。详见 docs/平台工程/harness-implementation.md。下一项为网关限流阻塞评估。

2026-12-13 第十七批从 1d3e48d 继续，分支 perf/gateway-reactive-limiter，代码 16a7d6a。网关复用 Lua 并切换响应式 Redis，默认判定超时 1 秒。三轮组件实验中位吞吐量从 549.7 到 4554.9 次/秒，均无故障放行。网关与共享库 145 项通过、2 项跳过，工程工具和配置校验通过。实验边界与回滚见 docs/平台工程/harness-implementation.md。下一项为请求截止时间与取消传播。

2026-12-13 第十八批从 c5256cc 继续，分支 perf/retrieval-deadline。8a5bc02 约束并行召回，05cdad8 缩短知识子请求预算并处理过期流。500 毫秒预算的阻塞源测试从 3.015 秒失败变为 0.505 秒通过。模块及上游 947 项通过、23 项跳过，工程工具及 27 项契约通过。未验证外部供应商收到取消后的连接释放与计费行为。下一项为两级缓存收益与一致性评估。

2026-12-13 第十九批从 70984af 继续，分支 perf/capability-cache，代码 51808b5。公共工具目录合并刷新、继承 Redis 剩余 TTL 并校验并发发布。32 个冷请求从 32 次发现降至 1 次，三轮复测一致。171 项模块测试通过，1 项条件跳过已在独立 Redis 补跑通过。详见 docs/平台工程/harness-implementation.md。下一项为 Agent HTTP 连接复用与等待开销评估。

2026-12-13 第二十批从 90649de 继续，分支 perf/agent-http-pool，代码 3555660。interop 到 AgentScope 单实例默认 16 连接，租借等待不超过 1 秒或剩余预算。32 并发、固定 120 毫秒本地 HTTP 实验三轮 P95 中位数从 866 降至 247 毫秒。176 项通过，条件跳过的 Redis 项隔离补跑通过。27 份契约、工程工具、Compose 与供应链配置检查通过。详见 harness-implementation 第二十批。下一批用固定数据集复测端到端 P50、P95、错误率和模型调用次数。

2026-12-13 第二十一批从 84b869a 继续，分支 perf/e2e-baseline，代码 ae68b90。真实对话 HTTP 入口配本地知识库和模型替身，3 次独立启动共 864 个正式请求，错误 0，检索与模型各 864 次。1 / 8 并发的各轮 P95 中位数为 74.33 / 79.15 毫秒，暂缓延迟硬阈值。模块与依赖 359 项通过、12 项条件跳过，隔离 Redis 补跑 4 项和跨进程 SSE 补跑 3 项通过，余下预算 Redis 4 项、MySQL 迁移 1 项未跑。契约 27 份、工具门禁通过。复测方法与后续固定资源对照条件见 harness-implementation 第二十一批。

## 2026-12-14 长期记忆 V2

[规划](docs/design/memory-knowledge-operations/MEMORY_V2.md)和[实施方案](docs/design/memory-knowledge-operations/MEMORY_V2_IMPLEMENTATION.md)已建立。两仓库 feat/memory-v2-index 从 M1 开始。保留上方其他任务记录。

- M1 实现了 V4 所有者队列、租约与回执版本保护、签名同步、完整授权快照和 Compose 开关。AgentScope 对应提交 7675dc2。两端开关默认关闭，未修改现有 Docker 栈。新 JDBC 服务需先执行 V4。
- 隔离 MySQL 8.4 实测 V3 升级只回填 ACTIVE，队列三项测试通过。Java 到 Uvicorn 固定 HTTP/1.1 后写入和清空均为 204，Qdrant 清空后计数 0。真实 Redis、Qdrant 和确定性嵌入替身下 Python 688 项通过，第 51 条可召回，修改一条仅重算一条。Java 对话模块默认跳过的 Redis 与进程测试已单独通过。
- 后续从 M2 混合召回开始。先建立真实模型效果、延迟和成本基线，再确定权重。尚未实测 1000 条容量和真实嵌入模型质量，不能将替身测试当作 90% 质量目标的证据。
- Java 全仓 mvn -B test 成功，1869 项中 32 项条件跳过，零失败和错误。MyBatis、迁移、供应链配置、Compose 解析、27 项契约及 4 项锁定检查通过。

### M2 混合召回

- AgentScope 6c9a8e9 加入语义、精确关键词和有上限的新近分。Compose 透传 MEMORY_INDEX_RANKING，默认 semantic。需先完成 M1 回填再启用 hybrid。现有本机栈未切换。
- 合成样本双跑、实际模型调用统计、Qdrant 容量数据和回滚步骤见[实施方案](docs/design/memory-knowledge-operations/MEMORY_V2_IMPLEMENTATION.md)。实际调用 8 次，只提交合成文本。AgentScope 709 项和 8 个 shadow 样本通过。Java 侧仅改文档与 Compose，已验证解析、透传、数据库迁移与供应链配置。
- 下一项 M3 为兼容旧版的多事实候选协议、分类、原文依据、敏感过滤、批量提交和前端确认。评测授权仅限本次 M2 合成样本。

### M3 多事实提取与审核

- AgentScope 82db5d1 和本仓库 feat/memory-v2-extraction 完成多条候选、八类分类、模型自评、原文核验、批次幂等与逐条版本审核。部署前先运行 V5。Compose 默认启用多条，现有 Docker 栈未变更。见[实施方案](docs/design/memory-knowledge-operations/MEMORY_V2_IMPLEMENTATION.md)。
- Java 全仓 1871 项，32 项按环境跳过，零错误与失败。隔离 MySQL 22 项通过。前端类型检查、621 项测试、构建和 Chrome 联调通过。AgentScope 726 项和 8 个 shadow 样本通过。仅使用模型替身，未验证真实模型准确率。
- 下阶段 M4 从精确与语义去重、冲突建议和用户确认开始。注意否定与并存事实，禁止自动覆盖已确认记忆。

### M4–M7 生命周期、授权、管理中心和验收

- AgentScope cf315f9 与本仓库 feat/memory-v2-lifecycle 完成合并、版本擦除、动态排序、作用域和检查点权限复核、独立管理中心及合成样本验收。先迁移 conversation V6，再升级服务。授权生效后禁止直接回退到忽略作用域的旧 Java。
- Maven 全仓 1873 项含 32 个环境跳过，失败和错误为零。隔离 MySQL 24 项通过。前端类型检查、623 项用例、构建及 Chrome 桌面和移动端通过。AgentScope 752 项和追加冻结响应后的 25 项生命周期测试通过。27 次合成模型请求，混合召回 22/22，提取 16/16，关系分类 20/20。详细口径、失败样本、开关和回退见[实施方案](docs/design/memory-knowledge-operations/MEMORY_V2_IMPLEMENTATION.md)。
- 使用本机独立 Docker 依赖与测试身份。未修改既有整栈，未部署生产。真实用户向量回填、生产备份恢复、真实 SSO 与多实例灾备演练未执行。合成样本外发授权仅用于本次验收。

### 2026-12-14 M7 复核与独立演示服务退役

- 记忆改造平台 566e34d 和 AgentScope cf315f9 已进入两个远程 main，5 条 CI 全部通过。最终 AgentScope 全量 753 项通过。额外验证了索引服务离线返回 503、两端重启后队列自动续跑、冲突检索与遗忘清理。
- 独立分支 chore/retire-tax-demo 按用户要求移除 Tax 面试演示源码、协议、网关路由与专用凭证、部署、监控、评测、CI 和当前文档。保留 Git 历史、历史运行证据和旧版认证迁移。本机原有容器未停止或更新。
- auth V5 仅在隔离库验证。发布时先应用认证迁移，撤回 V3 引入的演示授权。无引用的未改动演示角色逻辑删除，保留已分配或自定义角色和其他权限。原环境的权限及路由仍由运行中的旧版本决定。
- 移除后的 24 个 Maven 子模块共计 1851 项测试含 32 个跳过，零失败和错误。独立 MySQL 3 项事务用例及旧授权升级验证通过。Compose、Helm、监控、17 个镜像的供应链配置、MyBatis 边界、契约与评测工具门禁通过。

### 2026-12-14 本机 Docker 记忆默认配置

- 已部署平台 bb3d972 和 AgentScope cf315f9，认证 V5、会话 V6 迁移成功。按后续授权删除原 Tax 容器，保留历史迁移。
- 整栈 Compose 默认开启持久化索引读写和多 Agent 作用域。仅重建会话与 AgentScope 两个容器，14 个后端健康检查及记忆清单、索引池检查通过。当前无有效记忆，索引无逾期和失败项，首次写入有效向量时创建 V2 集合。未在本次部署中验证非空向量召回。

## 2026-12-22 条件任务、订单时延和工作台发布

AgentScope 契约锁定 d033cee。单前置条件使用 whenOutcome，旧 Java Agent 收到条件拒绝执行。工作台新增 PUT /chat/workspace/assets/{id}/release，仅从本人最新应用草稿生成新版本，要求 expected、state 和 pins 与服务端读取一致。订单查询 Server-Timing 只返回订单存储读取与映射耗时。退款回环测试覆盖丢响应、查单、跨租户撤销拒绝、本人应用所在租户审批人驳回与再次恢复。运行时须先升级执行器再开放前端条件入口。回退前关闭条件提交、排空队列，联合控制器在旧服务上停止发布。
