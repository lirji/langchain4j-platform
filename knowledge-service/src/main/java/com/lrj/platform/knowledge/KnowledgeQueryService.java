package com.lrj.platform.knowledge;

import com.lrj.platform.security.RequestDeadlineContext;
import com.lrj.platform.knowledge.generation.GenerationRoute.ReadView;
import com.lrj.platform.knowledge.generation.GenerationStores;
import com.lrj.platform.knowledge.hybrid.KeywordSearchService;
import com.lrj.platform.knowledge.graph.GraphSearchService;
import com.lrj.platform.knowledge.query.NoopQueryExpander;
import com.lrj.platform.knowledge.query.QueryExpander;
import com.lrj.platform.knowledge.rerank.NoopReranker;
import com.lrj.platform.knowledge.rerank.Reranker;
import com.lrj.platform.knowledge.search.FusionStrategy;
import com.lrj.platform.knowledge.search.GraphRetrievalSource;
import com.lrj.platform.knowledge.search.HybridFusionService;
import com.lrj.platform.knowledge.search.InMemoryKeywordRetrievalSource;
import com.lrj.platform.knowledge.search.ParallelRetrievalExecutor;
import com.lrj.platform.knowledge.search.RetrievalHit;
import com.lrj.platform.knowledge.search.RetrievalRequest;
import com.lrj.platform.knowledge.search.RetrievalSource;
import com.lrj.platform.knowledge.search.VectorRetrievalSource;
import com.lrj.platform.knowledge.store.EmbeddingStoreRouter;
import com.lrj.platform.knowledge.store.SingleEmbeddingStoreRouter;
import com.lrj.platform.knowledge.authz.AuthzMode;
import com.lrj.platform.knowledge.authz.KnowledgeAuthz;
import com.lrj.platform.knowledge.authz.NoopKnowledgeAuthz;
import com.lrj.platform.knowledge.authz.RagAuthzProperties;
import com.lrj.platform.knowledge.lifecycle.DocumentRegistry;
import com.lrj.platform.security.TenantContext;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingStore;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 检索编排器（es-hybrid-rerank 重构后）。职责：校验 → topK/minScore → 查询扩展 → 并发收集各启用
 * {@link RetrievalSource}（向量 / 内存关键词 / ES / 图谱）的命中 → {@link HybridFusionService} 融合 →
 * {@link Reranker} 重排。ES 关闭时源列表与融合语义（weighted_max）与重构前逐字等价。
 */
@Service
public class KnowledgeQueryService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeQueryService.class);

    private final EmbeddingStoreRouter storeRouter;
    private final EmbeddingModel embeddingModel;
    private final KeywordSearchService keywordSearchService;
    private final GraphSearchService graphSearchService;
    private final boolean hybridEnabled;
    private final boolean graphIncludedInQuery;
    @Value("${app.rag.query.adaptive:false}")
    private boolean adaptive;
    @Value("${app.rag.query.personal-retry:false}")
    private boolean personalRetry;
    @Autowired(required = false)
    private com.lrj.platform.knowledge.operations.KnowledgeOperationsService operations;
    @Value("${app.rag.rerank.min-score:0}")
    private double rerankFloor;

    /** 短单意图只走混合召回。配置硬重排阈值时，所有查询均需打分。 */
    boolean simpleLookup(String text) {
        String trimmed = text.strip();
        return adaptive && rerankFloor == 0 && trimmed.codePointCount(0, trimmed.length()) <= 14
                && !COMPLEX.matcher(trimmed).find();
    }

    /** 只对授权后的候选判定分差。低置信短问也要重排，强制阈值和关闭自适应时保留整个池。 */
    int shortlist(List<Hit> hits, int limit, boolean simple) {
        if (!adaptive || rerankFloor != 0 || fusionStrategy != FusionStrategy.WEIGHTED_MAX) return hits.size();
        if (hits.size() <= 1) return 0;
        Double first = hits.get(0).score(), second = hits.get(1).score();
        double gap = first == null || second == null ? 0 : first - second;
        if (gap >= (simple ? 0.025 : 0.06)) return 0;
        // 仅前两项接近且第三项明显落后时，保留后续授权候选原序，避免无效交叉编码。
        if (hits.size() > 2 && first != null && hits.get(2).score() != null
                && first - hits.get(2).score() >= 0.06) return 2;
        if (hits.size() > 3 && first != null && hits.get(3).score() != null
                && first - hits.get(3).score() >= 0.06) return 3;
        return (int) Math.min(hits.size(), (long) limit + 3);
    }

    private static final java.util.regex.Pattern COMPLEX = java.util.regex.Pattern.compile(
            "[，,；;、\n]|[?？].+|以及|同时|还是|比较|区别|如果|为什么|如何|或者|并且|与|和|(?i:\\b(?:and|or|why|how|vs)\\b)");

    private final int defaultTopK;
    private final double defaultMinScore;
    private final int keywordTopK;
    private final int graphTopK;
    private final double vectorWeight;
    private final double keywordWeight;
    private final double graphWeight;

    // 内部检索源：由现有协作者在终端构造器构建，测试构造器天然拿到默认三源，无需改测试。
    private final RetrievalSource vectorSource;
    private final RetrievalSource keywordSource;
    private final RetrievalSource graphSource;

    // 检索增强协作者：默认 Noop / 空扩展源 / weighted_max，仅 Spring @Autowired 路径按开关注入真实实现。
    private QueryExpander queryExpander = new NoopQueryExpander();
    private Reranker reranker = new NoopReranker();
    private HybridFusionService fusion = new HybridFusionService();
    // 额外源（ES 等 Spring 装配的 RetrievalSource bean），插在关键词与图谱之间。
    private List<RetrievalSource> extraSources = List.of();
    private FusionStrategy fusionStrategy = FusionStrategy.WEIGHTED_MAX;
    private int rrfK = 60;
    // 公共/共享库（默认关闭 → 行为与引入前完全一致）。开启时查询在隔离查各自租户的基础上，
    // 把保留公共分区 publicKbTenantId 的命中也并入（读取不破坏隔离）。
    private boolean publicKbEnabled = false;
    private String publicKbTenantId = PublicKb.TENANT_ID;
    // 细粒度读授权（接 auth-platform）：默认 Noop（关时不过滤），app.rag.authz.mode=shadow|enforce 时注入 Real。
    private KnowledgeAuthz knowledgeAuthz = new NoopKnowledgeAuthz();
    // 授权候选/批次上限：默认值即安全；生产由 Spring 注入 app.rag.authz.* 的 RagAuthzProperties。
    private RagAuthzProperties authzProps = new RagAuthzProperties();
    // split query role 使用 Registry 作为版本可见性提交点；null 保持旧 combined/单测兼容。
    private DocumentRegistry documentRegistry;
    private GenerationStores generations;

    /** 只有显式启用多代路由才替换原始检索源。 */
    @Autowired(required=false)
    public void setGenerationStores(GenerationStores stores) { this.generations=stores; }

    private ReadView readView() {
        if (generations==null) return null;
        if (knowledgeAuthz.mode()!=AuthzMode.ENFORCE || documentRegistry==null)
            throw new IllegalStateException("INDEX_ACCESS_CONFIG");
        return generations.capture(TenantContext.current().tenantId());
    }

    private ObservationRegistry observations = ObservationRegistry.NOOP;

    @Autowired(required = false)
    void setObservations(ObservationRegistry observations) {
        this.observations = observations;
    }

    /** 在请求线程记录完整阶段耗时，包含并行召回排队，不把查询内容或租户写入标签。 */
    private <T> T stage(String stage, java.util.function.Supplier<T> operation) {
        return Observation.createNotStarted("rag.query.stage", observations)
                .lowCardinalityKeyValue("stage", stage).observe(operation);
    }

    private ParallelRetrievalExecutor retrievalExecutor = new ParallelRetrievalExecutor(16, 256);

    /** Spring 启动期配置独立召回执行器；直接构造的调用方使用相同默认值。 */
    @Autowired
    void configureRetrievalExecutor(
            @Value("${app.rag.query.retrieval-parallelism:16}") int parallelism,
            @Value("${app.rag.query.retrieval-queue-capacity:256}") int queueCapacity) {
        ParallelRetrievalExecutor configured = new ParallelRetrievalExecutor(parallelism, queueCapacity);
        retrievalExecutor.close();
        retrievalExecutor = configured;
    }

    /** 服务停止时取消召回任务；非 Spring 调用方也应在使用结束后调用。 */
    @PreDestroy
    @Override
    public void close() {
        retrievalExecutor.close();
    }

    @Autowired
    public KnowledgeQueryService(EmbeddingStoreRouter storeRouter,
                                 EmbeddingModel embeddingModel,
                                 KeywordSearchService keywordSearchService,
                                 @Value("${app.rag.query.top-k:5}") int defaultTopK,
                                 @Value("${app.rag.query.min-score:0.0}") double defaultMinScore,
                                 @Value("${app.rag.hybrid.enabled:true}") boolean hybridEnabled,
                                 @Value("${app.rag.hybrid.keyword-top-k:${app.rag.query.top-k:5}}") int keywordTopK,
                                 ObjectProvider<GraphSearchService> graphSearchServiceProvider,
                                 @Value("${app.rag.graph.include-in-query:${app.rag.graph.enabled:false}}") boolean graphIncludedInQuery,
                                 @Value("${app.rag.graph.query-top-k:${app.rag.graph.max-triples:20}}") int graphTopK,
                                 @Value("${app.rag.graph.require-provenance:false}") boolean graphRequireProvenance,
                                 @Value("${app.rag.ranking.vector-weight:1.0}") double vectorWeight,
                                 @Value("${app.rag.ranking.keyword-weight:1.0}") double keywordWeight,
                                 @Value("${app.rag.ranking.graph-weight:1.0}") double graphWeight,
                                 ObjectProvider<QueryExpander> queryExpanderProvider,
                                 ObjectProvider<Reranker> rerankerProvider,
                                 ObjectProvider<HybridFusionService> fusionProvider,
                                 ObjectProvider<RetrievalSource> retrievalSourceProvider,
                                 @Value("${app.rag.fusion.strategy:}") String fusionStrategyProp,
                                 @Value("${app.rag.fusion.rrf-k:60}") int rrfK,
                                 @Value("${app.rag.es.enabled:false}") boolean esEnabled,
                                 @Value("${app.rag.es.query-enabled:true}") boolean esQueryEnabled,
                                 @Value("${app.rag.public.enabled:false}") boolean publicKbEnabled,
                                 @Value("${app.rag.public.tenant-id:__public__}") String publicKbTenantId) {
        this(storeRouter,
                embeddingModel,
                keywordSearchService,
                defaultTopK,
                defaultMinScore,
                hybridEnabled,
                keywordTopK,
                graphSearchServiceProvider == null ? null : graphSearchServiceProvider.getIfAvailable(),
                graphIncludedInQuery,
                graphTopK,
                vectorWeight,
                keywordWeight,
                graphWeight,
                graphRequireProvenance);
        if (queryExpanderProvider != null) {
            this.queryExpander = queryExpanderProvider.getIfAvailable(NoopQueryExpander::new);
        }
        if (rerankerProvider != null) {
            this.reranker = rerankerProvider.getIfAvailable(NoopReranker::new);
        }
        if (fusionProvider != null) {
            this.fusion = fusionProvider.getIfAvailable(HybridFusionService::new);
        }
        this.extraSources = retrievalSourceProvider == null ? List.of() : retrievalSourceProvider.orderedStream().toList();
        this.rrfK = rrfK;
        // 有效默认（#5）：只有 ES 真正参与查询（enabled 且 query-enabled）才翻 RRF；只写不查/关闭时保持 weighted_max。
        this.fusionStrategy = FusionStrategy.effectiveDefault(fusionStrategyProp, esEnabled, esQueryEnabled);
        this.publicKbEnabled = publicKbEnabled;
        if (publicKbTenantId != null && !publicKbTenantId.isBlank()) {
            this.publicKbTenantId = publicKbTenantId;
        }
    }

    public KnowledgeQueryService(EmbeddingStore<TextSegment> embeddingStore,
                                 EmbeddingModel embeddingModel,
                                 KeywordSearchService keywordSearchService,
                                 int defaultTopK,
                                 double defaultMinScore,
                                 boolean hybridEnabled,
                                 int keywordTopK) {
        this(new SingleEmbeddingStoreRouter(embeddingStore, embeddingModel.dimension()),
                embeddingModel,
                keywordSearchService,
                defaultTopK,
                defaultMinScore,
                hybridEnabled,
                keywordTopK,
                (GraphSearchService) null,
                false,
                0,
                1.0,
                1.0,
                1.0);
    }

    public KnowledgeQueryService(EmbeddingStore<TextSegment> embeddingStore,
                                 EmbeddingModel embeddingModel,
                                 KeywordSearchService keywordSearchService,
                                 int defaultTopK,
                                 double defaultMinScore,
                                 boolean hybridEnabled,
                                 int keywordTopK,
                                 GraphSearchService graphSearchService,
                                 boolean graphIncludedInQuery,
                                 int graphTopK) {
        this(new SingleEmbeddingStoreRouter(embeddingStore, embeddingModel.dimension()),
                embeddingModel,
                keywordSearchService,
                defaultTopK,
                defaultMinScore,
                hybridEnabled,
                keywordTopK,
                graphSearchService,
                graphIncludedInQuery,
                graphTopK,
                1.0,
                1.0,
                1.0);
    }

    public KnowledgeQueryService(EmbeddingStore<TextSegment> embeddingStore,
                                 EmbeddingModel embeddingModel,
                                 KeywordSearchService keywordSearchService,
                                 int defaultTopK,
                                 double defaultMinScore,
                                 boolean hybridEnabled,
                                 int keywordTopK,
                                 GraphSearchService graphSearchService,
                                 boolean graphIncludedInQuery,
                                 int graphTopK,
                                 double vectorWeight,
                                 double keywordWeight,
                                 double graphWeight) {
        this(new SingleEmbeddingStoreRouter(embeddingStore, embeddingModel.dimension()),
                embeddingModel,
                keywordSearchService,
                defaultTopK,
                defaultMinScore,
                hybridEnabled,
                keywordTopK,
                graphSearchService,
                graphIncludedInQuery,
                graphTopK,
                vectorWeight,
                keywordWeight,
                graphWeight);
    }

    public KnowledgeQueryService(EmbeddingStoreRouter storeRouter,
                                 EmbeddingModel embeddingModel,
                                 KeywordSearchService keywordSearchService,
                                 int defaultTopK,
                                 double defaultMinScore,
                                 boolean hybridEnabled,
                                 int keywordTopK,
                                 GraphSearchService graphSearchService,
                                 boolean graphIncludedInQuery,
                                 int graphTopK,
                                 double vectorWeight,
                                 double keywordWeight,
                                 double graphWeight) {
        this(storeRouter, embeddingModel, keywordSearchService, defaultTopK, defaultMinScore,
                hybridEnabled, keywordTopK, graphSearchService, graphIncludedInQuery, graphTopK,
                vectorWeight, keywordWeight, graphWeight, false);
    }

    public KnowledgeQueryService(EmbeddingStoreRouter storeRouter,
                                 EmbeddingModel embeddingModel,
                                 KeywordSearchService keywordSearchService,
                                 int defaultTopK,
                                 double defaultMinScore,
                                 boolean hybridEnabled,
                                 int keywordTopK,
                                 GraphSearchService graphSearchService,
                                 boolean graphIncludedInQuery,
                                 int graphTopK,
                                 double vectorWeight,
                                 double keywordWeight,
                                 double graphWeight,
                                 boolean graphRequireProvenance) {
        this.storeRouter = storeRouter;
        this.embeddingModel = embeddingModel;
        this.keywordSearchService = keywordSearchService;
        this.graphSearchService = graphSearchService;
        this.defaultTopK = defaultTopK;
        this.defaultMinScore = defaultMinScore;
        this.hybridEnabled = hybridEnabled;
        this.graphIncludedInQuery = graphIncludedInQuery;
        this.keywordTopK = keywordTopK;
        this.graphTopK = Math.max(1, graphTopK);
        this.vectorWeight = normalizeWeight(vectorWeight);
        this.keywordWeight = normalizeWeight(keywordWeight);
        this.graphWeight = normalizeWeight(graphWeight);
        this.vectorSource = new VectorRetrievalSource(this.storeRouter, this.embeddingModel, this.vectorWeight, () -> observations);
        this.keywordSource = new InMemoryKeywordRetrievalSource(
                this.keywordSearchService, this.keywordWeight, this.keywordTopK, this.hybridEnabled);
        this.graphSource = new GraphRetrievalSource(
                this.graphSearchService, this.graphWeight, this.graphTopK, this.graphIncludedInQuery,
                graphRequireProvenance);
    }

    public QueryResult query(String query, Integer topK, Double minScore, String category) {
        return query(query, topK, minScore, category, null);
    }

    private static final java.util.regex.Pattern LINK = java.util.regex.Pattern.compile(
            "\\[\\[ref:([a-zA-Z0-9._:-]{1,128})]]");

    /** 两跳证据必须同时可读。引用只能缩小文档范围，不能直接按编号读正文、触发工具或继续递归。 */
    public QueryResult linked(String text, Integer topK, Double floor, String category, List<String> scope, String entry) {
        int limit = topK == null ? defaultTopK : topK;
        if (limit < 2 || limit > 20 || scope == null || scope.size() > 500
                || scope.stream().anyMatch(id -> id == null || !id.matches("[a-zA-Z0-9._:-]{1,128}"))) {
            throw new IllegalArgumentException("linked query requires bounded documentIds and topK 2..20");
        }
        var empty = new QueryResult(text, TenantContext.current().tenantId(), List.of());
        if (!scope.contains(entry)) return empty;
        var view=readView();
        var first = stage("entry", () -> queryAt(text, 1, floor, category, List.of(entry),view));
        if (first.hits().isEmpty()) return empty;
        Hit anchor = first.hits().getFirst();
        var targets = LINK.matcher(anchor.text()).results().map(m -> m.group(1))
                .filter(id -> !id.equals(entry) && scope.contains(id)).distinct().limit(8).toList();
        if (targets.isEmpty()) return empty;
        // 第一跳仅提供实体关系，第二跳复用完整的版本、租户和读授权管线。
        var next = stage("linked", () -> queryAt(text, limit - 1, floor, category, targets,view));
        if (next.hits().isEmpty()) return empty;
        // 两跳之间文档也可能换版或撤权，第二跳成功不能替第一跳背书。
        if (view!=null) {
            if (generations.published(view,List.of(anchor)).isEmpty() || !knowledgeAuthz.checkDocument(view.partition(),TenantContext.current().userId(),
                    anchor.docId(),"view") || !filterCommittedVersions(view.partition(),List.of(anchor)).contains(anchor)) return empty;
            generations.verify(view);
        }
        var hits = new ArrayList<Hit>();
        hits.add(withoutLinks(anchor));
        next.hits().stream().map(KnowledgeQueryService::withoutLinks).forEach(hits::add);
        return new QueryResult(text, first.tenantId(), List.copyOf(hits));
    }

    private static Hit withoutLinks(Hit hit) {
        return new Hit(hit.id(), hit.score(), hit.docId(), hit.displayName(), hit.category(), hit.index(),
                hit.version(), LINK.matcher(hit.text()).replaceAll("").strip(), hit.source(), hit.shared(), hit.sourceMetadata());
    }

    /** 集合只收窄当前租户的候选范围，仍经版本与文档授权校验。 */
    public QueryResult query(String query, Integer topK, Double minScore, String category, List<String> documentIds) {
        return queryAt(query,topK,minScore,category,documentIds,readView());
    }

    private QueryResult queryAt(String query,Integer topK,Double minScore,String category,List<String> documentIds,ReadView view) {
        if (view!=null) generations.verify(view);
        if (documentIds != null && (documentIds.size() > 500 || documentIds.stream()
                .anyMatch(id -> id == null || !id.matches("[a-zA-Z0-9._:-]{1,128}")))) {
            throw new IllegalArgumentException("invalid documentIds");
        }
        var scope = documentIds == null ? null : java.util.Set.copyOf(documentIds);
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("query is required");
        }
        // 请求期一次性快照可信身份（tenantId/userId 同源于已验签的内部 JWT），避免链路中二次读取上下文。
        var ctx = TenantContext.current();
        String tenantId = ctx.tenantId();
        String userId = ctx.userId();
        if (scope != null && scope.isEmpty()) return new QueryResult(query, tenantId, List.of());
        int limit = topK != null && topK > 0 ? topK : defaultTopK;
        double floor = minScore != null && minScore >= 0 ? minScore : defaultMinScore;

        // 候选池：授权关闭时 = topK × max(1, rerank 放大)（与接入前一致）；授权开启时有界 overfetch（见方法注释）。
        RequestDeadlineContext.requireActive();
        boolean retry = adaptive && personalRetry && operations != null
                && stage("feedback", () -> operations.retryWithFullRecall(ctx, query));
        boolean simple = !retry && simpleLookup(query);
        int poolLimit = computePoolLimit(limit, simple);

        // 查询扩展：原 query + 若干变体；关闭时只有原 query，行为不变。
        List<String> variants = new ArrayList<>();
        RequestDeadlineContext.requireActive();
        for (String variant : simple ? List.of(query) : stage("expand", () -> queryExpander.expand(query))) {
            if (variant != null && !variant.isBlank()) {
                variants.add(variant);
            }
        }
        if (variants.isEmpty()) {
            variants.add(query);
        }

        // 公共库开启且调用方不是公共分区本身时，把公共租户带下去，各源据此并入公共命中。
        String reqPublicTenant = (view==null && publicKbEnabled && publicKbTenantId != null
                && !publicKbTenantId.equals(tenantId)) ? publicKbTenantId : null;
        RetrievalRequest request = new RetrievalRequest(
                query, List.copyOf(variants), tenantId, category, poolLimit, floor, scope == null ? reqPublicTenant : null, scope);

        // 并发召回，但按向量 → 关键词 → ES/额外源 → 图谱归位，保持融合代表字段与同分顺序。
        List<RetrievalSource> sources = new ArrayList<>();
        if (view!=null) {
            // 物理客户端随请求传入并行任务，禁止任一召回分支重读活动指针或落到旧镜像。
            var target=generations.resolve(view,embeddingModel.dimension());
            sources.add(new VectorRetrievalSource((tenant,dimension)->{
                if (!view.partition().equals(tenant)) throw new GenerationStores.Denied();
                return generations.resolve(view,dimension).vectors();
            },embeddingModel,vectorWeight,()->observations));
            if (target.keyword().enabled()) sources.add(target.keyword());
        } else {
            sources.add(vectorSource);
            if (keywordSource.enabled()) {
                sources.add(keywordSource);
            }
            for (RetrievalSource extra : extraSources) {
                // 不支持文档前置过滤的召回源不参与集合检索。
                if ((scope == null || extra.supportsDocumentScope()) && extra.enabled()) {
                    sources.add(extra);
                }
            }
            if ((scope == null || graphSource.supportsDocumentScope()) && graphSource.enabled()) {
                sources.add(graphSource);
            }
        }

        var groups = stage("retrieve", () -> retrievalExecutor.retrieve(sources, request, observations));
        var current=view==null?groups:stage("generation",()->generations.publishedSources(view,groups));
        var fused = stage("fusion", () -> fusion.fuse(current, fusionStrategy, rrfK).stream()
                .filter(hit -> scope == null || (!hit.shared() && hit.docId() != null && scope.contains(hit.docId())))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new)));
        var committed = stage("versions", () -> filterCommittedVersions(tenantId, fused));
        // 细粒度读授权过滤（融合后、重排前；关闭时直通）。
        RequestDeadlineContext.requireActive();
        var candidates = stage("authorize", () -> filterReadable(tenantId, userId, committed));
        RequestDeadlineContext.requireActive();
        // 快路径同样只能使用完成租户、版本及文档 ACL 校验后的集合。
        int size = retry ? candidates.size() : shortlist(candidates, limit, simple);
        List<Hit> hits = size == 0 ? candidates.stream().limit(limit).toList()
                : stage("rerank", () -> reranker.rerank(query, candidates.subList(0, size), limit));
        if (size > 0 && size < limit && size < candidates.size() && hits.size() == size) {
            var ordered = new ArrayList<>(hits);
            ordered.addAll(candidates.subList(size, Math.min(limit, candidates.size())));
            hits = List.copyOf(ordered);
        }
        RequestDeadlineContext.requireActive();
        if (view!=null) {
            // 重排期间可能发生撤权、删除或替换。最终结果必须仍属本次授权候选。
            if (!candidates.containsAll(hits) || generations.published(view,hits).size()!=hits.size()
                    || filterCommittedVersions(tenantId,hits).size()!=hits.size()
                    || filterReadable(tenantId,userId,hits).size()!=hits.size())
                throw new GenerationStores.Denied();
            generations.verify(view);
        }
        log.info("knowledge query tenant={} topK={} minScore={} category={} strategy={} simple={} variants={} -> {} hits",
                tenantId, limit, floor, category, fusionStrategy, simple, variants.size(), hits.size());
        return new QueryResult(query, tenantId, hits);
    }

    /**
     * 候选池大小。授权关闭时：{@code = topK × max(1, rerank 放大)}（与接入前逐字一致）。
     * 授权开启时（shadow/enforce）：放大倍数取 rerank 与 {@code authz.candidate-multiplier} 的 <em>max</em>
     * （不相乘），并封顶到 {@code authz.max-candidates}——给授权过滤留 overfetch 余量以减少 underfill，
     * 同时对 checkBulk 候选数设绝对上限（纵深防御）。授权关闭路径完全不受新上限影响。
     */
    private int computePoolLimit(int limit, boolean simple) {
        int rerankMult = simple ? 1 : Math.max(1, reranker.retrieveMultiplier());
        if (!knowledgeAuthz.enabled()) {
            return (int) Math.min(Integer.MAX_VALUE, (long) limit * rerankMult);
        }
        int maxCandidates = Math.max(1, authzProps.getMaxCandidates());
        int base = Math.min(limit, maxCandidates);
        int mult = Math.max(rerankMult, Math.max(1, authzProps.getCandidateMultiplier()));
        long raw = (long) base * mult;
        return (int) Math.max(1, Math.min(raw, maxCandidates));
    }

    /**
     * 细粒度读授权过滤（app.rag.authz.mode=shadow|enforce 时生效）：对非公共候选按当前用户 view 判权，
     * 公共库命中（shared）短路放行。关闭时直通。候选池 poolLimit 有界，判权侧按 bulk-size 分批。
     */
    private List<Hit> filterReadable(String tenantId, String userId, List<Hit> candidates) {
        if (!knowledgeAuthz.enabled() || candidates.isEmpty()) {
            return candidates;
        }
        Set<String> docIds = candidates.stream()
                .filter(h -> !h.shared() && h.docId() != null)
                .map(Hit::docId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        // 触发判权（shadow 记 would_filter 指标并返回全集；enforce 返回可读子集）。
        Set<String> readable = docIds.isEmpty()
                ? Set.of()
                : knowledgeAuthz.filterReadable(tenantId, userId, docIds);
        // shadow/disabled 不拦截（指标已记录）；仅 enforce 真过滤。
        if (knowledgeAuthz.mode() != AuthzMode.ENFORCE) {
            return candidates;
        }
        // enforce：公共库放行；有 docId 按可读过滤；【无 docId 命中无法资源级判权 → fail-closed 丢弃】。
        // 带版本 provenance 的图三元组现在也有 docId（见 GraphSourceId），因此走正常判权而非被整类丢弃；
        // 只有无 provenance 的历史三元组仍落在 fail-closed 分支（query 角色下已在检索源侧丢弃）。
        List<Hit> out = candidates.stream()
                .filter(h -> h.shared() || (h.docId() != null && readable.contains(h.docId())))
                .toList();
        // 无 docId 命中（图谱三元组、或缺 metadata 的向量/关键词命中）无法资源级判权 → fail-closed 丢弃并计数。
        long droppedNoDocId = candidates.stream().filter(h -> !h.shared() && h.docId() == null).count();
        if (droppedNoDocId > 0) {
            log.info("authz enforce dropped {} hits without docId (no resource-level authz; incl. graph triples without version provenance / metadata-less vector·keyword hits)",
                    droppedNoDocId);
        }
        log.debug("authz enforce filter tenant={} user={} candidates={} -> kept={}", tenantId, userId, candidates.size(), out.size());
        return out;
    }

    private List<Hit> filterCommittedVersions(String tenantId, List<Hit> candidates) {
        // 强制授权下无法确认发布状态时，禁止把候选送给下游重排和模型。
        if (documentRegistry == null && knowledgeAuthz.mode() == AuthzMode.ENFORCE) {
            return List.of();
        }
        if (documentRegistry == null || candidates.isEmpty()) {
            return candidates;
        }
        // 先按真实分区去重，再按原融合顺序过滤。同名公共文档和私有文档独立校验。
        Map<String, Set<String>> ids = new HashMap<>();
        for (Hit hit : candidates) {
            if (hit.docId() != null && hit.version() != null) {
                String partition = hit.shared() ? publicKbTenantId : tenantId;
                ids.computeIfAbsent(partition, ignored -> new LinkedHashSet<>()).add(hit.docId());
            }
        }
        Map<String, Map<String, Integer>> versions = new HashMap<>();
        ids.forEach((partition, keys) -> {
            RequestDeadlineContext.requireActive();
            versions.put(partition, documentRegistry.committedVersions(partition, keys));
        });
        return candidates.stream().filter(hit -> {
            // 启用强制授权后，有文档身份却缺版本的旧片无法证明仍然可见。
            if (hit.docId() == null || hit.version() == null)
                return knowledgeAuthz.mode() != com.lrj.platform.knowledge.authz.AuthzMode.ENFORCE;
            String partition = hit.shared() ? publicKbTenantId : tenantId;
            Integer current = versions.get(partition).get(hit.docId());
            try {
                return current != null && current == Integer.parseInt(hit.version());
            } catch (NumberFormatException ex) {
                return false;
            }
        }).toList();
    }

    /** 测试注入自定义扩展器（生产由 Spring @Autowired 按开关装配）。 */
    void setQueryExpander(QueryExpander queryExpander) {
        this.queryExpander = queryExpander == null ? new NoopQueryExpander() : queryExpander;
    }

    /** 测试注入公共库开关（生产由 @Autowired 构造器按 app.rag.public.* 装配）。 */
    void setPublicKb(boolean enabled, String tenantId) {
        this.publicKbEnabled = enabled;
        if (tenantId != null && !tenantId.isBlank()) {
            this.publicKbTenantId = tenantId;
        }
    }

    /** 测试注入自定义重排器（生产由 Spring @Autowired 按开关装配）。 */
    void setReranker(Reranker reranker) {
        this.reranker = reranker == null ? new NoopReranker() : reranker;
    }

    /** 注入细粒度读授权（生产由 Spring @Autowired 按 app.rag.authz.mode 装配；测试保持默认 Noop）。 */
    @Autowired(required = false)
    public void setKnowledgeAuthz(KnowledgeAuthz knowledgeAuthz) {
        if (knowledgeAuthz != null) {
            this.knowledgeAuthz = knowledgeAuthz;
        }
    }

    /** 注入授权候选/批次上限（生产由 Spring @Autowired 注入 RagAuthzProperties；测试保持默认值）。 */
    @Autowired(required = false)
    public void setRagAuthzProperties(RagAuthzProperties authzProps) {
        if (authzProps != null) {
            this.authzProps = authzProps;
        }
    }

    @Autowired(required = false)
    public void setDocumentRegistry(DocumentRegistry documentRegistry) {
        this.documentRegistry = documentRegistry;
    }

    /** 测试注入额外检索源（如 ES 源的 fake）。 */
    void setExtraSources(List<RetrievalSource> sources) {
        this.extraSources = sources == null ? List.of() : List.copyOf(sources);
    }

    /** 测试选择融合策略。 */
    void setFusionStrategy(FusionStrategy strategy) {
        if (strategy != null) {
            this.fusionStrategy = strategy;
        }
    }

    private static double normalizeWeight(double weight) {
        if (!Double.isFinite(weight) || weight < 0.0) {
            return 1.0;
        }
        return weight;
    }

    /** 共享/公共库读并入是否开启（供 {@code GET /rag/config} 只读回显运行时状态）。 */
    public boolean publicKbEnabled() {
        return publicKbEnabled;
    }

    public record QueryResult(String query, String tenantId, List<Hit> hits) {}

    /**
     * 融合/重排后的单条命中。{@code shared} 为末尾加法字段：true=命中来自共享库保留分区 {@code __public__}，
     * false=来自当前租户。经 {@code KnowledgeQueryController.toReply} 映射为 {@code KnowledgeHit.visibility}。
     */
    public record Hit(String id, Double score, String docId, String displayName,
                      String category, String index, String version, String text,
                      String source, boolean shared, java.util.Map<String,String> sourceMetadata) {

        public Hit { sourceMetadata = sourceMetadata == null ? java.util.Map.of() : java.util.Map.copyOf(sourceMetadata); }

        /** 兼容旧构造器，来源字段不改变可见性与权限判断。 */
        public Hit(String id, Double score, String docId, String displayName, String category, String index,
                   String version, String text, String source, boolean shared) {
            this(id,score,docId,displayName,category,index,version,text,source,shared,java.util.Map.of());
        }

        public Hit(String id, Double score, String docId, String displayName,
                   String category, String index, String text, String source,
                   boolean shared) {
            this(id, score, docId, displayName, category, index, null, text, source, shared);
        }
    }
}
