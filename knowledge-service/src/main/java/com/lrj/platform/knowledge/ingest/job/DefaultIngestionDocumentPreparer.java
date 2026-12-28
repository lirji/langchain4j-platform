package com.lrj.platform.knowledge.ingest.job;

import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.ingest.ContextualEnricher;
import com.lrj.platform.knowledge.lifecycle.DocumentInfo;
import com.lrj.platform.knowledge.lifecycle.DocumentTextExtractor;
import com.lrj.platform.knowledge.observability.ChunkMetrics;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.model.embedding.EmbeddingModel;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import java.io.InputStream;
import java.time.Clock;
import java.util.Objects;

/**
 * worker 侧原文准备器：读取对象存储并完成解析、切分、上下文增强和 embedding。
 * 仅尚未绑定准备结果时运行；worker 将最终结果持久化，sink 重试不再调用解析或模型。
 */
public class DefaultIngestionDocumentPreparer implements IngestionDocumentPreparer {

    private final DocumentSourceStore sources;
    private final DocumentTextExtractor textExtractor;
    private final DocumentSplitterFactory splitterFactory;
    private final ContextualEnricher contextualEnricher;
    private final EmbeddingModel embeddingModel;
    private final ChunkMetrics chunkMetrics;
    private final Clock clock;
    private final IngestionResourceProperties resources;
    private final IngestionBatcher batcher;
    private com.lrj.platform.knowledge.generation.ManagedEvidenceWorker evidence;

    /** 仅在明确开启的受管工作进程中注入，旧部署保持原处理路径。 */
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setEvidenceWorker(com.lrj.platform.knowledge.generation.ManagedEvidenceWorker worker) {
        this.evidence=worker;
    }
    private ObservationRegistry registry = ObservationRegistry.NOOP;

    /** 离线解析无需指标后端。容器内采用统一注册表，标签只允许固定阶段和结果。 */
    @Autowired(required = false)
    public void setObservations(ObservationRegistry registry) {
        this.registry = registry;
    }

    private <T> T stage(String name, java.util.concurrent.Callable<T> task) throws Exception {
        var observation = Observation.createNotStarted("rag.ingestion.stage", registry)
                .lowCardinalityKeyValue("stage", name).start();
        boolean done = false;
        try (var scope = observation.openScope()) {
            T result = task.call();
            done = true;
            return result;
        } finally {
            observation.lowCardinalityKeyValue("outcome", done ? "success" : "failure").stop();
        }
    }

    public DefaultIngestionDocumentPreparer(
            DocumentSourceStore sources,
            DocumentTextExtractor textExtractor,
            DocumentSplitterFactory splitterFactory,
            ContextualEnricher contextualEnricher,
            EmbeddingModel embeddingModel,
            ChunkMetrics chunkMetrics,
            Clock clock
    ) {
        this(sources,textExtractor,splitterFactory,contextualEnricher,embeddingModel,chunkMetrics,clock,new IngestionResourceProperties());
    }

    /** 生产预算与准备阶段边界由配置提供，便捷测试构造沿用安全缺省。 */
    public DefaultIngestionDocumentPreparer(DocumentSourceStore sources, DocumentTextExtractor textExtractor,
            DocumentSplitterFactory splitterFactory, ContextualEnricher contextualEnricher, EmbeddingModel embeddingModel,
            ChunkMetrics chunkMetrics, Clock clock, IngestionResourceProperties resources) {
        this.resources = resources; this.batcher = new IngestionBatcher(resources);
        this.sources = Objects.requireNonNull(sources);
        this.textExtractor = Objects.requireNonNull(textExtractor);
        this.splitterFactory = Objects.requireNonNull(splitterFactory);
        this.contextualEnricher = Objects.requireNonNull(contextualEnricher);
        this.embeddingModel = Objects.requireNonNull(embeddingModel);
        this.chunkMetrics = chunkMetrics;
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public PreparedIngestionDocument prepare(IngestionJob job) throws Exception {
        return prepare(job, () -> { });
    }

    /** 整文预检查和批次检查同时执行；预算截止不能被任务心跳无限延长。 */
    @Override
    public PreparedIngestionDocument prepare(IngestionJob job, Runnable leaseCheckpoint) throws Exception {
        return stage("prepare", () -> prepareWithinBudget(job, leaseCheckpoint));
    }

    private PreparedIngestionDocument prepareWithinBudget(IngestionJob job, Runnable leaseCheckpoint) throws Exception {
        long deadline = System.nanoTime() + resources.getPreparationTimeout().toNanos();
        Runnable checkpoint = () -> {
            leaseCheckpoint.run();
            if (System.nanoTime() > deadline) throw new IngestionResourceException(IngestionResourceError.DEADLINE);
        };
        var work=new IngestionModelWork(resources,checkpoint);
        try {
            checkpoint.run();
            if (evidence!=null) return evidence.prepare(job,work,embeddingModel);
            com.lrj.platform.knowledge.lifecycle.ParsedDocument parsed;
            try (InputStream input = sources.open(job.tenantId(), job.source())) {
                parsed = stage("parse", () -> textExtractor.parse(input, job.displayName()));
            }
            String text = parsed.text();
            checkpoint.run();
            Document document = Document.from(text);
            document.metadata()
                    .put("tenantId", job.tenantId())
                    .put("docId", job.documentId())
                    .put("displayName", job.displayName())
                    .put("file_name", job.displayName())
                    .put("version", Long.toString(job.documentVersion()));
            if (job.category() != null) {
                document.metadata().put("category", job.category());
            }

            var chunks = stage("split", () -> splitterFactory.split(parsed, document.metadata(),work));
            // 在可选上下文模型调用前预检查原文，避免明显超限文档先产生额外计费调用。
            batcher.embeddingBatches(embeddingModel,chunks);
            checkpoint.run();
            var segments = stage("enrich", () -> contextualEnricher.enrich(text, chunks, work));
            work.validateMetadata(segments);
            checkpoint.run();
            if (chunkMetrics != null) {
                chunkMetrics.record(splitterFactory.strategy(), 1, segments);
            }
            var embeddings = stage("embed", () -> work.embed(embeddingModel,segments,IngestionModelWork.Stage.FINAL_EMBEDDING));
            DocumentInfo info = new DocumentInfo(
                    job.documentId(),
                    job.tenantId(),
                    job.displayName(),
                    job.source().contentType(),
                    job.source().size(),
                    segments.size(),
                    Math.toIntExact(job.documentVersion()),
                    clock.instant(),
                    job.category());
            return new PreparedIngestionDocument(info, segments, embeddings);
        } finally {
            if(chunkMetrics!=null) chunkMetrics.recordModelWork(work.snapshot());
        }
    }
}
