package com.lrj.platform.knowledge.lifecycle;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Per-tenant 文档级元数据注册表：{@code tenantId -> docId -> DocumentInfo}。
 * EmbeddingStore 存 segment 级数据（向量），这里存"一个文档=多 segment"的逻辑视图，
 * 列表 / 详情 / 删除 / 版本管理从这里读。
 *
 * <p>两个实现按 {@code app.rag.registry.store} 切换：
 * <ul>
 *   <li>{@link InMemoryDocumentRegistry}（默认）— 进程内存，重启即丢。单实例 / 本地开发够用。</li>
 *   <li>{@link RedisDocumentRegistry}（{@code redis}）— 持久化，重启 / 多实例后 {@code GET /rag/documents}
 *       仍列得出。生产知识库（kb profile）用这个，跟持久化向量库（Milvus）配套。</li>
 * </ul>
 *
 * <p>注意：registry 与 EmbeddingStore 是两套存储，需配置上保持一致 —— 持久化向量库就该配持久化
 * registry，否则会出现"向量还在但列表空"（重启后 list 返回 [] 但 RAG 仍答得出）的割裂。
 */
public interface DocumentRegistry {

    void put(DocumentInfo info);

    /** 新版本只允许从前一版本提交；同版本仅接受完全相同的元数据重放，旧版本不能回退可见性。 */
    default boolean commitVersion(DocumentInfo info) {
        throw new UnsupportedOperationException("registry does not support atomic version commit");
    }

    /** 按版本原子退役并保留墓碑；重复退役幂等，旧worker不得复活此文档ID。 */
    default boolean retireVersion(String tenantId, String docId, long expectedVersion) {
        throw new UnsupportedOperationException("registry does not support atomic retirement");
    }

    Optional<DocumentInfo> get(String tenantId, String docId);

    /** 读取单个分区内已提交且未退役的版本。缺失项不进入结果，调用方不能放行。 */
    default Map<String, Integer> committedVersions(String tenantId, Set<String> docIds) {
        Map<String, Integer> versions = new java.util.HashMap<>();
        for (String id : docIds) {
            com.lrj.platform.security.RequestDeadlineContext.requireActive();
            get(tenantId, id).filter(info -> !info.deleted()).ifPresent(info -> versions.put(id, info.version()));
        }
        return versions;
    }

    /** 维护预检必须包含墓碑，不能以面向用户的可见列表推断分区为空。 */
    default List<DocumentInfo> inventory(String tenant,int limit) {
        throw new UnsupportedOperationException("INDEX_INVENTORY_UNSUPPORTED");
    }

    List<DocumentInfo> list(String tenantId);

    /** 仅供无需逐文档判权的分区使用。未启用索引时交由服务走原路径。 */
    default Optional<PagedDocuments> indexedPage(String tenantId, int page, int size) {
        return Optional.empty();
    }

    /** 受管退役在同一份快照的写保护内先提交目录墓碑，再保留注册表墓碑。 */
    default boolean retireIfCurrent(DocumentInfo observed, GuardedWrite beforeRetire) {
        throw new UnsupportedOperationException("registry does not support guarded retirement");
    }

    /** 仅移除本次读取到的版本，期间若有其他写入获胜，返回空。 */
    default Optional<DocumentInfo> remove(String tenantId, String docId) {
        return get(tenantId, docId).filter(info -> removeIfCurrent(info, check -> { }));
    }

    /** 先原子核对并占用当前文档，再执行撤权和清理。占用失败时不得调用清理逻辑。 */
    default boolean removeIfCurrent(DocumentInfo observed, GuardedWrite cleanup) {
        return applyIfCurrent(new Change(observed, null), cleanup);
    }

    /** 创建时 before 为空，删除时 after 为空。同步覆盖只能从判权时看到的快照推进一版。 */
    record Change(DocumentInfo before, DocumentInfo after) {
        public Change {
            if (before == null && after == null) throw new IllegalArgumentException("empty change");
            if (before != null && before.deleted()) throw new IllegalArgumentException("retired document");
            if (after != null && (after.deleted() || after.version() != (before == null ? 1L : before.version() + 1L)
                    || before != null && (!before.tenantId().equals(after.tenantId())
                    || !before.docId().equals(after.docId())))) {
                throw new IllegalArgumentException("invalid document transition");
            }
        }

        DocumentInfo target() {
            return after == null ? before : after;
        }
    }

    /** 在外部写入前占用快照，回调成功后原子切换元数据。与异步任务的幂等重放分开。 */
    default boolean applyIfCurrent(Change change, GuardedWrite write) {
        return withGuard(change, write, true);
    }

    /** 异步任务每个派生写入阶段单独占用文档，成功后只释放占用，最终由注册表阶段发布。 */
    default boolean stageIfCurrent(Change change, GuardedWrite write) {
        if (change.after() == null) throw new IllegalArgumentException("missing candidate");
        return withGuard(change, write, false);
    }

    /** 发布与准备共用快照校验和互斥范围。 */
    boolean withGuard(Change change, GuardedWrite write, boolean publish);

    @FunctionalInterface
    interface GuardedWrite {
        /** 外部操作前校验写入资格，失去资格立即中止，不能继续改动其他存储。 */
        void run(Runnable checkOwnership);
    }

    /** 维护扫描按页推进；空页不代表结束，游标不持有连接，可跨调度轮次使用。 */
    MaintenanceScan maintenanceScan(int pageSize);

    /** 只有全部sink成功的连续版本才记为已清理；检查点与registry采用同一持久化级别。 */
    long cleanedThrough(String tenantId, String docId);

    /** 条件推进避免并发worker、文档重建或版本变更写入过期检查点。 */
    boolean markCleaned(DocumentInfo observed, long previous, long cleaned);

    interface MaintenanceScan {
        List<DocumentInfo> nextPage();
        boolean exhausted();
    }

    /** 仅给 actuator / debug 用 —— 返回全部租户的浅快照。 */
    Map<String, Collection<DocumentInfo>> snapshotAll();
}
