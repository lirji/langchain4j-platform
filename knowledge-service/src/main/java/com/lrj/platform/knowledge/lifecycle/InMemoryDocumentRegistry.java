package com.lrj.platform.knowledge.lifecycle;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 进程内存的 {@link DocumentRegistry}（默认）。重启即丢 —— 单实例 / 本地开发够用。
 * 多实例 / 重启需持久化时切 {@link RedisDocumentRegistry}（{@code app.rag.registry.store=redis}）。
 */
@Component
@ConditionalOnProperty(name = "app.rag.registry.store", havingValue = "in-memory", matchIfMissing = true)
public class InMemoryDocumentRegistry implements DocumentRegistry {

    private final ConcurrentMap<String, ConcurrentMap<String, DocumentInfo>> map = new ConcurrentHashMap<>();

    // 占用与写入按同一文档串行检查，外部清理期间不持有 ConcurrentHashMap 的桶锁。
    private final java.util.Set<DocumentInfo> deleting = ConcurrentHashMap.newKeySet();

    private final ConcurrentMap<String, ConcurrentMap<String, Long>> cleaned = new ConcurrentHashMap<>();

    @Override
    public void put(DocumentInfo info) {
        map.computeIfAbsent(info.tenantId(), k -> new ConcurrentHashMap<>())
                .compute(info.docId(), (key, current) -> {
                    if (current != null && (current.deleted() || deleting.contains(current))) throw new IllegalStateException("document retired or deleting");
                    return info;
                });
    }

    /** 在同一文档的 compute 内校验并提交，防止旧 worker 覆盖较新版本。 */
    @Override
    public boolean commitVersion(DocumentInfo info) {
        var accepted = new java.util.concurrent.atomic.AtomicBoolean();
        map.computeIfAbsent(info.tenantId(), key -> new ConcurrentHashMap<>()).compute(info.docId(), (key, current) -> {
            if (current != null && (current.deleted() || deleting.contains(current))) return current;
            int version = current == null ? 0 : current.version();
            if (version == info.version()) { accepted.set(true); return current; }
            if (version + 1 == info.version()) { accepted.set(true); return info; }
            return current;
        });
        return accepted.get();
    }

    /** 同一文档的compute同时校验版本并保存墓碑，拒绝与新版本提交交错。 */
    @Override
    public boolean retireVersion(String tenantId, String docId, long expectedVersion) {
        var accepted = new java.util.concurrent.atomic.AtomicBoolean();
        map.computeIfAbsent(tenantId, key -> new ConcurrentHashMap<>()).computeIfPresent(docId, (key, current) -> {
            if (deleting.contains(current) || current.version() != expectedVersion) return current;
            accepted.set(true); return current.tombstone();
        });
        return accepted.get();
    }

    @Override
    public Optional<DocumentInfo> get(String tenantId, String docId) {
        ConcurrentMap<String, DocumentInfo> tenantMap = map.get(tenantId);
        if (tenantMap == null) return Optional.empty();
        return Optional.ofNullable(tenantMap.get(docId)).filter(info -> !info.deleted());
    }

    @Override
    public List<DocumentInfo> list(String tenantId) {
        ConcurrentMap<String, DocumentInfo> tenantMap = map.get(tenantId);
        if (tenantMap == null) return List.of();
        return tenantMap.values().stream().filter(info -> !info.deleted()).toList();
    }

    @Override
    public boolean removeIfCurrent(DocumentInfo observed, DeleteCleanup cleanup) {
        var docs = map.get(observed.tenantId());
        if (docs == null || observed.deleted()) return false;
        var acquired = new java.util.concurrent.atomic.AtomicBoolean();
        docs.computeIfPresent(observed.docId(), (id, current) -> {
            if (current.equals(observed)) acquired.set(deleting.add(current));
            return current;
        });
        if (!acquired.get()) return false;
        try {
            cleanup.run(() -> { });
            docs.compute(observed.docId(), (id, current) -> {
                if (!observed.equals(current)) throw new IllegalStateException("document changed during deletion");
                cleaned.computeIfAbsent(observed.tenantId(), ignored -> new ConcurrentHashMap<>()).remove(id);
                return null;
            });
            return true;
        } finally {
            deleting.remove(observed);
        }
    }

    /** 弱一致迭代不会复制全量文档，新增项最迟在下一轮扫描处理。 */
    @Override
    public MaintenanceScan maintenanceScan(int pageSize) {
        if (pageSize < 1) throw new IllegalArgumentException("positive page size required");
        var iterator = map.values().stream().flatMap(docs -> docs.values().stream()).iterator();
        return new MaintenanceScan() {
            public List<DocumentInfo> nextPage() {
                var page = new java.util.ArrayList<DocumentInfo>();
                while (page.size() < pageSize && iterator.hasNext()) page.add(iterator.next());
                return List.copyOf(page);
            }
            public boolean exhausted() { return !iterator.hasNext(); }
        };
    }

    @Override
    public long cleanedThrough(String tenant, String doc) {
        return cleaned.getOrDefault(tenant, new ConcurrentHashMap<>()).getOrDefault(doc, 0L);
    }

    @Override
    public boolean markCleaned(DocumentInfo observed, long previous, long next) {
        var accepted = new java.util.concurrent.atomic.AtomicBoolean();
        map.computeIfAbsent(observed.tenantId(), ignored -> new ConcurrentHashMap<>()).computeIfPresent(observed.docId(), (id, current) -> {
            var progress = cleaned.computeIfAbsent(observed.tenantId(), ignored -> new ConcurrentHashMap<>());
            if (current.equals(observed) && progress.getOrDefault(id, 0L) == previous && next == previous + 1) {
                progress.put(id, next); accepted.set(true);
            }
            return current;
        });
        return accepted.get();
    }

    @Override
    public Map<String, Collection<DocumentInfo>> snapshotAll() {
        Map<String, Collection<DocumentInfo>> out = new LinkedHashMap<>();
        map.forEach((tenant, docs) -> out.put(tenant, List.copyOf(docs.values())));
        return out;
    }
}
