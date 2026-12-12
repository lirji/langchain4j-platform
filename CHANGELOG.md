# 变更摘要 · Changelog

[首页](README.md) · [完整历史](https://github.com/lirji/langchain4j-platform/commits/main/) · [早期专题记录](docs/变更记录.md)

## 未发布 · Unreleased

- 重组中英文项目首页，新增六张桌面门户实拍、架构图和[运行手册](docs/参考/platform-guide.md)。Bilingual landing pages, six desktop captures and setup guide.
- [c35774c](https://github.com/lirji/langchain4j-platform/commit/c35774c) · GoldenCase v3.8 增加图存储、图片 OCR 和知识服务角色隔离验收。New regression cases for graph storage, OCR and role isolation.
- [0e1171f](https://github.com/lirji/langchain4j-platform/commit/0e1171f) · 知识服务迁移到 Jackson 3，移除旧版 Boot 自动装配，保留旧数据兼容测试。Knowledge ingestion now uses Jackson 3 with legacy record tests.
- [926ee4b](https://github.com/lirji/langchain4j-platform/commit/926ee4b) · 异步任务、渠道与 A2A 状态迁移至 Jackson 3。Migrated task, channel and A2A serialization.
- [f4d6cc0](https://github.com/lirji/langchain4j-platform/commit/f4d6cc0) · 镜像构建按服务下载已验证的 JAR。Image jobs download only the verified service JAR.
