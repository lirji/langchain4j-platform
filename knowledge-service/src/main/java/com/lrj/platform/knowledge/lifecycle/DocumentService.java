package com.lrj.platform.knowledge.lifecycle;

import com.lrj.platform.audit.AuditEventType;
import com.lrj.platform.audit.AuditLogger;
import com.lrj.platform.knowledge.DocumentMirror;
import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.ChunkIndexing;
import com.lrj.platform.knowledge.KnowledgeIdentity;
import com.lrj.platform.knowledge.cache.SemanticCacheInvalidator;
import com.lrj.platform.knowledge.graph.GraphIngestor;
import com.lrj.platform.knowledge.es.NoopSegmentIndexer;
import com.lrj.platform.knowledge.es.SegmentIndexer;
import com.lrj.platform.knowledge.ingest.ContextualEnricher;
import com.lrj.platform.knowledge.ingest.NoopContextualEnricher;
import com.lrj.platform.knowledge.store.EmbeddingStoreRouter;
import com.lrj.platform.knowledge.ingest.job.IngestionJob;
import com.lrj.platform.knowledge.ingest.job.IngestionJobStore;
import com.lrj.platform.knowledge.ingest.job.KnowledgeVersionGarbageCollector;
import com.lrj.platform.knowledge.store.SingleEmbeddingStoreRouter;
import com.lrj.platform.knowledge.PublicKb;
import com.lrj.platform.knowledge.authz.KnowledgeAuthz;
import com.lrj.platform.knowledge.authz.KnowledgeResourceIds;
import com.lrj.platform.knowledge.authz.NoopKnowledgeAuthz;
import com.lrj.platform.security.TenantContext;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentSplitter;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import com.lrj.platform.knowledge.authz.AuthzMode;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

/**
 * 知识文档全生命周期服务：负责上传（切分 {@link DocumentSplitterFactory} → 可选 Contextual 增强 → 嵌入
 * {@link EmbeddingModel} → 写向量库 {@link EmbeddingStoreRouter}、词法镜像 {@link DocumentMirror}、可选 ES 索引与
 * GraphRAG {@link GraphIngestor}）、列举、读取与删除，并维护 {@code DocumentRegistry} 元数据、审计与语义缓存失效。
 * 所有操作按 {@link TenantContext} 租户隔离，{@code shared=true} 时落公共/共享库保留分区（{@link PublicKb#TENANT_ID}）；
 * 文档级授权经可插拔 {@link KnowledgeAuthz}（{@code app.rag.authz.mode}，默认 Noop 恒放行）。
 */
@Service
public class DocumentService {

    private static final Logger log = LoggerFactory.getLogger(DocumentService.class);

    // 旧同步接口限单实例使用，同一文档的覆盖与删除不可交错。
    private final Set<String> activeWrites = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final EmbeddingStoreRouter storeRouter;
    private final EmbeddingModel embeddingModel;
    private final DocumentMirror documentMirror;
    private final DocumentSplitterFactory splitterFactory;
    private final DocumentRegistry registry;
    private final AuditLogger audit;
    private final GraphIngestor graphIngestor;
    private final SemanticCacheInvalidator cacheInvalidator;
    // Contextual Retrieval 入库增强：默认 Noop（不改 chunk），仅 Spring @Autowired 路径按开关注入真实实现。
    // 非 final：字段初始化在终端构造器执行，各测试用委托构造器天然拿到 Noop，无需改测试。
    private ContextualEnricher contextualEnricher = new NoopContextualEnricher();
    // 切分质量打点（F5.3）：默认 null（测试委托构造器天然拿到 null → 跳过），生产由 Spring @Autowired setter 注入。
    private com.lrj.platform.knowledge.observability.ChunkMetrics chunkMetrics;
    // ES 全文索引器（es-hybrid-rerank）：默认 Noop（测试与 ES 关闭时零副作用），生产由 Spring @Autowired setter 注入。
    private SegmentIndexer segmentIndexer = new NoopSegmentIndexer();
    // 细粒度授权钩子（接 auth-platform）：默认 Noop（关时零副作用、测试不受影响），app.rag.authz.mode=shadow|enforce 时注入 Real。
    private KnowledgeAuthz knowledgeAuthz = new NoopKnowledgeAuthz();
    private com.lrj.platform.knowledge.ingest.job.IngestionBatcher batcher =
            new com.lrj.platform.knowledge.ingest.job.IngestionBatcher(new com.lrj.platform.knowledge.ingest.job.IngestionResourceProperties());
    private com.lrj.platform.knowledge.ingest.job.IngestionResourceProperties resources = new com.lrj.platform.knowledge.ingest.job.IngestionResourceProperties();

    private IngestionJobStore ingestionJobs;
    private com.lrj.platform.knowledge.generation.ManagedRetirement managedRetirement;

    /** 代次模式下删除必须推进同一条变更日志，不能执行旧的整文档物理删除。 */
    @Autowired(required = false)
    public void setManagedRetirement(com.lrj.platform.knowledge.generation.ManagedRetirement retirement) {
        this.managedRetirement=retirement;
    }

    /** 查询角色不装配任务存储，启用入库的角色复用与 worker 相同的任务库。 */
    @Autowired(required = false)
    public void setIngestionJobs(IngestionJobStore ingestionJobs) {
        this.ingestionJobs = ingestionJobs;
    }

    /** 同步兼容入口也受模型批次预算保护，避免绕过可靠 worker 的容量限制。 */
    @Autowired
    public void setIngestionResources(com.lrj.platform.knowledge.ingest.job.IngestionResourceProperties resources) {
        this.resources=resources;
        batcher = new com.lrj.platform.knowledge.ingest.job.IngestionBatcher(resources);
    }

    @Autowired
    public DocumentService(EmbeddingStoreRouter storeRouter,
                           EmbeddingModel embeddingModel,
                           DocumentMirror documentMirror,
                           DocumentSplitterFactory splitterFactory,
                           DocumentRegistry registry,
                           AuditLogger audit,
                           ObjectProvider<GraphIngestor> graphIngestorProvider,
                           ObjectProvider<SemanticCacheInvalidator> cacheInvalidatorProvider,
                           ObjectProvider<ContextualEnricher> contextualEnricherProvider) {
        this(storeRouter,
                embeddingModel,
                documentMirror,
                splitterFactory,
                registry,
                audit,
                graphIngestorProvider == null ? null : graphIngestorProvider.getIfAvailable(),
                cacheInvalidatorProvider == null ? null : cacheInvalidatorProvider.getIfAvailable());
        if (contextualEnricherProvider != null) {
            this.contextualEnricher = contextualEnricherProvider.getIfAvailable(NoopContextualEnricher::new);
        }
    }

    /** 注入自定义 Contextual 增强器（生产由 Spring @Autowired 按开关装配；也供测试/编程式覆盖）。 */
    public void setContextualEnricher(ContextualEnricher contextualEnricher) {
        this.contextualEnricher = contextualEnricher == null ? new NoopContextualEnricher() : contextualEnricher;
    }

    /** 注入切分质量打点（F5.3，生产由 Spring @Autowired；测试委托构造器天然为 null → 跳过打点）。 */
    @Autowired(required = false)
    public void setChunkMetrics(com.lrj.platform.knowledge.observability.ChunkMetrics chunkMetrics) {
        this.chunkMetrics = chunkMetrics;
    }

    /** 注入 ES 索引器（es-hybrid-rerank，生产由 Spring @Autowired；测试保持默认 Noop）。 */
    @Autowired(required = false)
    public void setSegmentIndexer(SegmentIndexer segmentIndexer) {
        if (segmentIndexer != null) {
            this.segmentIndexer = segmentIndexer;
        }
    }

    /** 注入细粒度授权钩子（生产由 Spring @Autowired 按 app.rag.authz.mode 装配；测试保持默认 Noop）。 */
    @Autowired(required = false)
    public void setKnowledgeAuthz(KnowledgeAuthz knowledgeAuthz) {
        if (knowledgeAuthz != null) {
            this.knowledgeAuthz = knowledgeAuthz;
        }
    }

    public DocumentService(EmbeddingStoreRouter storeRouter,
                           EmbeddingModel embeddingModel,
                           DocumentMirror documentMirror,
                           DocumentSplitterFactory splitterFactory,
                           DocumentRegistry registry,
                           AuditLogger audit,
                           GraphIngestor graphIngestor,
                           SemanticCacheInvalidator cacheInvalidator) {
        this.storeRouter = storeRouter;
        this.embeddingModel = embeddingModel;
        this.documentMirror = documentMirror;
        this.splitterFactory = splitterFactory;
        this.registry = registry;
        this.audit = audit;
        this.graphIngestor = graphIngestor;
        this.cacheInvalidator = cacheInvalidator;
    }

    /** 7 参 router 构造（不带缓存失效器）——向后兼容既有调用点。 */
    public DocumentService(EmbeddingStoreRouter storeRouter,
                           EmbeddingModel embeddingModel,
                           DocumentMirror documentMirror,
                           DocumentSplitterFactory splitterFactory,
                           DocumentRegistry registry,
                           AuditLogger audit,
                           GraphIngestor graphIngestor) {
        this(storeRouter, embeddingModel, documentMirror, splitterFactory, registry, audit, graphIngestor, null);
    }

    // ---- backward-compatible constructors: wrap a single store (metadata-filter isolation) ----

    public DocumentService(EmbeddingStore<TextSegment> embeddingStore,
                           EmbeddingModel embeddingModel,
                           DocumentMirror documentMirror,
                           DocumentSplitterFactory splitterFactory,
                           DocumentRegistry registry,
                           AuditLogger audit) {
        this(new SingleEmbeddingStoreRouter(embeddingStore, embeddingModel.dimension()),
                embeddingModel, documentMirror, splitterFactory, registry, audit, (GraphIngestor) null, null);
    }

    public DocumentService(EmbeddingStore<TextSegment> embeddingStore,
                           EmbeddingModel embeddingModel,
                           DocumentMirror documentMirror,
                           DocumentSplitterFactory splitterFactory,
                           DocumentRegistry registry,
                           AuditLogger audit,
                           GraphIngestor graphIngestor) {
        this(new SingleEmbeddingStoreRouter(embeddingStore, embeddingModel.dimension()),
                embeddingModel, documentMirror, splitterFactory, registry, audit, graphIngestor, null);
    }

    public DocumentService(EmbeddingStore<TextSegment> embeddingStore,
                           EmbeddingModel embeddingModel,
                           DocumentMirror documentMirror,
                           DocumentSplitterFactory splitterFactory,
                           DocumentRegistry registry,
                           AuditLogger audit,
                           GraphIngestor graphIngestor,
                           SemanticCacheInvalidator cacheInvalidator) {
        this(new SingleEmbeddingStoreRouter(embeddingStore, embeddingModel.dimension()),
                embeddingModel, documentMirror, splitterFactory, registry, audit, graphIngestor, cacheInvalidator);
    }

    public DocumentInfo upload(String displayName, String contentType, String text, String category) {
        return upload(displayName, contentType, text, category, -1);
    }

    public DocumentInfo upload(String displayName, String contentType, String text, String category, long sourceSizeBytes) {
        return upload(displayName, contentType, text, category, sourceSizeBytes, false);
    }

    /**
     * @param shared true 时写入公共/共享库保留分区（tenantId={@link PublicKb#TENANT_ID}）而非调用方租户；
     *               需 public-ingest scope（由 controller 关口把守）。四个 sink 均从该 tenantId 派生隔离。
     */
    public DocumentInfo upload(String displayName, String contentType, String text, String category,
                               long sourceSizeBytes, boolean shared) {
        return uploadDocument(displayName, contentType, text, category, sourceSizeBytes, shared, null);
    }

    /** 文件结构与原文一起进入切分；权限、版本和四个 sink 继续复用同一写入链路。 */
    public DocumentInfo uploadParsed(String displayName, String contentType, ParsedDocument parsed, String category,
                                     long sourceSizeBytes, boolean shared) {
        return uploadDocument(displayName, contentType, parsed.text(), category, sourceSizeBytes, shared, parsed);
    }

    private DocumentInfo uploadDocument(String displayName, String contentType, String text, String category,
                                        long sourceSizeBytes, boolean shared, ParsedDocument parsed) {
        if (displayName == null || displayName.isBlank()) {
            throw new IllegalArgumentException("displayName is required");
        }
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("text is empty");
        }
        // 在切片、嵌入和外写前固定上传主体，避免异步任务与同步入口对同一部门作出不同解释。
        var actor = TenantContext.current();
        String tenantId = shared ? PublicKb.TENANT_ID : actor.tenantId();
        if (!shared && knowledgeAuthz.enabled()) {
            KnowledgeResourceIds.requireTenant(tenantId);
            KnowledgeIdentity.requireExact(actor.userId());
            KnowledgeIdentity.optionalDepartment(actor.department());
        }
        String docId = computeDocId(tenantId, displayName);

        if (!activeWrites.add(docId)) throw new ResponseStatusException(HttpStatus.CONFLICT, "document write in progress");
        try {
            return publishDocument(actor, tenantId, docId, displayName, contentType, text, category, sourceSizeBytes, shared, parsed);
        } finally {
            activeWrites.remove(docId);
        }
    }

    /** 任务库不可用时让错误上抛，不能把查询失败当作该版本空闲。 */
    private void requireAvailableVersion(String tenantId, String docId, int version) {
        if (ingestionJobs != null && ingestionJobs.findByDocumentVersion(tenantId, docId, version)
                .filter(IngestionJob::reservesDocumentVersion).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该文档正在入库，请在任务完成后刷新重试。");
        }
    }

    private DocumentInfo publishDocument(TenantContext.Tenant actor, String tenantId, String docId,
                                         String displayName, String contentType,
                                         String text, String category, long sourceSizeBytes, boolean shared,
                                         ParsedDocument parsed) {
        Optional<DocumentInfo> existing = registry.get(tenantId, docId);
        // 同名覆盖 = 对已存在文档的写：非公共库须有 edit 权，否则拒绝——防只有 ingest 的用户覆盖内容/夺取他人文档。
        // 默认 Noop 恒放行；enforce 时无 edit 抛 403。
        if (existing.isPresent() && !shared
                && !knowledgeAuthz.checkDocument(tenantId, actor.userId(), docId, "edit")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "no edit permission to overwrite existing document");
        }
        boolean createOwner = !shared && existing.isEmpty();
        String department = createOwner ? actor.department() : null;
        if (createOwner && knowledgeAuthz.mode() == AuthzMode.ENFORCE && (department == null || department.isBlank())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "cannot determine uploader's home department; refusing document creation under enforce");
        }
        int nextVersion = existing
                .map(prev -> prev.version() + 1)
                .orElse(1);

        // 权限检查后再查询任务，已知冲突不消耗切分和嵌入预算。
        requireAvailableVersion(tenantId, docId, nextVersion);
        Document doc = Document.from(text);
        doc.metadata()
                .put("tenantId", tenantId)
                .put("docId", docId)
                .put("displayName", displayName)
                .put("file_name", displayName)
                .put("version", String.valueOf(nextVersion));
        if (category != null && !category.isBlank()) {
            doc.metadata().put("category", category);
        }

        long deadline=System.nanoTime()+resources.getPreparationTimeout().toNanos();
        var work=new com.lrj.platform.knowledge.ingest.job.IngestionModelWork(resources,()->{
            if(System.nanoTime()>deadline) throw new com.lrj.platform.knowledge.ingest.job.IngestionResourceException(
                    com.lrj.platform.knowledge.ingest.job.IngestionResourceError.DEADLINE);
        });
        try {
            List<TextSegment> segments = parsed == null
                    ? ChunkIndexing.sequential(splitterFactory.create(work).split(doc))
                    : splitterFactory.split(parsed, doc.metadata(),work);
            // Contextual Retrieval：入库前给每 chunk 加文档级上下文前缀再嵌入（默认关时为 no-op，原样返回）。
            batcher.embeddingBatches(embeddingModel,segments);
            segments = contextualEnricher.enrich(text, segments,work);
            work.validateMetadata(segments);
            // 切分质量打点（F5.3）：记录最终入库形态的尺寸分布/碎块/超大块（默认注入，null 时跳过）。
            if (chunkMetrics != null) {
                chunkMetrics.record(splitterFactory.strategy(), 1, segments);
            }
            // 同步入口使用当前模型，保留既有配置维度守卫；快照重试路径才以历史实际向量维度为准。
            var store = storeRouter.forTenant(tenantId, work.dimension(embeddingModel));
            List<Embedding> embeddings = work.embed(embeddingModel,segments,
                    com.lrj.platform.knowledge.ingest.job.IngestionModelWork.Stage.FINAL_EMBEDDING);
            DocumentInfo info = new DocumentInfo(
                    docId,
                    tenantId,
                    displayName,
                    contentType == null ? "text/plain" : contentType,
                    sourceSizeBytes > 0 ? sourceSizeBytes : text.getBytes(StandardCharsets.UTF_8).length,
                    segments.size(),
                    nextVersion,
                    Instant.now(),
                    category == null || category.isBlank() ? null : category);
            var prepared = new com.lrj.platform.knowledge.ingest.job.PreparedIngestionDocument(info, segments, embeddings);
            var batches = batcher.sinkBatches(prepared);
            // 模型准备期间不占用文档。写入首个片段前，先排除同版本的另一份内容。
            var change = new DocumentRegistry.Change(existing.orElse(null), info);
            var preparedSegments = segments;
            boolean published = registry.applyIfCurrent(change, checkOwnership -> {
                // 准备期间可能已受理异步任务。持锁复查必须在补偿范围之外，避免清除对方的片段。
                requireAvailableVersion(tenantId, docId, nextVersion);
                try {
                    for (var batch : batches) {
                        var part = preparedSegments.subList(batch.from(), batch.to());
                        checkOwnership.run();
                        store.addAll(embeddings.subList(batch.from(), batch.to()), part);
                        checkOwnership.run();
                        segmentIndexer.index(part);
                        if (graphIngestor != null) graphIngestor.ingestSynchronously(part, checkOwnership);
                    }
                    checkOwnership.run();
                    documentMirror.add(preparedSegments);
                    if (createOwner) {
                        checkOwnership.run();
                        knowledgeAuthz.onDocumentCreated(tenantId, docId, actor.userId(), department);
                    }
                } catch (RuntimeException failure) {
                    // 失去占用后，同版本可能已被新请求使用。提交结果未知时也不能清理。
                    try {
                        KnowledgeVersionGarbageCollector.purgeVersion(info, nextVersion, () -> store,
                                documentMirror, segmentIndexer, graphIngestor, checkOwnership);
                    } catch (RuntimeException lost) {
                        if (lost != failure) failure.addSuppressed(lost);
                    }
                    throw failure;
                }
            });
            if (!published) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "document version changed");
            }
            existing.ifPresent(previous -> KnowledgeVersionGarbageCollector.purgeVersion(
                    previous, previous.version(), () -> store, documentMirror, segmentIndexer, graphIngestor));
            audit.record(AuditEventType.DOCUMENT_UPLOADED, Map.of(
                    "docId", docId,
                    "displayName", displayName,
                    "version", nextVersion,
                    "segments", segments.size(),
                    "sizeBytes", info.sizeBytes(),
                    "category", category == null ? "" : category));
            log.info("uploaded knowledge doc tenant={} docId={} name='{}' version={} segments={}",
                    tenantId, docId, displayName, nextVersion, segments.size());
            invalidateSemanticCache();
            return info;
        } finally {
            if(chunkMetrics!=null) chunkMetrics.recordModelWork(work.snapshot());
        }
    }

    public List<DocumentInfo> list() {
        return list(false);
    }

    /** 页大小默认与上限（分页信封用）：调用方传 &lt;=0 取默认，超上限截断为上限。 */
    static final int DEFAULT_PAGE_SIZE = 10;
    static final int MAX_PAGE_SIZE = 100;

    /**
     * @param shared true 时列共享库保留分区（tenantId={@link PublicKb#TENANT_ID}）的文档元数据，
     *               而非调用方租户；共享元数据读取不需特殊 scope（由 controller 关口决定）。
     *               返回结果已按 {@code uploadedAt} 降序、{@code docId} 升序稳定排序（分页翻页需确定序）。
     */
    public List<DocumentInfo> list(boolean shared) {
        return PagedDocuments.sorted(readable(shared, registry.list(partition(shared))));
    }

    /**
     * 分页版列表：在租户隔离 + 文档级授权过滤 <strong>之后</strong>分页，因此 {@code total} 是
     * "调用方可见"的总条数，翻页语义与 {@link #list(boolean)} 完全一致。page 1-based，越界自动 clamp。
     *
     * @param shared 同 {@link #list(boolean)}
     * @param page   请求页码（1-based）；&lt;1 视为 1，超出总页数 clamp 到最后一页
     * @param size   请求页大小；&lt;=0 取 {@link #DEFAULT_PAGE_SIZE}，超 {@link #MAX_PAGE_SIZE} 截断
     */
    public PagedDocuments listPaged(boolean shared, int page, int size) {
        int safeSize = size <= 0 ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE);
        // shadow 也需要全集计算审计差异，不能提前分页。
        if (shared || !knowledgeAuthz.enabled()) {
            Optional<PagedDocuments> indexed = registry.indexedPage(partition(shared), page, safeSize);
            if (indexed.isPresent()) return indexed.get();
        }
        return PagedDocuments.slice(list(shared), page, safeSize);
    }

    /** 空查询沿用索引分页。有关键词时先完成分区及文档判权，再匹配、计数和切页。 */
    public PagedDocuments search(boolean shared, int page, int size, String keyword) {
        if (keyword.isBlank()) return listPaged(shared, page, size);
        String term = keyword.strip().toLowerCase(java.util.Locale.ROOT);
        int limit = size <= 0 ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE);
        var matches = list(shared).stream().filter(doc -> matches(doc.displayName(), term)
                || matches(doc.docId(), term) || matches(doc.category(), term)).toList();
        return PagedDocuments.slice(matches, page, limit);
    }

    private static boolean matches(String value, String term) {
        return value != null && value.toLowerCase(java.util.Locale.ROOT).contains(term);
    }

    /** 列表读判权：shadow 记 would_filter 并返回全集；enforce 过滤为可 view 子集（默认 Noop 恒放行）。 */
    private List<DocumentInfo> readable(boolean shared, List<DocumentInfo> all) {
        if (shared || !knowledgeAuthz.enabled() || all.isEmpty()) {
            return all;
        }
        String tenantId = partition(shared);
        Set<String> docIds = all.stream().map(DocumentInfo::docId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Set<String> readable = knowledgeAuthz.filterReadable(tenantId, TenantContext.current().userId(), docIds);
        if (knowledgeAuthz.mode() != AuthzMode.ENFORCE) {
            return all;
        }
        return all.stream().filter(d -> readable.contains(d.docId())).toList();
    }

    public Optional<DocumentInfo> get(String docId) {
        return get(docId, false);
    }

    /**
     * @param shared true 时读共享库保留分区的单文档元数据（公共库不判权）。
     *               非公共库时按当前用户对该文档做 view 判权（统一 app.rag.authz.mode，默认 Noop 恒放行）。
     */
    public Optional<DocumentInfo> get(String docId, boolean shared) {
        Optional<DocumentInfo> info = registry.get(partition(shared), docId);
        if (info.isEmpty() || shared) {
            return info;
        }
        // 单文档读判权：enforce 拒绝→empty（上层转 404，不泄露文档存在性）；shadow 放行；默认 Noop 恒 true。
        String tenantId = TenantContext.current().tenantId();
        String userId = TenantContext.current().userId();
        if (!knowledgeAuthz.checkDocument(tenantId, userId, docId, "view")) {
            return Optional.empty();
        }
        return info;
    }

    public boolean delete(String docId) {
        return delete(docId, false);
    }

    /** @param shared true 时删共享库保留分区文档（各 sink 从该 tenantId 派生）；scope 关口由 controller 把守。 */
    public boolean delete(String docId, boolean shared) {
        return delete(docId, shared, null, null);
    }

    /** 在上传与删除共用的写入保护内比对列表快照，上传时间用于识别同名重建的相同版本号。 */
    public boolean delete(String docId, boolean shared, Integer expectedVersion, Instant expectedUploadedAt) {
        if ((expectedVersion == null) != (expectedUploadedAt == null) || (expectedVersion != null && expectedVersion < 1)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请同时提供有效的文档版本和上传时间。");
        }
        if (!activeWrites.add(docId)) throw new ResponseStatusException(HttpStatus.CONFLICT, "document write in progress");
        try {
            return deleteExclusive(docId, shared, expectedVersion, expectedUploadedAt);
        } finally {
            activeWrites.remove(docId);
        }
    }

    private boolean deleteExclusive(String docId, boolean shared, Integer expectedVersion, Instant expectedUploadedAt) {
        String tenantId = partition(shared);
        if (managedRetirement!=null) {
            if (shared) return false;
            boolean retired;
            try {
                retired=managedRetirement.retire(tenantId,docId,
                        expectedVersion==null ? null : expectedVersion.longValue(),expectedUploadedAt);
            } catch (com.lrj.platform.knowledge.generation.ManagedRetirement.StaleDocument stale) {
                throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "文档已更新，请刷新列表后重新确认。");
            }
            if (retired) {
                audit.record(AuditEventType.DOCUMENT_DELETED,Map.of("docId",docId,"managed",true));
                invalidateSemanticCache();
            }
            return retired;
        }
        Optional<DocumentInfo> info = registry.get(tenantId, docId);
        if (info.isEmpty()) {
            return false;
        }
        // 单文档删判权（非公共库）：判 edit。enforce 拒绝→false（上层转 404）；shadow 放行；默认 Noop 恒 true。
        if (!shared && !knowledgeAuthz.checkDocument(tenantId, TenantContext.current().userId(), docId, "edit")) {
            return false;
        }
        // 判权后再报告冲突，且必须在撤权、清理索引和删除元数据之前拒绝过期请求。
        if (expectedVersion != null && (info.get().version() != expectedVersion
                || !expectedUploadedAt.equals(info.get().uploadedAt()))) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "文档已更新，请刷新列表后重新确认。");
        }
        // 跨实例也必须先取得同一份快照的删除资格，再撤权并清理；判权期间已换版则不触发任何副作用。
        boolean removed = registry.removeIfCurrent(info.get(), checkOwnership -> {
            if (!shared) {
                checkOwnership.run();
                knowledgeAuthz.onDocumentDeleted(tenantId, docId);
            }
            deleteInternal(info.get(), checkOwnership);
        });
        if (!removed) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "文档已更新或正在处理，请刷新列表后重新确认。");
        }
        audit.record(AuditEventType.DOCUMENT_DELETED, Map.of(
                "docId", docId,
                "displayName", info.get().displayName(),
                "version", info.get().version()));
        log.info("deleted knowledge doc tenant={} docId={} name='{}'", tenantId, docId, info.get().displayName());
        invalidateSemanticCache();
        return true;
    }

    /** 知识变更后失效当前租户语义缓存（松耦合、尽力而为；未配 / 关闭时为 no-op，异常吞掉不阻断）。 */
    private void invalidateSemanticCache() {
        if (cacheInvalidator == null) {
            return;
        }
        try {
            cacheInvalidator.invalidateCurrentTenant();
        } catch (RuntimeException e) {
            log.warn("semantic cache invalidation call failed (ignored): {}", e.toString());
        }
    }

    private void deleteInternal(DocumentInfo info, Runnable checkOwnership) {
        // 物理痕迹清理（向量库 / 词法镜像 / ES / 图谱）一律【尽力而为】：以 registry 元数据删除为逻辑删除的准绳，
        // 任一物理 sink 失败都不得让整个删除返回 500——单条清理失败只记 WARN（残留孤儿向量/边由运维对账），
        // 保证文档仍能从用户工作区消失。
        //
        // 历史上此处仅 catch UnsupportedOperationException，但没有任何后端真的抛这个类型：langchain4j 1.13.1 内存
        // 实现支持 removeAll(Filter)（正常删）、其“不支持”改抛 UnsupportedFeatureException(extends RuntimeException)、
        // Qdrant 等后端删除失败抛普通 RuntimeException、切换 embedding 维度抛 DimensionMismatchException(extends
        // RuntimeException)——全都漏过原窄 catch 上抛成 500，即“删除 RAG 文档报 500”的根因。故这里收宽到 RuntimeException。
        checkOwnership.run();
        try {
            Filter filter = Filter.and(
                    metadataKey("tenantId").isEqualTo(info.tenantId()),
                    metadataKey("docId").isEqualTo(info.docId()));
            var target = storeRouter.forTenant(info.tenantId(), embeddingModel.dimension());
            target.removeAll(filter);
        } catch (RuntimeException ex) {
            log.warn("vector store delete failed (best-effort; leaving orphaned vectors) tenant={} docId={}: {}",
                    info.tenantId(), info.docId(), ex.toString());
        }
        checkOwnership.run();
        documentMirror.removeWhere(seg ->
                seg.metadata() != null
                        && Objects.equals(info.tenantId(), seg.metadata().getString("tenantId"))
                        && Objects.equals(info.docId(), seg.metadata().getString("docId")));
        checkOwnership.run();
        segmentIndexer.deleteByDoc(info.tenantId(), info.docId());
        if (graphIngestor != null) {
            // 常规抽取关系用 displayName#index；Obsidian wikilink 直接写 GraphStore，sourceId=docId。
            // 两种来源键都必须随文档生命周期清理，否则删除 vault 笔记后会留下孤儿边。同样尽力而为，
            // JDBC 图谱库（默认 store=jdbc）删除抛 DataAccessException 也不阻断文档删除。
            for (String source : List.of(info.displayName() + "#", info.docId())) {
                checkOwnership.run();
                try {
                    graphIngestor.removeBySourcePrefix(info.tenantId(), source);
                } catch (RuntimeException ex) {
                    log.warn("graph store delete failed (best-effort; leaving orphaned edges) tenant={} docId={}: {}",
                            info.tenantId(), info.docId(), ex.toString());
                }
            }
        }
    }

    /** 目标分区：共享库固定为保留 tenantId，否则当前租户。 */
    private static String partition(boolean shared) {
        return shared ? PublicKb.TENANT_ID : TenantContext.current().tenantId();
    }

    static String computeDocId(String tenantId, String displayName) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest((tenantId + ":" + displayName).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
