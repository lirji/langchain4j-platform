# 企业 AI 工作台与开发者中心

[项目首页](../README.md) · [English](../README_EN.md) · [文档索引](../docs/README.md)

Vue 3、TypeScript 和 Vite 构建的独立静态站点，不参与 Maven 构建。能力目录随站点打包，业务请求经 `edge-gateway` 处理。

首页 `/` 显示当前身份的任务、审批和文档统计。原能力目录位于 `/developer`，既有 `/m/...` 深链接保留。
切换账号、租户、API Key 或网关时，将清空页面中的业务数据和调试历史。单点登录有效时优先使用 Bearer。

## 工作台上线说明

1. 先用现有独立迁移流程执行 conversation 库的 `V7__personal_agent_templates.sql`，再更新 conversation-service、knowledge-service、edge-gateway 和前端。运行账号沿用画像库 DML 权限。未启用 JDBC 画像时不注册模板接口。
2. `/work/agents` 需要 `agent`。目标提示词存入个人模板，调试调用当前编辑内容，运行读取最近的本人发布版。恢复历史版本后需保存或发布才会生成新版本。调试和运行均可能调用真实模型。
3. `/work/usage` 调用 `GET /chat/usage`，需显式授予 `usage.read` 并重新登录。网关允许该权限，既有账号不会自动获得。成本估算要求启用 `app.cost.enabled` 并配置单价。页面按计数器范围展示当天数据，无法读取时返回 503。
4. `/work/access` 只读展示身份和权限。持有 `role-admin` 可查本地目录，Casdoor 组织仍由外部系统管理。
5. 文档分页接口支持 `GET /rag/documents?page=1&size=10&keyword=月报`。有关键词时遍历授权可见的元数据，不搜索正文。空查询沿用原分页路径。
6. 退款申请响应不明时，在当前浏览器会话中核对原始回执。待核对内容只保存在内存，刷新或切换身份前请记下幂等 ID。没有确认原申请结果时请勿换 ID 重发。

## 与后端的关系

- 唯一运行期依赖：`edge-gateway`（业务 API）。跨域时网关需 CORS 放行本前端来源与认证请求头（见网关 `GATEWAY_CORS_ORIGINS`）；异步文档上传还需允许 `Idempotency-Key`，因此升级此页面时需同步使用包含该白名单的网关配置。
- 能力目录：默认静态内置；也可 `VITE_CATALOG_URL` 指向后端动态目录。
- API Key 仅存在浏览器内存，绝不落 URL/localStorage/日志。

## 本地开发

```bash
npm ci
npm run dev        # http://localhost:5173 —— 业务请求经 vite 代理到 http://localhost:8080 网关
```

dev 模式 `VITE_EDGE_BASE_URL` 留空即可（走同源代理，无跨域）。

## 构建

```bash
npm run build      # 先由 capabilities.yml 生成 public/catalog.json，再 vite build 到 dist/
npm run preview    # 本地预览 dist（:4173）
```

分离部署（跨域）时在构建期烘焙网关地址：

```bash
VITE_EDGE_BASE_URL=https://api.example.com npm run build
```

## Docker（独立 nginx 静态站）

```bash
docker build --build-arg VITE_EDGE_BASE_URL=http://localhost:8080 -t showcase-frontend .
docker run -e CSP_EDGE_ORIGIN=http://localhost:8080 -p 8093:80 showcase-frontend      # http://localhost:8093
```

deploy/docker-compose.yml 已含 `capability-showcase-frontend` 服务（:8093），并给 edge-gateway 配好 `GATEWAY_CORS_ORIGINS`。

## 登录

默认选择组织（本地为 `acme`），点击“用 Casdoor 登录”。请先[配置共享应用和租户](../deploy/README-multitenant-login.md)，并登记前端实际端口的回调地址。

仅在显式回滚到 `apikey` 时，控制台支持**账号密码登录**（auth-service）：登录得会话 JWT（仅内存，Bearer）+ httpOnly 刷新 cookie 静默续期；边缘用会话 Bearer 换发内部 JWT，下游零改动。API Key 双模保留——**顶栏填 Key 时覆盖登录会话**（顶栏高对比警告提示，账号权限预判暂停，以服务端鉴权为准）。

- **自助注册**：运行时遵从 `/auth/public-config`（注册开关 + 密码策略）；用户不选租户/角色。
- **RAG 双视图**：当前租户库 / 共享知识库（`__public__`）tab（受 `SHARED_KB_UI_ENABLED` + 运行时 `/rag/config.publicEnabled` 双控）；查询命中打"租户/共享"来源 badge（服务端 `visibility` 权威）；共享图片本期禁用。

> 平台管理模块（`/admin` 用户/角色/租户/用户组管理）已从本控制台移除：身份与授权统一由外部 IAM（Casdoor SSO + auth-platform）承担，本前端只消费登录会话与 scopes。

### Casdoor OIDC 单点登录

控制台默认使用 **Casdoor OIDC**（Authorization Code + PKCE）：登录后业务请求以 `Authorization: Bearer <casdoor-token>` 走边缘网关，网关验签换发形状不变的内部 JWT，使 `Casdoor sub = 内部 JWT uid = TenantContext.userId = SpiceDB user id` 四者一致。构建时通过 `VITE_AUTH_MODE` 选择模式。

- `apikey`（显式回滚）：API Key / 账号密码会话；**不加载** Casdoor，与接入前逐字一致。
- `oidc`（默认）：Casdoor 为唯一登录入口（隐藏账密表单与 API Key 直连入口），身份从 access token 的 `permissions[].name ∩ allowlist` 解出。
- `dual`：迁移期两者并存——边缘 Casdoor 优先、API Key 兜底。

实现要点：`oidc-client-ts` 薄封装（token 存 `sessionStorage`，硬刷新秒恢复、过期靠 refresh_token 轮换）；`/callback` 回调页；近失效静默续期 + 续期失败弹会话过期模态（不丢 deep-link）；单点登出经 Casdoor `end_session` + `BroadcastChannel` 多标签同步；SSE 中途断流带 `Last-Event-ID` 续订。设计与决策记录见 [`docs/平台工程/公网化-OIDC-改造方案.md`](../docs/平台工程/公网化-OIDC-改造方案.md)。

**多租户登录（方案C：Casdoor Shared Application + 选组织）**：`oidc`/`dual` 模式下登录页先要求输入**租户 / 组织名（Casdoor org）**，`getUserManager(tenant)` 据此以 `<base>-org-<tenant>`（base = `VITE_CASDOOR_CLIENT_ID`）构造客户端发起登录（见 `src/auth/oidc.ts`）。每租户 access token 的 `aud=<base>-org-<org>`、`owner=该 org`；活跃租户写 `sessionStorage`，回调/续期/硬刷新据此恢复对应 UserManager。

**灰度硬约束**：① 切前端 `oidc`/`dual` 前须确保边缘 `EDGE_CASDOOR_ENABLED=true`（**现整栈默认已开**；若被显式关，Casdoor Bearer 会落到会话 filter 全 401）；② 前端 `VITE_CASDOOR_CLIENT_ID` 是 Shared Application 的 **base**，须与边缘 `edge.casdoor.audiences` 的 base 一致——**不再要求逐字相等**：方案C 下每租户 token 的 `aud=<base>-org-<org>`，边缘按 `<base>-org-*` audience 家族 + `(owner,aud)` 绑定（`owner==org`）放行；前端 scope allowlist 仍与边缘 `edge.casdoor.scope-allowlist` 逐字同步；③ 回调/登出/静默续期三个 SPA 路径须在 Casdoor 应用 redirectUris 精确登记，并放行该源 CORS。回滚时将网关设为 `EDGE_CASDOOR_MODE=dual` 并重启，再以 `VITE_AUTH_MODE=apikey`（Compose 使用 `SHOWCASE_AUTH_MODE=apikey`）重建前端。

**公开能力门户入口**：统一门户只进入本项目的租户输入页，不替用户预选 Casdoor organization：

```text
https://ai.example.com/login?redirect=%2F
```

用户输入合法 tenant 后，登录页复用既有 `startOidcLogin`，由当前目标 origin 生成 PKCE 并跳 Casdoor；`redirect` 只接受站内单斜杠路径。兼容旧书签的 `source=portal&auto=1&tenant=...` 分支仍保留，但统一门户的新 catalog 不再使用。聚焦回归：`npm test -- --run src/modules/auth/portalLaunch.test.ts src/modules/auth/LoginView.test.ts src/router/guard.test.ts`。

登录页不会用任意输入直接拼 clientId：`VITE_CASDOOR_TENANTS` 是逗号分隔的公开租户 allowlist（本地默认 `acme`），页面层和 auth store 都会精确校验；不存在、未开放、格式非法或显式空列表均不发起 OIDC。开通新租户的顺序必须是“先在 Casdoor 创建 organization/用户并确认 shared app 可用 → 再加入 `SHOWCASE_CASDOOR_TENANTS`/`VITE_CASDOOR_TENANTS` → 重建前端”。

## 左侧导航与快捷键

左侧菜单按「语义分组 → 模块 → 能力」三级组织，分组**彩色编码**（对话与检索=蓝 / 智能体与编排=紫 / 多模态=琥珀 / 平台工程与互操作=青），模块以图标色块 chip 标识；能力行显示 HTTP 方法与**五态状态点**（颜色 + 形状双编码：就绪 / 就绪·降级 / 需授权 / 未启用 / 已锁定，底部附文字图例，不单靠颜色）。当前所在模块/能力有唯一高亮，其祖先分组与模块强制可见。

- **筛选**：顶部筛选框按标题 / id / 路径 / 描述 / 标签子串匹配；`/` 聚焦筛选框（侧栏若收起会先展开再聚焦），无结果显示空态与清除入口。命令面板（`⌘K`）用独立的模糊匹配，与侧栏筛选状态互不影响。
- **折叠 / 展开**：点组头折叠分组、点模块 caret 展开其能力（搜索时全部展开）；分组折叠态持久化（`showcase.navGroups`），模块展开为内存态。
- **桌面折叠整条侧栏**：顶栏 `☰`（桌面亦常驻，折叠后随时可恢复），持久化（`showcase.navCollapsed`）。
- **移动抽屉**：顶栏 `☰` 开合；`Esc` / 点遮罩 / 点导航项关闭，关闭后焦点归还；收起或隐藏的侧栏设 `inert`——不可 Tab、不被读屏。
- **收藏**：能力可收藏，置顶「收藏」虚拟分组（`showcase.favorites`，仅存能力 id）。
- **密度**：底部「紧凑 / 舒适」切换（`showcase.density`）。

其它快捷键：`⌘K` 命令面板、`⌘J` 请求历史、`⌘/` 快捷键帮助、`⌘⇧L` 主题、`⌘⇧D` 密度。

## 配置项（VITE_*，见 .env.example）

| 变量 | 默认 | 说明 |
|---|---|---|
| `VITE_EDGE_BASE_URL` | 空(同源/代理) | 业务网关基址；跨域分离部署必填 |
| `VITE_AUTH_BASE_URL` | 空(同源/代理) | 登录端点 `/auth/*` 基址；跨域时需 `SameSite=None;Secure` |
| `VITE_BASE` | `/` | SPA 部署子路径 |
| `VITE_CATALOG_URL` | 内置 `catalog.json` | 改为后端动态目录接口 |
| `VITE_LIVE_DISCOVERY` | `true` | 是否启用 live discovery |
| `VITE_REQUIRE_LOGIN` | `true` | 强制登录守卫；`false` 退回纯 API Key 老流程（回滚开关） |
| `VITE_SHARED_KB_UI_ENABLED` | `true` | 共享库双视图；`false` 只留租户库。仍取决于 `/rag/config.publicEnabled` |
| `VITE_DEMO_LOGIN_ENABLED` | `true` | 演示账号一键登录卡；生产置 `false` |
| `VITE_DEMO_PASSWORD` | 空 | demo 一键登录口令（仅内部/本地注入）；**生产绝不设置**——为空则产物不含任何明文口令 |
| `VITE_AUTH_MODE` | `oidc` | 仅显式设置 `dual` 或 `apikey` 时切换模式。Compose 使用 `SHOWCASE_AUTH_MODE`。 |
| `VITE_CASDOOR_ISSUER` | `http://localhost:8000` | Casdoor issuer（oidc-client-ts authority，自动 discovery） |
| `VITE_CASDOOR_CLIENT_ID` | `ragshared0client00000001` | Casdoor **Shared Application** 的 base client_id（方案C）；每租户实际以 `<base>-org-<tenant>` 登录。须与边缘 `edge.casdoor.audiences` 的 **base 一致**（边缘按 `<base>-org-*` audience 家族 + `(owner,aud)` 绑定放行，非逐字相等） |
| `VITE_CASDOOR_SCOPES` | `openid profile email offline_access` | OIDC 请求 scope（业务 scope 由 Casdoor permissions claim 展开，不在此请求） |
| `VITE_CASDOOR_REDIRECT_PATH` | `callback` | 回调 SPA 路径（须在 Casdoor redirectUris 登记） |
| `VITE_CASDOOR_POST_LOGOUT_PATH` | `login` | 登出后回跳 SPA 路径 |
| `VITE_CASDOOR_SILENT_PATH` | `oidc-silent` | 静默续期隐藏 iframe 回调路径（刻意无扩展名以走 SPA fallback） |

> kill switch 语义为"只可强制关闭"：即便置 true，能力是否真正可用仍由服务端 scope / 运行时配置决定。

## 能力目录

`capabilities.yml` 是目录的**唯一事实源**（能力的方法/路径/参数/scope/feature-flag/风险/五态）。`npm run gen:catalog`（dev/build 前自动执行）将其转为 `public/catalog.json`。新增/调整能力改这个文件即可。

模块与能力数量以生成的 `public/catalog.json` 为准。

- P0：Chat（含 auto/cascade/mcp/memory 等高级）、RAG（含 graph/obsidian/image）、Agent（含 dag/chain/vote/reflexive/analyst/process）、Async、Analytics。
- P1/P2：Workflow（审批串联）、Multimodal（图像/语音，含 `multipart-sse` 的 `/voice/chat/stream`）、Interop & Eval（MCP/A2A + 评测，gate 的 422 作为业务门禁结果展示）、Channel（出站默认锁定 + 回调 header 注入）。

模块以 `GenericModuleView` 数据驱动为底；`workflow/multimodal/interop-eval/channel` 有领域专用工作台视图（`ModuleHost.SPECIALIZED`），复用共享 `CapabilityRunner`/执行闸门，不绕过安全裁决。复杂/嵌套请求体（eval cases、dag tasks、mcp arguments、a2a params）以 `type:json` 原样 JSON 字段承载。

## 知识库文档入库与来源核对

入口为「对话与检索 → 知识库」。上传、任务、文档和检索的侧栏深链使用对应业务页面。

| 入口 | 操作与完成标志 |
| --- | --- |
| `/m/rag/rag.upload.file` | 当前租户文件走 `POST /rag/ingestions`；自动生成新文档 ID/提交编号。202 仅代表受理，任务 READY（已可检索）后刷新文档。支持格式与后端[支持范围](../docs/对话与检索/知识库文档支持范围.md)对齐。 |
| `/m/rag/rag.ingestions.get` | 本会话最近 8 个跟踪任务，或粘贴任务号查询；展示状态、阶段、失败原因、重试次数与下次重试时间。没有全量任务列表或取消任务接口。 |
| `/m/rag/rag.documents.list` | 分页查看已发布文档；「上传新版本」沿用原 ID，版本取已发布版本 + 1，最终冲突由服务端校验。 |
| `/m/rag/rag.query` | 查看命中原文、文档版本和来源 metadata；包含页/章节/工作表/行、实际提取方式与文档级解析提示。历史字段缺失时如实提示。 |

- 上传断网、停止等待或超时响应按未知结果处理：保留原文件与幂等键，点击「确认原提交结果」。页面刷新不保存文件；如已记录原提交编号，可展开恢复入口，重选完全相同文件并填写原文档身份/版本/名称/类目。不要用新键盲目补发。
- 当前租户文件上传按原文件内容自动查重，改名也会识别；已发布时显示「查看已有文档」，处理中提示等待，需要恢复时提供本人的原任务入口。他人的任务号不会显示。可重新检查本文件，或更换文件并保留原新建/更新目标；权限隔离、历史数据及来源同步边界见[重复上传协议](../docs/对话与检索/可靠入库接入.md#相同文件的重复上传)。
- FAILED/PARTIAL 有下次重试时继续观察；MANUAL_REVIEW 待人工处理。处理故障后可恢复原任务；手动重试响应未知时先查询状态。所有操作复用认证与 scope 闸门，提交者和文档编辑权限以服务端为准。
- 自动跟踪有次数上限；达到上限或查询失败会暂停，允许手动刷新/继续跟踪。离开页面停止浏览器轮询，不取消服务端任务。同身份路由间保留内存状态；切换账号、租户、API Key 或网关时隔离旧请求/文件/回执。
- 共享文件、JSON 和 Obsidian 保留同步入口，放在「其他接入方式」；不自动改投租户异步接口。共享库开放条件仍由现有配置控制。
- 标准部署默认开启选择性 PDF OCR，管理员可用 `RAG_PARSING_OCR_ENABLED=false` 关闭；当前配置 API 不暴露运行开关，页面以实际命中元数据为准。评分是引擎置信分，不是实测准确率。解析提示为文档级，不能推断只发生在当前命中页；文档详情也不提供完整解析报告。
- 使用「检索质量评测」前等待新版本可检索，再比较相同评测集与设置；代码升级不自动重建历史文档。本页时间点固定展示北京时间。

## 测试

```bash
npm test           # vitest：SSE 解析 / API Key 脱敏 / 动态表单校验 / catalog 回退 / 执行闸门 /
                   #        登录守卫 / 权限裁决
npm run type-check # vue-tsc
npm run build      # 生产构建（不设 VITE_DEMO_PASSWORD 时产物不含任何明文口令）
```

可选浏览器回归 `scripts/verify-knowledge-ui.mjs` 使用已有 Playwright 与 Chrome；仅在隔离浏览器拦截测试 HTTP 契约，不访问模型或业务数据。先在本目录启动测试预览，再在另一个终端执行：

```bash
VITE_AUTH_MODE=apikey VITE_REQUIRE_LOGIN=false VITE_EDGE_BASE_URL='' VITE_LIVE_DISCOVERY=false npm run dev -- --host 127.0.0.1 --port 5178 --strictPort
# 若 Playwright 不在当前 node_modules，指定已有安装的 index.mjs 路径；不需改产品依赖。
PLAYWRIGHT_MODULE_URL=/path/to/playwright/index.mjs node scripts/verify-knowledge-ui.mjs
```

以上认证覆盖仅用于本机隔离测试，不能用作实际部署配置。截图/日志写入忽略目录 `target/knowledge-ingestion-ui/`；截图需人工查看后才能作为视觉证据。

工作台跨页面回归使用同样的隔离方式，默认使用本机 5187 端口。端口已占用时，为独立预览指定空闲端口，运行回归时传入同一端口，例如 `WORKSPACE_UI_PORT=5188 node scripts/verify-workspace.mjs`。先启动预览，在另一个终端执行脚本。

```bash
VITE_AUTH_MODE=apikey VITE_REQUIRE_LOGIN=false VITE_EDGE_BASE_URL='' VITE_LIVE_DISCOVERY=false npm run dev -- --host 127.0.0.1 --port 5187 --strictPort
# 另一个终端
node scripts/verify-workspace.mjs
# 每个场景使用独立浏览器上下文。可按名称单独复验
node --test --test-name-pattern='模型排查|检索反馈|操作审计' scripts/verify-workspace.mjs
```

脚本从菜单读取入口，在 320 到 1920 像素的八种宽度检查页面边距和横向溢出，并模拟通知预览、配置切换、长对话回看等操作。可用 `PLAYWRIGHT_MODULE_URL` 指向已有 Playwright 的入口文件 URL，用 `REPORT_SHOTS` 指向已创建的截图目录。业务接口由浏览器拦截，真实账户的权限仍需在登录环境中验证。

在同一隔离预览下可单独核对任务、审批、复制和短屏对话。安装相应浏览器后运行以下命令。

```sh
node scripts/verify-workspace.mjs --tasks chromium firefox webkit
node scripts/verify-workspace.mjs --copy chromium firefox webkit
node scripts/verify-workspace.mjs --chat chromium firefox webkit
node scripts/verify-workspace.mjs --confirmations chromium firefox webkit
```

任务专项从 320×568、568×320、640×720、641×720 和 1366×768 检查关闭详情后原行与焦点是否同时可见。再检查单笔保留、确认取消、关闭后迟到的回执、批量部分成功、复核原任务、工作标签和快速变宽缩回。跨越 640 与 641 像素时核对选择、详情、摘要和复制入口。检查页面当前状态后再操作下一步，防止工具自动滚动掩盖焦点丢失。写请求使用浏览器内的合成任务，真实权限和并发结果需在隔离服务单独核对。

复制专项只用合成数据，在浏览器上下文里替换剪贴板和兼容接口。核对 320 像素卡片中的完整编号、拒绝后重试、按钮尺寸与焦点，以及 568×320 记录弹窗的快速翻条、临时输入清理和失败提示。该测试不读写操作系统剪贴板。

对话专项从 320×568 的示例、输入和发送入口开始，使用合成长回答，覆盖 479/480、640/641 等九组视口。检查横竖屏切换后跟随或回看、消息区与主区分别滚到底、三个菜单命令的真实命中、超长会话编号按 End 阅读和重开、Esc 退出返回焦点。还会检查重复打开抽取工具、取消覆盖草稿、空响应重试、新会话隔离和原会话恢复。合成问题、智能体和工单响应全部留在测试环境，不会提交到实际业务服务。

审批专项会在每个浏览器连续打开“通过”和“驳回”，在 320×568、568×320、812×375 和 1366×768 核对首行、末行、默认取消和退出焦点。第一笔滚到末尾后再开下一笔，必须从头核对。脚本还会检查同一路由切换模块时取消保留意见、确认后清理草稿，并断言未提交审批。可用 `REPORT_SHOTS` 保存按引擎和视口区分的截图。

登录、注册和顶栏凭证检查可以单独运行。先准备前端依赖、能力目录和 Playwright，命令会启动本机临时 Vite，退出时关闭。脚本不读取项目环境文件或代理配置，只在内存中模拟组织、登录会话和注册开关，外部请求会拦截。使用 `REPORT_SHOTS` 保留截图。Chrome 是默认 Chromium 通道，指定其他浏览器前先准备相应的 Playwright 浏览器。

```sh
npm run gen:catalog
node scripts/verify-auth-ui.mjs
# 已安装三个浏览器时
node scripts/verify-auth-ui.mjs chromium firefox webkit
```

检查 320×640、568×320、640/641、1023/1024 和 1366 像素的视口，覆盖组织选词、空表单、关闭注册、凭证覆盖与清除、逐层退出及搜索返回焦点。实际身份提供方跳转、系统输入法候选窗、移动软键盘与后端权限另行验证。


能力→前端模块拆分说明见[能力前端模块拆分建议](../docs/平台工程/能力前端模块拆分建议.md)。
