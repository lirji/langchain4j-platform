package com.lrj.platform.knowledge;

import dev.langchain4j.data.document.DocumentSplitter;
import com.lrj.platform.knowledge.lifecycle.SourceWindows;
import com.lrj.platform.knowledge.lifecycle.DocumentParsingProperties;
import com.lrj.platform.knowledge.lifecycle.TablePolicy;
import com.lrj.platform.knowledge.lifecycle.ChunkingPreview;
import com.lrj.platform.knowledge.ingest.job.IngestionPreparedProperties;
import dev.langchain4j.model.TokenCountEstimator;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.openai.OpenAiTokenCountEstimator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 入库切分器工厂：按 {@code app.rag.chunking.*} 配置构建 langchain4j 的 {@link DocumentSplitter}。
 * 支持 recursive / markdown-header / parent-child / semantic 四种策略，字符或 token 计量（token 模式用
 * {@link OpenAiTokenCountEstimator}），语义切分复用注入的 {@link EmbeddingModel}。由 {@code DocumentService}
 * 在文档入库时调用 {@link #create()} 取得切分器。
 */
@Component
public class DocumentSplitterFactory {

    private static final Logger log = LoggerFactory.getLogger(DocumentSplitterFactory.class);

    private final String strategy;
    private final String unit;
    private final int maxSize;
    private final int overlap;
    private final int minSectionSize;
    private final String tokenizerModel;
    private final String parentStrategy;
    private final int parentSize;
    private final int parentOverlap;
    private final int semanticBufferSize;
    private final double semanticPercentile;
    private final int semanticMaxSize;
    private final int semanticMinSize;
    private final EmbeddingModel embeddingModel;
    private boolean useV9 = true;
    private DocumentParsingProperties parsing = new DocumentParsingProperties();

    /** 分块算法和持久快照共用一个版本来源，查询角色不依赖入库组件。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void configureVersion(IngestionPreparedProperties prepared, DocumentParsingProperties limits) {
        useV9 = IngestionPreparedProperties.DEFAULT_PROCESSING_VERSION.equals(prepared.getProcessingVersion());
        parsing = limits;
        log.info("Knowledge ingestion chunking engine={}", useV9 ? "v9" : "v8");
    }

    private int maxChunks = 20_000;
    private boolean interpolatePercentile;
    private com.lrj.platform.knowledge.ingest.job.IngestionResourceProperties resources = new com.lrj.platform.knowledge.ingest.job.IngestionResourceProperties();

    /** 显式启用候选分位算法，保留既有缺省配置及其可重复行为。 */
    @Value("${app.rag.chunking.semantic.interpolate-percentile:false}")
    public void setInterpolatePercentile(boolean value) { interpolatePercentile=value; }
    @org.springframework.beans.factory.annotation.Autowired
    public void setIngestionResources(com.lrj.platform.knowledge.ingest.job.IngestionResourceProperties value) { resources=value; }

    /** 超多碎块会放大模型与索引请求，按文档限制总数而非静默丢弃。 */
    @Value("${app.rag.chunking.max-chunks:20000}")
    public void setMaxChunks(int value) {
        if (value <= 0) throw new IllegalArgumentException("chunking.max-chunks must be positive");
        maxChunks = value;
    }

    /** 文件结构先限定表格/章节/页边界；旧 JSON 文本入口仍可使用 create()。 */
    public java.util.List<dev.langchain4j.data.segment.TextSegment> split(
            com.lrj.platform.knowledge.lifecycle.ParsedDocument document, dev.langchain4j.data.document.Metadata metadata) {
        return split(document,metadata,new com.lrj.platform.knowledge.ingest.job.IngestionModelWork(resources,()->{}));
    }

    /** 所有结构块共享本份文档的语义/增强/最终模型预算，不能按页重置额度。 */
    public java.util.List<dev.langchain4j.data.segment.TextSegment> split(
            com.lrj.platform.knowledge.lifecycle.ParsedDocument document, dev.langchain4j.data.document.Metadata metadata,
            com.lrj.platform.knowledge.ingest.job.IngestionModelWork work) {
        TokenCountEstimator estimator = "tokens".equals(unit) ? new OpenAiTokenCountEstimator(tokenizerModel) : null;
        var strategyInstance = strategySplitter(work, estimator);
        var structured = new com.lrj.platform.knowledge.lifecycle.StructuredDocumentSplitter(
                "semantic".equals(strategy) ? semanticMaxSize : maxSize, maxChunks, strategyInstance, estimator);
        if (useV9) {
            work.localCheckpoint();
            var input = ChunkingPreview.fromParsed(document, parsing);
            // 普通入库没有受管模板，不从用户元数据猜测表头或业务主键。
            var policy = new TablePolicy("local", "unbound", java.util.List.of());
            var decisions = policy.inspect(input.ledger(), work::localCheckpoint);
            var plan = planner(input, work, estimator, strategyInstance).plan(java.util.Map.of(), decisions, policy);
            return structured.splitV9(plan, metadata, work::localCheckpoint);
        }
        return structured.split(document, metadata, work::localCheckpoint);
    }

    public DocumentSplitterFactory(
            @Value("${app.rag.chunking.strategy:recursive}") String strategy,
            @Value("${app.rag.chunking.unit:chars}") String unit,
            @Value("${app.rag.chunking.max-size:${app.rag.chunking.max-chars:300}}") int maxSize,
            @Value("${app.rag.chunking.overlap:50}") int overlap,
            @Value("${app.rag.chunking.min-section-size:0}") int minSectionSize,
            @Value("${app.rag.chunking.tokenizer-model:gpt-4o-mini}") String tokenizerModel,
            @Value("${app.rag.chunking.parent.strategy:recursive}") String parentStrategy,
            @Value("${app.rag.chunking.parent.size:1200}") int parentSize,
            @Value("${app.rag.chunking.parent.overlap:0}") int parentOverlap,
            @Value("${app.rag.chunking.semantic.buffer-size:1}") int semanticBufferSize,
            @Value("${app.rag.chunking.semantic.breakpoint-percentile:95}") double semanticPercentile,
            @Value("${app.rag.chunking.semantic.max-size:1000}") int semanticMaxSize,
            @Value("${app.rag.chunking.semantic.min-size:0}") int semanticMinSize,
            EmbeddingModel embeddingModel) {
        this.strategy = strategy == null ? "recursive" : strategy.trim().toLowerCase();
        this.unit = unit == null ? "chars" : unit.trim().toLowerCase();
        if (!java.util.Set.of("chars", "tokens").contains(this.unit))
            throw new IllegalArgumentException("chunking.unit must be chars or tokens");
        this.maxSize = maxSize;
        this.overlap = overlap;
        this.minSectionSize = Math.max(0, minSectionSize);
        this.tokenizerModel = tokenizerModel;
        this.parentStrategy = parentStrategy == null ? "recursive" : parentStrategy.trim().toLowerCase();
        this.parentSize = parentSize;
        this.parentOverlap = parentOverlap;
        this.semanticBufferSize = semanticBufferSize;
        this.semanticPercentile = semanticPercentile;
        this.semanticMaxSize = semanticMaxSize;
        this.semanticMinSize = semanticMinSize;
        this.embeddingModel = embeddingModel;
    }

    /** v9 离线规划入口，复用实际配置、分词器以及调用方的整文工作预算。 */
    public EvidencePlan plan(com.lrj.platform.knowledge.lifecycle.ChunkingPreview.Preview input,
                             java.util.Map<Integer,java.util.List<Integer>> confirmedTables,
                             com.lrj.platform.knowledge.ingest.job.IngestionModelWork work) {
        return planner(input,work).plan(confirmedTables,null,null);
    }

    /** 使用受控表格策略，先核对代次，再做整份文档的表区判定。 */
    public EvidencePlan planTables(com.lrj.platform.knowledge.lifecycle.ChunkingPreview.Preview input,
                                   com.lrj.platform.knowledge.lifecycle.TablePolicy policy,
                                   com.lrj.platform.knowledge.generation.GenerationSpec spec,
                                   com.lrj.platform.knowledge.ingest.job.IngestionModelWork work) {
        if (!policy.digest().equals(spec.splitting().get("table.templates"))
                || !spec.splitting().entrySet().containsAll(processingConfiguration().entrySet()))
            throw new IllegalArgumentException("TABLE_PROFILE_MISMATCH");
        var planner = planner(input,work);
        var decisions = policy.inspect(input.ledger(),work::localCheckpoint);
        // 必需模板失败时在处理正文和调用语义模型前拒绝整份文档。
        for (var decision : decisions.values()) {
            if (decision.plan().mode() == com.lrj.platform.knowledge.lifecycle.BusinessKeyPlan.Mode.REVIEW)
                throw new IllegalStateException(decision.plan().reason());
        }
        return planner.plan(java.util.Map.of(),decisions,policy);
    }

    private EvidencePlanner planner(com.lrj.platform.knowledge.lifecycle.ChunkingPreview.Preview input,
                                    com.lrj.platform.knowledge.ingest.job.IngestionModelWork work) {
        work.checkpoint();
        TokenCountEstimator estimator = "tokens".equals(unit) ? new OpenAiTokenCountEstimator(tokenizerModel) : null;
        return planner(input, work, estimator, strategySplitter(work, estimator));
    }

    private EvidencePlanner planner(ChunkingPreview.Preview input,
                                    com.lrj.platform.knowledge.ingest.job.IngestionModelWork work,
                                    TokenCountEstimator estimator, DocumentSplitter splitter) {
        var heading = splitter instanceof MarkdownHeaderSplitter markdown ? markdown :
                splitter instanceof ParentChildSplitter && "markdown-header".equals(parentStrategy)
                        ? new MarkdownHeaderSplitter(parentSize,null,estimator,minSectionSize) : null;
        var semantic = splitter instanceof SemanticChunkingSplitter candidate ? candidate : null;
        String actual = java.util.Set.of("recursive","markdown-header","parent-child","semantic").contains(strategy)
                ? strategy : "recursive-fallback";
        return new EvidencePlanner(input,work,estimator,actual,semantic == null ? maxSize : semanticMaxSize,
                overlap,maxChunks,parentSize,parentOverlap,heading,semantic);
    }

    public DocumentSplitter create() {
        // 返回可复用 splitter，但每次独立文档调用新建额度；结构块内部通过显式 work 共享。
        return document -> create(new com.lrj.platform.knowledge.ingest.job.IngestionModelWork(resources,()->{})).split(document);
    }

    /** 同步正文和可靠文件入口显式传入同一个准备上下文。 */
    public DocumentSplitter create(com.lrj.platform.knowledge.ingest.job.IngestionModelWork work) {
        // 同步纯文本与文件共用 v9 预算、父文与原文定位，历史版本仍走原入口。
        if (useV9) {
            return document -> split(com.lrj.platform.knowledge.lifecycle.ParsedDocument.plain(document.text()),
                    document.metadata(), work);
        }
        boolean tokenMode = "tokens".equals(unit);
        TokenCountEstimator estimator = tokenMode ? new OpenAiTokenCountEstimator(tokenizerModel) : null;
        DocumentSplitter splitter = strategySplitter(work, estimator);
        return document -> {
            var result = splitter.split(document);
            if (result.size() > maxChunks) throw new com.lrj.platform.knowledge.lifecycle.DocumentParsingException(
                    com.lrj.platform.knowledge.lifecycle.DocumentParsingError.STRUCTURE_LIMIT, null);
            return result.stream().map(segment -> {
                if (!java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(segment.text()))
                    throw new IllegalArgumentException("invalid chunk encoding");
                var metadata=segment.metadata().copy();
                if(metadata.getString(SemanticChunkingSplitter.ACTUAL_STRATEGY)==null)
                    metadata.put(SemanticChunkingSplitter.ACTUAL_STRATEGY,
                            java.util.Set.of("recursive","markdown-header","parent-child","semantic").contains(strategy)?strategy:"recursive-fallback");
                return dev.langchain4j.data.segment.TextSegment.from(segment.text(),metadata);
            }).toList();
        };
    }

    /** 结构入口需要保留具体策略，以便跨段聚合，并在整文范围检查片数。 */
    private DocumentSplitter strategySplitter(com.lrj.platform.knowledge.ingest.job.IngestionModelWork work,
                                               TokenCountEstimator estimator) {
        DocumentSplitter recursive = new SourceWindows(maxSize, overlap, maxChunks, estimator, work::localCheckpoint);

        DocumentSplitter splitter = switch (strategy) {
            case "recursive" -> recursive;
            case "markdown-header" -> new MarkdownHeaderSplitter(maxSize, recursive, estimator, minSectionSize);
            case "parent-child" -> new ParentChildSplitter(buildParentSplitter(estimator, work::localCheckpoint), recursive, parentSize);
            case "semantic" -> buildSemanticSplitter(estimator,work);
            default -> {
                log.warn("Unknown app.rag.chunking.strategy '{}', falling back to recursive", strategy);
                yield recursive;
            }
        };
        log.info("Knowledge chunking: strategy={} unit={} max-size={} overlap={}",
                strategy, unit, maxSize, overlap);
        return splitter;
    }

    private DocumentSplitter buildSemanticSplitter(TokenCountEstimator estimator,com.lrj.platform.knowledge.ingest.job.IngestionModelWork work) {
        DocumentSplitter fallback = new SourceWindows(semanticMaxSize, overlap, maxChunks, estimator, work::localCheckpoint);
        return new SemanticChunkingSplitter(embeddingModel, semanticBufferSize, semanticPercentile,
                semanticMaxSize, semanticMinSize, fallback, estimator,work,interpolatePercentile);
    }

    private DocumentSplitter buildParentSplitter(TokenCountEstimator estimator, Runnable checkpoint) {
        DocumentSplitter parentRecursive = new SourceWindows(parentSize, parentOverlap, maxChunks, estimator, checkpoint);
        return switch (parentStrategy) {
            case "recursive" -> parentRecursive;
            case "markdown-header" -> new MarkdownHeaderSplitter(parentSize, parentRecursive, estimator, minSectionSize);
            default -> {
                log.warn("Unknown app.rag.chunking.parent.strategy '{}', falling back to recursive", parentStrategy);
                yield parentRecursive;
            }
        };
    }

    public String strategy() {
        return strategy;
    }

    /** 快照记录实际生成配置，便于复现；只包含切分参数，不导出环境或凭据。 */
    public java.util.Map<String, String> processingConfiguration() {
        return java.util.Map.ofEntries(
                java.util.Map.entry("maxChunks", Integer.toString(maxChunks)),
                java.util.Map.entry("strategy", strategy), java.util.Map.entry("unit", unit),
                java.util.Map.entry("maxSize", Integer.toString(maxSize)),
                java.util.Map.entry("overlap", Integer.toString(overlap)),
                java.util.Map.entry("minSectionSize", Integer.toString(minSectionSize)),
                java.util.Map.entry("tokenizerModel", tokenizerModel == null ? "" : tokenizerModel),
                java.util.Map.entry("parentStrategy", parentStrategy),
                java.util.Map.entry("parentSize", Integer.toString(parentSize)),
                java.util.Map.entry("parentOverlap", Integer.toString(parentOverlap)),
                java.util.Map.entry("semanticBufferSize", Integer.toString(semanticBufferSize)),
                java.util.Map.entry("semanticPercentile", Double.toString(semanticPercentile)),
                java.util.Map.entry("semanticInterpolatePercentile", Boolean.toString(interpolatePercentile)),
                java.util.Map.entry("semanticMaxSize", Integer.toString(semanticMaxSize)),
                java.util.Map.entry("semanticMinSize", Integer.toString(semanticMinSize)));
    }
}
