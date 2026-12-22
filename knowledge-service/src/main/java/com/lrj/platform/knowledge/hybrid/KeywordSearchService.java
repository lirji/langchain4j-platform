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
        if (bm25) return rank(scoped.toList(), queryTokens, maxResults);
        return scoped
                .map(segment -> toHit(segment, queryTokens))
                .filter(hit -> hit.score() > 0.0)
                .sorted(Comparator.comparingDouble(KeywordHit::score).reversed())
                .limit(maxResults)
                .toList();
    }

    /** 分词器返回去重集合，按二值词频计算 BM25。统计量仅来自请求范围，避免其他租户影响排序。 */
    private List<KeywordHit> rank(List<TextSegment> pool, Set<String> query, int limit) {
        var tokens = pool.stream().map(s -> tokenizer.tokenize(s.text())).toList();
        var frequency = new java.util.HashMap<String, Integer>();
        long total = 0;
        for (var words : tokens) {
            total += words.size();
            for (String term : words) {
                if (query.contains(term)) frequency.merge(term, 1, Integer::sum);
            }
        }
        if (frequency.isEmpty()) return List.of();
        double average = (double) total / pool.size();
        var scores = new java.util.ArrayList<KeywordHit>();
        for (int i = 0; i < pool.size(); i++) {
            var words = tokens.get(i);
            double norm = 2.2 / (1 + 1.2 * (0.25 + 0.75 * words.size() / average));
            double score = 0;
            for (String term : query) {
                if (words.contains(term)) {
                    score += norm * Math.log((pool.size() + 1.0) / (frequency.get(term) + 0.5));
                }
            }
            // 单调压缩到 [0,1)，避免只有一条弱匹配便覆盖高置信向量。
            if (score > 0) scores.add(new KeywordHit(score / (1 + score), pool.get(i)));
        }
        return scores.stream().sorted(Comparator.comparingDouble(KeywordHit::score).reversed())
                .limit(limit).toList();
    }

    private KeywordHit toHit(TextSegment segment, Set<String> queryTokens) {
        Set<String> segmentTokens = tokenizer.tokenize(segment.text());
        long overlap = queryTokens.stream().filter(segmentTokens::contains).count();
        double score = (double) overlap / queryTokens.size();
        return new KeywordHit(score, segment);
    }

    private static boolean matchesCategory(TextSegment segment, String category) {
        return category == null
                || category.isBlank()
                || Objects.equals(category, segment.metadata().getString("category"));
    }

    public record KeywordHit(double score, TextSegment segment) {}
}
