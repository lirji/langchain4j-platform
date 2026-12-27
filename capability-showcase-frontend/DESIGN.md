# 岚序 · 企业 AI 工作台

## Selected system(s) + justification

2026-12-27 采用 Microsoft Fluent 2，单一主系统。

- 运营、知识维护和研发共同使用 Web 界面，正文与控件都适合 [Fluent Web 字阶](https://fluent2.microsoft.design/typography)。
- [Fluent 布局](https://fluent2.microsoft.design/layout)的四像素间距与原有工作区密度一致。
- 640 和 1024 的分档与既有触屏、抽屉和桌面导航衔接。保留项目既有断点边界。

六家基础页比对见 [来源记录](docs/design-foundations.md)。Apple 与 Material 的原生单位、Carbon 与 Atlassian 的栅格、Ant 的列数均不混入本项目。品牌图形与颜色属于项目设计。变更参考版本时重新核对差异，连同令牌、检查及截图一起复验。

## Spacing scale

Fluent 2 的全局序列为 0/2/4/6/8/10/12/16/20/24/28/32/36/40/48/52/56 px。基数 4，细节可使用表内例外。保留项目原有语义编号。

## Grid & breakpoints

按内容区划分导航、工作区及详情。Fluent 分档 320/480/640/1024/1366/1920。项目沿用 src/composables/useBreakpoint.ts，640 及以下重排，641 至 1023 使用抽屉，1024 起允许常驻导航。工作区页面占满扣除侧栏后的可用宽度，标签栏与页面内容对齐。左右留白共用 --page-px，桌面、平板、手机分别采用 --space-6、--space-5、--space-4。登录卡片、对话气泡和弹窗独立控制阅读宽度。宽表只在自身容器滚动。

## Alignment & visual hierarchy rules

沿标题、筛选和数据首列对齐。Web Body 1 为 14/20，Caption 1 为 12/16，Subtitle 1 为 20/28，Title 1 为 28/36。标题与主操作先于辅助说明。保留行业术语、权限和真实状态。登录与首页用山岚线稿识别产品，业务面板以工作内容为主。

## Whitespace principles

图标与标题紧邻，同组控件使用小间距，分区加大留白。缩窄时先换行，保持输入标签、操作与焦点可见。

## Forbidden practices

所有样式统一检查间距、圆角、字号、固定组件尺寸、定位偏移、弹性布局和栅格列宽。执行 npm run check:design，不保留历史豁免。断点条件继续使用 CSS 媒体查询。禁用伪造业务数据、越权入口和缺失数据填零。窄屏不得用隐藏页面溢出来截断操作。

当前版本已移除历史样式清单。迁移旧分支时，若仍保留 `scripts/legacy-styles.json`，日常检查会报告未清理的登记。修复全部声明后可用 `npm run check:design -- --prune` 清空旧登记，再移除空文件。检查始终按实际样式判定。

## Token map

项目入口 src/main.ts 加载 src/styles/tokens.css。--space-1/2/3/4/5/6/8 为 4/8/12/16/24/32/48。--unit-N 使用 Fluent 同值间距。--fs-xs/base/2xl 为 12/14/28，--type-subtitle 为 20。沿用 --radius-sm/--radius/--radius-lg/--radius-pill 和 --header-h、--sidenav-w。--surface、--border、--text、--primary、--primary-soft 按主题切换。--landscape、--horizon 为插图前景与背景。原项目圆角和辅助字号为兼容保留项，来源为 c8c626e 的 tokens.css、LoginView.vue 和 work.css。

--type-touch 为 16px，--type-display 为 32px。登录区 --login-narrow 与 --login-wide 保留原值。品牌色覆盖原有主题槽位。源文件统一 LF，审核变更后用 shasum -a 256 src/styles/tokens.css 同步下方记录。

## 既有页面迁移与项目尺寸

2026-12-28 复核项目现有组件后统一以下用途。下列业务尺寸属于岚序的项目决策，Fluent 2 继续提供全局间距和基础字阶。

- --work-gap 和 --work-group-gap 控制工作区同组与分组留白，紧凑、默认、宽松分别为 4/8、8/12、12/20。密度不再改写基础间距。手机和粗指针的相邻控件以 --nav-touch-min 预留 44 像素，复选框使用对应标签扩大点击范围。
- --type-section 供页标题和指标在窄屏使用，--type-inline-code 适配段内等宽字，--radius-xs 用于图例形状和搜索命中，--hairline 用于分隔及辅助阅读内容。
- --sidenav-work 和 --card-min-phone 约束业务导航与窄屏卡片。--drawer-max 与 --drawer-max-wide 保留详情抽屉 560 和 1040 像素两档上限，手机边距取页面留白。--dialog-max、--palette-max、--popover-max、--panel-max 与 --form-max-wide 分别用于对话框、命令面板、弹出菜单、信息面板和宽表单。
- --field-*、--column-*、--stat-min* 分别控制表单、表格和统计卡片，--table-wide 限制宽表最小宽度。--label-short 与 --term-width 按短标签和等宽内容分栏。--empty-min、--result-min、--preview-max 和 --scroll-* 分别约束空状态、执行结果、附件预览和可滚动的明细。

页面宽度使用 --content-max（100%），--content-max-wide 引用同一令牌，边距使用 --page-px。

顶栏的 --header-options-w 为项目自定的 240px，可同时容纳中文标签、主题和密度按钮。窄屏按页面边距收窄，最大高度受动态视口与安全区约束。宽度至少 480px 且高度不超过 375px 时，两组操作按列排列，Tab 顺序与列内阅读方向一致。可用空间不足时在顶栏下方独立滚动。面板承载不同类型的原生操作，使用有名称的控件组。主题切换保持前景和背景同步，跟随系统时响应设备偏好，明确选择的深浅主题优先。

快捷键帮助沿用项目的 440px 弹窗宽度上限，登记为 --shortcuts-w。短屏保留标题和关闭按钮，键盘可进入内容区域滚动到最后一条说明。

操作确认框以 --confirmation-w 保留原有 440px 上限。标题和动作始终可见，长说明单独滚动，溢出时显示提示且可用键盘进入正文。高度至少 640px 时弹窗最多占动态视口高度的 80%，短屏按可用空间收窄。取消默认获得焦点，提交按钮写明业务后果。窄屏和短屏的内边距从 --space-5 收到 --space-4。

凭证面板沿用原有 320px 上限，登记为 --credential-panel-w。输入独占一行，取消与保存按 --space-2 分开，触屏按钮最小高度使用 --nav-touch-min。凭证覆盖账号时提示占据顶栏下方的文档流，保留直接清除入口。短屏登录与注册按内容高度滚动，错误提示应出现在当前视口。原生表单确认优先保留输入法和候选项行为。

对话页的工具、参数和智能体入口按组排列，展开的表单可以占满一行。消息区单独回看，短屏允许工作区上下滚动，输入框不遮挡消息。高度不超过 640px 时将输入框最小高度调到 --unit-56，保留两行输入和底部安全区。会话菜单常规使用 --popover-max，在宽度至少 480px、高度不超过 480px 时三个操作同排，长编号可独立滚动。字号和点击区域仍沿用触控约定。

tokens.css SHA256 81ea838a8da0964b3c37a466addfe634ae41c4da5530df07133d6e2b5cb4ef7e
