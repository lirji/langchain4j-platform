package com.lrj.platform.knowledge.search;

import com.lrj.platform.security.RequestDeadlineContext;
import com.lrj.platform.knowledge.store.EmbeddingStoreRouter;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.filter.Filter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

/**
 * 向量检索源（阶段2，es-hybrid-rerank）。逐字迁出原 {@code KnowledgeQueryService} 的向量召回：
 * 对每个 query 变体嵌入、按 tenantId(+category) 过滤、search(maxResults=limit, minScore)。多变体去重交给融合层。
 */
public class VectorRetrievalSource implements RetrievalSource {

    private final EmbeddingStoreRouter storeRouter;
    private final EmbeddingModel embeddingModel;
    private final double vectorWeight;
    private final java.util.function.Supplier<ObservationRegistry> observations;

    public VectorRetrievalSource(EmbeddingStoreRouter storeRouter, EmbeddingModel embeddingModel, double vectorWeight) {
        this(storeRouter, embeddingModel, vectorWeight, () -> ObservationRegistry.NOOP);
    }

    /** 注册表由查询服务在启动期绑定，离线构造保留空观测。 */
    public VectorRetrievalSource(EmbeddingStoreRouter storeRouter, EmbeddingModel embeddingModel, double vectorWeight,
                                 java.util.function.Supplier<ObservationRegistry> observations) {
        this.observations = observations;
        this.storeRouter = storeRouter;
        this.embeddingModel = embeddingModel;
        this.vectorWeight = vectorWeight;
    }

    @Override
    public String name() {
        return "vector";
    }

    @Override
    public boolean supportsDocumentScope() {
        return true;
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public List<RetrievalHit> retrieve(RetrievalRequest request) {
        var registry = observations.get();
        List<RetrievalHit> out = new ArrayList<>();
        // 每次检索独享向量；保留各分区的过滤、召回顺序和重复变体的融合权重。
        Map<String, Embedding> vectors = new HashMap<>();
        // 隔离查各自租户（shared=false）；公共库开启时再对保留公共分区查一次并入并标 shared=true
        // （各分区独立 collection + 独立 tenantId 过滤，隔离不破）。
        searchTenant(request.tenantId(), request, vectors, out, false, registry);
        if (request.publicTenantId() != null && !request.publicTenantId().isBlank()) {
            searchTenant(request.publicTenantId(), request, vectors, out, true, registry);
        }
        return out;
    }

    private void searchTenant(String tenantId, RetrievalRequest request, Map<String, Embedding> vectors,
                              List<RetrievalHit> out, boolean shared, ObservationRegistry registry) {
        // 仅同次请求同一分区复用完全相同的查询，重复命中仍按原顺序参与融合。
        Map<String, List<RetrievalHit>> results = new HashMap<>();
        Filter filter = metadataKey("tenantId").isEqualTo(tenantId);
        if (request.documentIds() != null) {
            filter = Filter.and(filter, metadataKey("docId").isIn(request.documentIds()));
        }
        if (request.category() != null && !request.category().isBlank()) {
            filter = Filter.and(filter, metadataKey("category").isEqualTo(request.category()));
        }
        for (String variant : request.variants()) {
            if (variant == null || variant.isBlank()) {
                continue;
            }
            RequestDeadlineContext.requireActive();
            var previous = results.get(variant);
            if (previous != null) {
                out.addAll(previous);
                continue;
            }
            Embedding queryEmbedding = vectors.computeIfAbsent(variant, text ->
                    Observation.createNotStarted("rag.vector.embed", registry)
                            .observe(() -> embeddingModel.embed(text).content()));
            EmbeddingSearchRequest searchRequest = EmbeddingSearchRequest.builder()
                    .queryEmbedding(queryEmbedding)
                    .maxResults(request.limit())
                    .minScore(request.minScore())
                    .filter(filter)
                    .build();
            RequestDeadlineContext.requireActive();
            var matches = Observation.createNotStarted("rag.vector.search", registry)
                    .lowCardinalityKeyValue("partition", shared ? "public" : "tenant")
                    .observe(() -> storeRouter
                    .forTenant(tenantId, embeddingModel.dimension())
                    .search(searchRequest)
                    .matches());
            int start = out.size();
            for (EmbeddingMatch<TextSegment> match : matches) {
                out.add(toHit(match, match.embedded(), shared));
            }
            if (request.variants().size() > 1) results.put(variant, List.copyOf(out.subList(start, out.size())));
        }
    }

    private RetrievalHit toHit(EmbeddingMatch<TextSegment> match, TextSegment segment, boolean shared) {
        double score = match.score() * vectorWeight;
        String key = Segments.key(segment, match.embeddingId());
        if (segment == null || segment.metadata() == null) {
            return new RetrievalHit(match.embeddingId(), key, score, null, null, null, null, null, "vector", shared);
        }
        return new RetrievalHit(
                match.embeddingId(),
                key,
                score,
                segment.metadata().getString("docId"),
                segment.metadata().getString("displayName"),
                segment.metadata().getString("category"),
                segment.metadata().getString("index"),
                segment.metadata().getString("version"),
                com.lrj.platform.knowledge.lifecycle.SourceProvenance.sourceText(segment),
                "vector",
                shared, com.lrj.platform.knowledge.lifecycle.SourceProvenance.retrievalMetadata(segment.metadata().toMap()));
    }
}
