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

## 契约测试与 IDEA 导入

Java 服务之间的 Spring Cloud Contract 测试通过 `-Pcontract` 启用。上面的 `sync-agent-contracts.sh` 单独校验跨仓库的 Agent 契约。

**验证消费端。** 在仓库根目录依次执行以下命令，两步使用同一个 Maven 本地仓库。第一步安装提供端的 stub JAR，跳过测试执行。第二步让 `conversation-service` 加载 `knowledge-service` 的 stub，让 `interop-service` 加载 `agent-service` 的 stub。

```bash
mvn -Pcontract -pl knowledge-service,agent-service -am -DskipTests install
mvn -Pcontract -pl conversation-service,interop-service -am test \
  -Dtest=KnowledgeStubRunnerContractTest,AgentStubRunnerContractTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

`-am` 会带上依赖模块，因此允许这些模块没有匹配的测试。请核对日志中两个指定测试类各执行了 1 个测试，跳过数均为 0。契约变更后重新执行两步，避免使用旧 stub。

**排查源码目录警告。** 如果标准路径 `src/main/java` 下的文件提示位于源码根目录之外，先用与 IDEA 一致的 JDK、Maven 设置和 Profile 运行 `mvn validate`，勾选了 `contract` 时运行 `mvn -Pcontract validate`。解决首个 Maven 报错后，在 Maven 面板执行 **Reload All Maven Projects**。确认 `src/main/java` 显示为蓝色源码目录。如旧提示仍在，重新打开文件，无需移动源码。

## English

Search [issues](https://github.com/lirji/langchain4j-platform/issues) first. Branch from current main, keep shared DTOs in platform-protocol and link separate Python changes. Follow the [setup guide](README_EN.md#quick-start) before running the relevant commands above. Portal checks require Node.js (22 in CI) and npm. Run all five checks in [AGENTS.md](AGENTS.md) for skill, agent, evaluation or GoldenCase changes. Live model benchmarks and sandbox smoke tests require explicit authorization.

Use Conventional Commits, exclude credentials and local configuration, and describe validation, compatibility and rollback in the [PR template](.github/PULL_REQUEST_TEMPLATE.md). Follow [SECURITY.md](SECURITY.md) for sensitive reports.

### Contract tests and IDEA import

Use `-Pcontract` for Spring Cloud Contract tests between Java services. The separate `sync-agent-contracts.sh` check covers cross-repository Agent contracts.

**Verify the consumers.** Run both commands from the repository root with the same local Maven repository. The first installs provider stub JARs without running tests. The second tests `conversation-service` against the `knowledge-service` stub and `interop-service` against the `agent-service` stub.

```bash
mvn -Pcontract -pl knowledge-service,agent-service -am -DskipTests install
mvn -Pcontract -pl conversation-service,interop-service -am test \
  -Dtest=KnowledgeStubRunnerContractTest,AgentStubRunnerContractTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

The Surefire flag allows upstream modules added by `-am` to have no matching tests. Check that each named class ran one test with zero skips. Repeat both steps after changing contracts to refresh the stubs.

**Troubleshoot source root warnings.** If IDEA flags Java files under `src/main/java` as outside the source root, match the IDE’s JDK, Maven settings and active profiles. Run `mvn validate` or `mvn -Pcontract validate` if the profile is enabled. Resolve the first Maven error, then select **Reload All Maven Projects** in the Maven tool window. Check that `src/main/java` is marked as a blue source folder. Reopen the file if the warning persists. Leave the source files in place.
