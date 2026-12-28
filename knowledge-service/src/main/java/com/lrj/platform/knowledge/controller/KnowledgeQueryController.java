package com.lrj.platform.knowledge.controller;

import com.lrj.platform.knowledge.KnowledgeQueryService;
import com.lrj.platform.protocol.knowledge.KnowledgeHit;
import com.lrj.platform.protocol.knowledge.KnowledgeQueryReply;
import com.lrj.platform.protocol.knowledge.KnowledgeQueryRequest;
import com.lrj.platform.protocol.knowledge.KnowledgeRuntimeView;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * RAG 检索查询入口：暴露 {@code POST /rag/query}（别名 {@code /knowledge/query}）委托 {@link KnowledgeQueryService}
 * 做租户隔离的混合检索并映射为 {@link KnowledgeQueryReply}，以及 {@code GET /rag/config} 返回
 * {@link KnowledgeRuntimeView} 供前端做能力协商（共享库是否开启、RAG 运行时视图，来自 {@link RagRuntimeInfo}）。
 */
@RestController
public class KnowledgeQueryController {

    /** {@code GET /rag/config} 合同版本，前端能力协商用（v2 起附带 rag 运行时视图）。 */
    private static final int CONFIG_CONTRACT_VERSION = 2;
    /** 共享库当前不支持图片入库（仅文本），前端据此禁用共享图片入口。 */
    private static final boolean SHARED_IMAGES_SUPPORTED = false;

    private final KnowledgeQueryService queryService;
    private io.micrometer.core.instrument.MeterRegistry meters;

    /** 仅统计展开结果，不以文档、用户或租户作为指标标签。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMeters(io.micrometer.core.instrument.MeterRegistry meters) {
        this.meters = meters;
    }
    private final RagRuntimeInfo ragRuntimeInfo;

    public KnowledgeQueryController(KnowledgeQueryService queryService, RagRuntimeInfo ragRuntimeInfo) {
        this.queryService = queryService;
        this.ragRuntimeInfo = ragRuntimeInfo;
    }

    @PostMapping({"/rag/query", "/knowledge/query"})
    public ResponseEntity<KnowledgeQueryReply> query(@RequestBody KnowledgeQueryRequest request) {
        try {
            if (request.entryDocumentId() != null) {
                return ResponseEntity.ok(toReply(queryService.linked(request.query(), request.topK(),
                        request.minScore(), request.category(), request.documentIds(), request.entryDocumentId())));
            }
            KnowledgeQueryService.QueryResult result = request.documentIds() != null
                    ? queryService.query(request.query(), request.topK(), request.minScore(), request.category(), request.documentIds())
                    : queryService.query(
                    request.query(),
                    request.topK(),
                    request.minScore(),
                    request.category());
            boolean expand = Boolean.TRUE.equals(request.includeContext());
            var reply = toReply(result, expand);
            if (expand && meters != null) {
                for (var hit : reply.hits()) {
                    meters.counter("rag.query.parent", "outcome",
                            hit.contextText() == null ? "child_only" : "expanded").increment();
                }
            }
            return ResponseEntity.ok(reply);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().header("X-Error", e.getMessage()).build();
        }
    }

    /**
     * 运行时共享库状态（需认证——由边缘内部 JWT 关口把守，无需额外 scope）。前端据此决定是否展示
     * 共享库 tab / 共享图片入口。
     */
    @GetMapping("/rag/config")
    public KnowledgeRuntimeView config() {
        return new KnowledgeRuntimeView(
                CONFIG_CONTRACT_VERSION,
                queryService.publicKbEnabled(),
                SHARED_IMAGES_SUPPORTED,
                ragRuntimeInfo.view());
    }

    private static KnowledgeQueryReply toReply(KnowledgeQueryService.QueryResult result) {
        return toReply(result, false);
    }

    /** 主查询完成版本和授权过滤后才读取父文；旧客户端及链接查询保持子块响应。 */
    static KnowledgeQueryReply toReply(KnowledgeQueryService.QueryResult result, boolean expand) {
        var seen = new java.util.HashSet<java.util.List<String>>();
        var hits = new java.util.ArrayList<KnowledgeHit>();
        int remaining = 16384;
        for (var hit : result.hits()) {
            String context = null;
            var metadata = hit.sourceMetadata();
            String id = metadata.get("parent_id"), body = metadata.get("parent_text");
            if (expand && id != null && body != null && hit.docId() != null && hit.version() != null
                    && hit.text() != null && body.contains(hit.text()) && !body.equals(hit.text())
                    && body.length() <= remaining && seen.add(java.util.List.of(visibilityOf(hit),hit.docId(),hit.version(),id))) {
                context = body;
                remaining -= body.length();
            }
            hits.add(new KnowledgeHit(hit.id(),hit.score(),hit.docId(),hit.displayName(),hit.category(),
                    hit.index(),hit.text(),hit.source(),visibilityOf(hit),hit.version(),
                    com.lrj.platform.knowledge.lifecycle.SourceProvenance.publicMetadata(metadata),context));
        }
        return new KnowledgeQueryReply(result.query(), result.tenantId(), java.util.List.copyOf(hits));
    }
    /** shared → {@code "public"}（共享库保留分区），否则 {@code "tenant"}（当前租户）。 */
    private static String visibilityOf(KnowledgeQueryService.Hit hit) {
        return hit.shared() ? "public" : "tenant";
    }
}
