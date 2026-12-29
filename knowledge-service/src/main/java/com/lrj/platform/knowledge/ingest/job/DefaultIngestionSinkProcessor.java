package com.lrj.platform.knowledge.ingest.job;

import com.lrj.platform.knowledge.authz.KnowledgeAuthz;
import com.lrj.platform.knowledge.generation.GenerationStores;
import com.lrj.platform.knowledge.es.SegmentIndexer;
import com.lrj.platform.knowledge.graph.GraphIngestor;
import com.lrj.platform.knowledge.lifecycle.DocumentRegistry;
import com.lrj.platform.knowledge.store.EmbeddingStoreRouter;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingStore;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Java 领域副作用执行器。每个 sink 都使用文档版本构造稳定主键；REGISTRY 是最后的可见性提交点。
 */
public class DefaultIngestionSinkProcessor implements IngestionSinkProcessor {

    private final EmbeddingStoreRouter storeRouter;
    private final SegmentIndexer segmentIndexer;
    private final GraphIngestor graphIngestor;
    private final KnowledgeAuthz authorization;
    private final DocumentRegistry registry;
    private final IngestionBatcher batcher;
    private com.lrj.platform.knowledge.generation.ManagedEvidenceWorker evidence;

    private GenerationStores generations;

    /** 受管写入与查询复用同一份物理目标白名单。 */
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setGenerationStores(GenerationStores stores) { this.generations=stores; }

    /** 仅在明确开启的受管工作进程中注入，旧部署保持原处理路径。 */
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setEvidenceWorker(com.lrj.platform.knowledge.generation.ManagedEvidenceWorker worker) {
        this.evidence=worker;
    }

    public DefaultIngestionSinkProcessor(
            EmbeddingStoreRouter storeRouter,
            EmbeddingModel embeddingModel,
            SegmentIndexer segmentIndexer,
            GraphIngestor graphIngestor,
            KnowledgeAuthz authorization,
            DocumentRegistry registry
    ) {
        this(storeRouter, embeddingModel, segmentIndexer, graphIngestor, authorization, registry, new IngestionResourceProperties());
    }

    /** 分批预算共享准备器配置，重试仍使用原快照的最终下标构造主键。 */
    public DefaultIngestionSinkProcessor(EmbeddingStoreRouter storeRouter, EmbeddingModel embeddingModel,
            SegmentIndexer segmentIndexer, GraphIngestor graphIngestor, KnowledgeAuthz authorization,
            DocumentRegistry registry, IngestionResourceProperties resources) {
        this.batcher = new IngestionBatcher(resources);
        this.storeRouter = Objects.requireNonNull(storeRouter);
        Objects.requireNonNull(embeddingModel);
        this.segmentIndexer = Objects.requireNonNull(segmentIndexer);
        this.graphIngestor = graphIngestor;
        this.authorization = Objects.requireNonNull(authorization);
        this.registry = Objects.requireNonNull(registry);
    }

    @Override
    public void process(
            IngestionJob job,
            PreparedIngestionDocument prepared,
            IngestionSink sink
    ) {
        process(job, prepared, sink, () -> { });
    }

    /** 批次失败不推进 sink；恢复时所有已发批次按稳定 ID 重放。 */
    @Override
    public void process(IngestionJob job, PreparedIngestionDocument prepared, IngestionSink sink, Runnable checkpoint) {
        checkpoint.run();
        var info = prepared.info();
        if (!job.tenantId().equals(info.tenantId()) || !job.documentId().equals(info.docId())
                || job.documentVersion() != info.version() || info.deleted()) {
            throw new IllegalArgumentException("prepared document does not match job");
        }
        if (evidence==null && prepared.segments().getFirst().metadata().getString("v9_artifact")!=null)
            throw new IllegalStateException("INDEX_WORKER_MISMATCH");
        if (generations!=null && evidence==null) throw new IllegalStateException("INDEX_WORKER_MISMATCH");
        var derived=evidence==null ? prepared : evidence.derived(job,prepared,checkpoint);
        var current = registry.get(job.tenantId(), job.documentId()).orElse(null);
        // 注册表是最后一个阶段。提交响应丢失后，只允许确认同一快照，不能重写已发布的片段。
        if (info.equals(current)) {
            if (evidence!=null && sink==IngestionSink.REGISTRY) evidence.publish(job,prepared,checkpoint);
            return;
        }
        // 自动重试也必须检查提交主体当前的编辑权，不能沿用排队前的许可。
        if (!job.newDocument() && authorization.enabled()
                && !authorization.checkDocument(job.tenantId(),job.userId(),job.documentId(),"edit")) {
            throw new IngestionAuthorizationException("edit permission required");
        }
        var change = new DocumentRegistry.Change(current, info);
        if (sink == IngestionSink.REGISTRY) {
            // 快照读取后可能失去任务租约；提交前再次确认。暂时占用不应直接转入永久失败。
            checkpoint.run();
            if (evidence!=null) evidence.beforeCommit(job,prepared,checkpoint);
            if (!registry.commitVersion(info)) {
                throw new IllegalStateException("document busy or changed during commit");
            }
            if (evidence!=null) evidence.publish(job,prepared,checkpoint);
            return;
        }
        boolean staged = registry.stageIfCurrent(change, ownership -> {
            Runnable guard = () -> {
                checkpoint.run();
                ownership.run();
            };
            guard.run();
            writeDerived(job, derived, sink, guard);
        });
        // 短暂占用交给现有退避策略，下次重读快照再判定是否已过期。
        if (!staged) throw new IllegalStateException("document busy or changed during ingestion");
    }

    private void writeDerived(IngestionJob job, PreparedIngestionDocument prepared,
                              IngestionSink sink, Runnable checkpoint) {
        switch (sink) {
            case VECTOR, ELASTICSEARCH, GRAPH -> {
                List<IngestionBatcher.Batch> batches = batcher.sinkBatches(prepared);
                int dimension=prepared.embeddings().getFirst().dimension();
                var view=generations==null?null:evidence.writeView(job,checkpoint);
                var target=view==null?null:generations.resolve(view,dimension);
                EmbeddingStore<TextSegment> store = sink!=IngestionSink.VECTOR?null:
                        target==null?storeRouter.forTenant(job.tenantId(),dimension):target.vectors();
                var indexer=target==null?segmentIndexer:target.indexer();
                for (var batch : batches) {
                    checkpoint.run();
                    if (view!=null) generations.verify(view);
                    List<TextSegment> segments = prepared.segments().subList(batch.from(), batch.to());
                    if (sink == IngestionSink.VECTOR) {
                        store.addAll(vectorIds(job, batch), prepared.embeddings().subList(batch.from(), batch.to()), segments);
                    } else if (sink == IngestionSink.ELASTICSEARCH) {
                        indexer.index(segments);
                    } else if (graphIngestor != null) {
                        graphIngestor.ingestSynchronously(segments, checkpoint);
                    }
                    checkpoint.run();
                    if (view!=null) generations.verify(view);
                }
            }
            case AUTHORIZATION -> {
                if (job.newDocument()) {
                    checkpoint.run();
                    authorization.onDocumentCreated(
                            job.tenantId(), job.documentId(), job.userId(), job.department());
                }
            }
            case REGISTRY -> throw new IllegalStateException("registry is not a derived sink");
        }
    }

    private List<String> vectorIds(IngestionJob job, IngestionBatcher.Batch batch) {
        List<String> ids = new ArrayList<>(batch.to() - batch.from());
        for (int index = batch.from(); index < batch.to(); index++) {
            String versionedKey = job.tenantId() + "/" + job.documentId()
                    + "/v" + job.documentVersion() + "/" + index;
            // 全文下标不随批次或重试变化；Qdrant 仍使用确定性 UUID。
            ids.add(UUID.nameUUIDFromBytes(versionedKey.getBytes(StandardCharsets.UTF_8)).toString());
        }
        return ids;
    }
}
