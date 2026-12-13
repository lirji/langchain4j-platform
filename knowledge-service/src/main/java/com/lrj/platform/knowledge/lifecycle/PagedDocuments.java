package com.lrj.platform.knowledge.lifecycle;

import java.util.Comparator;
import java.util.List;

/**
 * 文档列表的分页信封（{@code GET /rag/documents?page=&size=} 返回）。
 * 分页发生在租户隔离与文档级授权过滤 <strong>之后</strong>，因此 {@link #total} 是"当前调用方可见"的总条数，
 * 而非该分区全部文档数——保证与 {@link DocumentService#list(boolean)} 的可见性语义一致。
 *
 * @param items      本页文档（已按 {@code uploadedAt} 降序、{@code docId} 升序稳定排序）
 * @param page       当前页码，1-based；服务端已 clamp 到 {@code [1, totalPages]}
 * @param size       页大小；服务端已 clamp 到 {@code [1, MAX_PAGE_SIZE]}
 * @param total      过滤后总条数（可见文档总数）
 * @param totalPages 总页数 {@code ceil(total/size)}，至少为 1（total=0 时也返回 1，便于前端展示"第 1/1 页"）
 */
public record PagedDocuments(
        List<DocumentInfo> items,
        int page,
        int size,
        long total,
        int totalPages) {

    static PagedDocuments slice(List<DocumentInfo> all, int page, int safeSize) {
        long total = all.size();
        int totalPages = total == 0 ? 1 : (int) ((total + safeSize - 1) / safeSize);
        int safePage = Math.min(Math.max(page, 1), totalPages);
        int from = (safePage - 1) * safeSize;
        int to = (int) Math.min((long) from + safeSize, total);
        List<DocumentInfo> items = from >= total ? List.of() : List.copyOf(all.subList(from, to));
        return new PagedDocuments(items, safePage, safeSize, total, totalPages);
    }

    /**
     * 稳定排序：最近上传优先（{@code uploadedAt} 降序），同刻以 {@code docId} 升序兜底。
     * registry 底层（内存 map / Redis HVALS）迭代序不确定，分页翻页必须有确定序，否则同一文档可能在多页重复/漏出。
     */
    static List<DocumentInfo> sorted(List<DocumentInfo> docs) {
        return docs.stream()
                .sorted(Comparator
                        .comparing(DocumentInfo::uploadedAt,
                                Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(DocumentInfo::docId))
                .toList();
    }
}
