# 贡献指南 · Contributing

[快速开始](README.md#快速开始) · [Quick start](README_EN.md#quick-start) · [开发规范](AGENTS.md) · [安全报告](SECURITY.md)

1. 搜索[已有问题](https://github.com/lirji/langchain4j-platform/issues)，说明影响、复现步骤或使用场景。安全问题按上方渠道私下报告。
2. 从最新 main 创建独立分支。参考[开发指南](docs/参考/developer-guide.md)，跨服务 DTO 放在 platform-protocol。Agent 编排改动在[关联仓库](https://github.com/lirji/platform-agentscope)单独提交，PR 相互链接。
3. 按改动选择验证，保留项目必检项。Java 先安装锁定的 IAM SDK，前端需 Node.js（CI 使用 22）和 npm。以下命令在仓库根目录执行。

```bash
# Java example
mvn -pl knowledge-service -am test
# Cross-repository contracts
bash deploy/sync-agent-contracts.sh
# Portal
(cd capability-showcase-frontend && npm ci && npm run type-check && npm test && npm run build)
```

修改技能、Agent、评测工具或 GoldenCase 时执行 [AGENTS.md](AGENTS.md) 的五项检查。真实模型评测及沙箱冒烟需明确授权。用 `fix(knowledge): ...` 等 Conventional Commits 标题，提交前检查暂存差异，排除密钥和本机配置。按 [PR 模板](.github/PULL_REQUEST_TEMPLATE.md) 说明行为变化、测试、兼容性和回滚方式。

## English

Search [issues](https://github.com/lirji/langchain4j-platform/issues) first. Branch from current main, keep shared DTOs in platform-protocol and link separate Python changes. Follow the [setup guide](README_EN.md#quick-start) before running the relevant commands above. Portal checks require Node.js (22 in CI) and npm. Run all five checks in [AGENTS.md](AGENTS.md) for skill, agent, evaluation or GoldenCase changes. Live model benchmarks and sandbox smoke tests require explicit authorization.

Use Conventional Commits, exclude credentials and local configuration, and describe validation, compatibility and rollback in the [PR template](.github/PULL_REQUEST_TEMPLATE.md). Follow [SECURITY.md](SECURITY.md) for sensitive reports.
