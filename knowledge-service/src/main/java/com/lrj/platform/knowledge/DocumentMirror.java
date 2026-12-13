package com.lrj.platform.knowledge;

import dev.langchain4j.data.segment.TextSegment;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * In-process mirror of ingested segments, physically partitioned per tenant so the hybrid keyword
 * index shares the same collection-per-tenant strong isolation as the vector store: one tenant's
 * segments never live in another tenant's partition.
 */
@Component
public class DocumentMirror {

    private static final String UNKNOWN_TENANT = "__unknown__";

    private final ConcurrentMap<String, List<TextSegment>> byTenant = new ConcurrentHashMap<>();

    /** 按租户一次发布整批快照，查询可继续读取旧快照。 */
    public void add(List<TextSegment> newSegments) {
        var batches = new HashMap<String, List<TextSegment>>();
        for (TextSegment segment : newSegments) {
            batches.computeIfAbsent(tenantOf(segment), key -> new ArrayList<>()).add(segment);
        }
        batches.forEach((tenant, batch) -> byTenant.compute(tenant, (key, current) -> {
            if (current == null) return List.copyOf(batch);
            var merged = new ArrayList<TextSegment>(current.size() + batch.size());
            merged.addAll(current);
            merged.addAll(batch);
            return List.copyOf(merged);
        }));
    }

    /** All segments across every tenant (aggregate view; prefer {@link #all(String)} for tenant-scoped reads). */
    public List<TextSegment> all() {
        List<TextSegment> aggregate = new ArrayList<>();
        byTenant.values().forEach(aggregate::addAll);
        return List.copyOf(aggregate);
    }

    /** Segments belonging to a single tenant partition only. */
    public List<TextSegment> all(String tenantId) {
        return byTenant.getOrDefault(tenantId == null || tenantId.isBlank() ? UNKNOWN_TENANT : tenantId, List.of());
    }

    public int size() {
        return byTenant.values().stream().mapToInt(List::size).sum();
    }

    /** 删除与追加在同一分区内串行，只统计本次实际删除的片段。 */
    public int removeWhere(Predicate<TextSegment> predicate) {
        var removed = new AtomicInteger();
        byTenant.keySet().forEach(tenant -> byTenant.computeIfPresent(tenant, (key, current) -> {
            var kept = new ArrayList<>(current);
            if (!kept.removeIf(predicate)) return current;
            removed.addAndGet(current.size() - kept.size());
            return kept.isEmpty() ? null : List.copyOf(kept);
        }));
        return removed.get();
    }

    private static String tenantOf(TextSegment segment) {
        if (segment != null && segment.metadata() != null) {
            String tenantId = segment.metadata().getString("tenantId");
            if (tenantId != null && !tenantId.isBlank()) {
                return tenantId;
            }
        }
        return UNKNOWN_TENANT;
    }
}
