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
    private record DocumentKey(String tenant, String doc) { }
    private final java.util.Set<DocumentKey> writing = ConcurrentHashMap.newKeySet();

    private final ConcurrentMap<String, ConcurrentMap<String, Long>> cleaned = new ConcurrentHashMap<>();

    private boolean unavailable(DocumentInfo info, DocumentInfo current) {
        return (current != null && current.deleted()) || writing.contains(new DocumentKey(info.tenantId(), info.docId()));
    }

    @Override
    public void put(DocumentInfo info) {
        map.computeIfAbsent(info.tenantId(), k -> new ConcurrentHashMap<>())
                .compute(info.docId(), (key, current) -> {
                    if (unavailable(info, current)) throw new IllegalStateException("document retired or busy");
                    return info;
                });
    }

    /** 在同一文档的 compute 内校验并提交，防止旧 worker 覆盖较新版本。 */
    @Override
    public boolean commitVersion(DocumentInfo info) {
        if (info.deleted() || info.version() < 1) return false;
        var accepted = new java.util.concurrent.atomic.AtomicBoolean();
        map.computeIfAbsent(info.tenantId(), key -> new ConcurrentHashMap<>()).compute(info.docId(), (key, current) -> {
            if (unavailable(info, current)) return current;
            int version = current == null ? 0 : current.version();
            if (version == info.version()) { accepted.set(info.equals(current)); return current; }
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
            if (writing.contains(new DocumentKey(tenantId, docId)) || current.version() != expectedVersion) return current;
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
    public List<DocumentInfo> inventory(String tenant,int limit) {
        var docs=map.get(tenant);
        if (docs==null) return List.of();
        if (limit<1 || docs.size()>limit) throw new IllegalStateException("INDEX_INVENTORY_LIMIT");
        return List.copyOf(docs.values());
    }

    @Override
    public List<DocumentInfo> list(String tenantId) {
        ConcurrentMap<String, DocumentInfo> tenantMap = map.get(tenantId);
        if (tenantMap == null) return List.of();
        return tenantMap.values().stream().filter(info -> !info.deleted()).toList();
    }

    @Override
    public boolean withGuard(Change change, GuardedWrite write, boolean publish) {
        return guarded(change,write,publish,change.after());
    }

    @Override
    public boolean retireIfCurrent(DocumentInfo observed, GuardedWrite beforeRetire) {
        return guarded(new Change(observed,null),beforeRetire,true,observed.tombstone());
    }

    private boolean guarded(Change change, GuardedWrite write, boolean publish, DocumentInfo result) {
        var target = change.target();
        var key = new DocumentKey(target.tenantId(), target.docId());
        var docs = map.computeIfAbsent(key.tenant(), ignored -> new ConcurrentHashMap<>());
        var acquired = new java.util.concurrent.atomic.AtomicBoolean();
        docs.compute(key.doc(), (id, current) -> {
            if (java.util.Objects.equals(current, change.before())) acquired.set(writing.add(key));
            return current;
        });
        if (!acquired.get()) return false;
        try {
            write.run(() -> { });
            if (!publish) return true;
            docs.compute(key.doc(), (id, current) -> {
                if (!java.util.Objects.equals(change.before(), current))
                    throw new IllegalStateException("document changed during write");
                if (result == null) {
                    cleaned.computeIfAbsent(key.tenant(), ignored -> new ConcurrentHashMap<>()).remove(id);
                }
                return result;
            });
            return true;
        } finally {
            writing.remove(key);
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
