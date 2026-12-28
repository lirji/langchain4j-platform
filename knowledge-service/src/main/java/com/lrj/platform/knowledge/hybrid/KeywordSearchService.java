package com.lrj.platform.knowledge.hybrid;

import com.lrj.platform.knowledge.DocumentMirror;
import com.lrj.platform.security.TenantContext;
import dev.langchain4j.data.segment.TextSegment;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 混合检索中的关键词（词法）检索分支：在 {@link DocumentMirror} 的当前租户分区内，用 {@link KeywordTokenizer}
 * 分词后按查询/片段 token 重叠比例打分排序，返回 {@link KeywordHit}。严格租户隔离（仅读当前租户分区），
 * 可选并入公共/共享库分区；支持按 category 过滤。
 */
@Service
public class KeywordSearchService {

    @org.springframework.beans.factory.annotation.Value("${app.rag.hybrid.bm25:false}")
    private boolean bm25;

    private final DocumentMirror documentMirror;
    private final KeywordTokenizer tokenizer;

    public KeywordSearchService(DocumentMirror documentMirror, KeywordTokenizer tokenizer) {
        this.documentMirror = documentMirror;
        this.tokenizer = tokenizer;
    }

    public List<KeywordHit> search(String query, int maxResults, String category) {
        return search(query, maxResults, category, null);
    }

    /**
     * @param publicTenantId 公共/共享库保留分区；非空时在隔离查当前租户分区的基础上并入该分区（读取不破坏隔离）。
     */
    public List<KeywordHit> search(String query, int maxResults, String category, String publicTenantId) {
        return search(query, maxResults, category, publicTenantId, null);
    }

    /** 文档范围先于打分和截断生效。 */
    public List<KeywordHit> search(String query, int maxResults, String category, String publicTenantId,
                                   java.util.Set<String> documentIds) {
        Set<String> queryTokens = tokenizer.tokenize(query);
        if (queryTokens.isEmpty() || maxResults <= 0) {
            return List.of();
        }
        String tenantId = TenantContext.current().tenantId();
        // Strong isolation: read only the current tenant's partition, never the global list.
        Stream<TextSegment> pool = documentMirror.all(tenantId).stream();
        if (publicTenantId != null && !publicTenantId.isBlank() && !publicTenantId.equals(tenantId)) {
            pool = Stream.concat(pool, documentMirror.all(publicTenantId).stream());
        }
        var scoped = pool
                .filter(segment -> documentIds == null || documentIds.contains(
                        Objects.toString(segment.metadata().getString("docId"), "")))
                .filter(segment -> matchesCategory(segment, category));
        var top = new TopHits(maxResults);
        if (bm25) {
            rank(scoped, queryTokens, top);
        } else {
            scoped.forEachOrdered(segment -> {
                com.lrj.platform.security.RequestDeadlineContext.requireActive();
                var words = tokenizer.tokenize(segment.text());
                int overlap = 0;
                for (String token : queryTokens) if (words.contains(token)) overlap++;
                if (overlap != 0) top.offer((double) overlap / queryTokens.size(), segment);
            });
        }
        return top.result();
    }

    /** 保留授权范围内的文档长度及命中的查询词，未命中的正文词集在本轮循环后即可回收。 */
    private void rank(Stream<TextSegment> pool, Set<String> query, TopHits top) {
        record Candidate(TextSegment segment, int length, List<String> matches) {}
        var candidates = new java.util.ArrayList<Candidate>();
        var frequency = new java.util.HashMap<String, Integer>();
        long total = 0;
        int count = 0;
        var iterator = pool.iterator();
        while (iterator.hasNext()) {
            com.lrj.platform.security.RequestDeadlineContext.requireActive();
            var segment = iterator.next();
            var words = tokenizer.tokenize(segment.text());
            total += words.size();
            count++;
            var matches = query.stream().filter(words::contains).toList();
            if (matches.isEmpty()) continue;
            for (String term : matches) frequency.merge(term, 1, Integer::sum);
            candidates.add(new Candidate(segment, words.size(), matches));
        }
        if (candidates.isEmpty()) return;
        double average = (double) total / count;
        for (var candidate : candidates) {
            com.lrj.platform.security.RequestDeadlineContext.requireActive();
            double norm = 2.2 / (1 + 1.2 * (0.25 + 0.75 * candidate.length() / average));
            double score = 0;
            for (String term : candidate.matches()) {
                score += norm * Math.log((count + 1.0) / (frequency.get(term) + 0.5));
            }
            if (score > 0) top.offer(score / (1 + score), candidate.segment());
        }
    }

    /** 堆顶保存最弱候选。同分优先保留先出现的片段，与稳定全量排序及公共库合并顺序一致。 */
    private static final class TopHits {
        private record Entry(KeywordHit hit, int order) {}
        private static final Comparator<Entry> BEST = Comparator
                .comparingDouble((Entry entry) -> entry.hit().score()).reversed().thenComparingInt(Entry::order);
        private final java.util.PriorityQueue<Entry> heap = new java.util.PriorityQueue<>(BEST.reversed());
        private final int limit;
        private int order;

        TopHits(int limit) { this.limit = limit; }

        void offer(double score, TextSegment segment) {
            if (heap.size() == limit) {
                if (score <= heap.element().hit().score()) return;
                heap.remove();
            }
            heap.add(new Entry(new KeywordHit(score, segment), order++));
        }

        List<KeywordHit> result() {
            return heap.stream().sorted(BEST).map(Entry::hit).toList();
        }
    }

    private static boolean matchesCategory(TextSegment segment, String category) {
        return category == null
                || category.isBlank()
                || Objects.equals(category, segment.metadata().getString("category"));
    }

    public record KeywordHit(double score, TextSegment segment) {}
}
