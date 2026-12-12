# 路线图 · Roadmap

[首页](README.md) · [English](README_EN.md) · [变更摘要](CHANGELOG.md)

以下按验收条件列出候选工作，不承诺发布日期。These are proposals, with no release dates attached.

| 方向 / Area | 现状 / Baseline | 下一步与验收 / Next check |
| --- | --- | --- |
| [Harness](docs/平台工程/harness-implementation.md) | GoldenCase v3.8 的 50 项中有 26 项具备独立行为验收 | 为其余 24 项逐步补充修复版和缺陷版对照，区分断言失败与环境错误。Compare fixed and defective revisions using independent assertions. |
| [JSON 兼容性](platform-security/pom.xml) | 平台生产代码已迁移 Jackson 3，JWT 间接依赖 Jackson 2 | 评估替代方案，验证新旧令牌互读、声明兼容与拒绝路径后再决定是否替换。Verify token compatibility and rejection cases before changing adapters. |
| [门户展示](capability-showcase-frontend/) | 首页已展示六张桌面实拍，包括检索命中、DAG 编辑与 ChatBI 表结构 | 后续在隔离租户验证 Agent 执行和记忆治理，检查脱敏后再录制演示。Record agent execution and memory controls with sanitized test data. |

**待维护者决定** · 选择主仓库许可证，确认私密安全报告渠道。Maintainers still need to choose a license and confirm a private reporting channel.
