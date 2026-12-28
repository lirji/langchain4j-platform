package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.KnowledgeQueryService;
import com.lrj.platform.knowledge.authz.*;
import com.lrj.platform.knowledge.evidence.*;
import com.lrj.platform.knowledge.lifecycle.DocumentRegistry;
import com.lrj.platform.protocol.knowledge.*;
import com.lrj.platform.security.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** 仅供会话服务调用。用户身份由内部 JWT 过滤器还原，额外的服务凭据不授予文档权限。 */
@RestController
@ConditionalOnExpression("${app.rag.v9.enabled:false} && ('${app.rag.runtime.role:combined}' == 'query' || '${app.rag.runtime.role:combined}' == 'combined')")
final class EvidenceReadController {
    private final KnowledgeQueryService search;
    private final KnowledgeAuthz authz;
    private final DocumentRegistry documents;
    private final StringRedisTemplate redis;
    private final EvidenceArchive.Reader reader;
    private final String prefix;
    private final byte[] credential;

    EvidenceReadController(KnowledgeQueryService search, KnowledgeAuthz authz, DocumentRegistry documents,
            StringRedisTemplate redis, EvidenceArchive.Reader reader,
            @Value("${app.rag.v9.prefix:v9:}") String prefix,
            @Value("${app.rag.v9.service-token}") String token) {
        if (authz.mode()!=AuthzMode.ENFORCE || !token.matches("[a-zA-Z0-9._~-]{32,256}"))
            throw new IllegalArgumentException("EVIDENCE_ACCESS_CONFIG");
        this.search=search;
        this.authz=authz;
        this.documents=documents;
        this.redis=redis;
        this.reader=reader;
        this.prefix=prefix;
        this.credential=token.getBytes(StandardCharsets.UTF_8);
    }

    private boolean trusted(String supplied) {
        var tenant=TenantContext.captureRaw();
        return supplied!=null && tenant!=null && tenant.hasScope("chat") && !"anonymous".equals(tenant.userId())
                && MessageDigest.isEqual(credential,supplied.getBytes(StandardCharsets.UTF_8));
    }

    private ProjectionCatalog catalog() {
        String tenant=TenantContext.current().tenantId();
        return new ProjectionCatalog(new CatalogStore.Redis(redis,prefix,tenant),tenant);
    }

    private VerifiedEvidenceQuery runtime(ProjectionCatalog catalog) {
        return new VerifiedEvidenceQuery(catalog,authz,reader,new EvidenceReceipts.Redis(redis,prefix),
                id -> documents.get(id.partition(),id.document())
                        .filter(info -> !info.deleted() && info.version()==id.version()).isPresent());
    }

    /** 只展开由本次混合检索选出的、具备相同投影标识的私有片段。 */
    @PostMapping("/internal/knowledge/evidence/query")
    ResponseEntity<SentenceEvidence> query(@RequestHeader(value="X-Evidence-Service",required=false) String token,
                                            @RequestBody KnowledgeQueryRequest request) {
        if (!trusted(token)) return ResponseEntity.status(403).build();
        if (request.entryDocumentId()!=null || !Boolean.TRUE.equals(request.includeContext()))
            return ResponseEntity.status(422).build();
        try {
            RequestDeadlineContext.requireActive();
            var catalog=catalog();
            var view=catalog.current().view();
            var result=search.query(request.query(),request.topK(),request.minScore(),request.category(),request.documentIds());
            if (!view.partition().equals(result.tenantId())) throw new SecurityException();
            var hits=new ArrayList<VerifiedEvidenceQuery.Hit>();
            for (var hit:result.hits()) {
                if (hit.shared() || hit.docId()==null || hit.index()==null || !hit.index().matches("[0-9]{1,5}")) continue;
                var projection=catalog.visible(view,hit.docId());
                if (projection==null || !Long.toString(projection.version()).equals(hit.version())
                        || !projection.artifact().equals(hit.sourceMetadata().get("v9_artifact"))) continue;
                hits.add(new VerifiedEvidenceQuery.Hit(projection.identity(),Integer.parseInt(hit.index())));
            }
            var selected=runtime(catalog).select(view,hits,RequestDeadlineContext::requireActive);
            if (selected.groups().isEmpty()) return ResponseEntity.status(422).build();
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(selected);
        } catch (SecurityException | ProjectionCatalog.StaleView stale) { return ResponseEntity.status(409).build(); }
        catch (IllegalArgumentException bad) { return ResponseEntity.badRequest().build(); }
        catch (IOException | RuntimeException unavailable) { return ResponseEntity.status(503).build(); }
    }

    /** 复核成功只返回 204，禁止从回执检索正文。 */
    @PostMapping("/internal/knowledge/evidence/verify")
    ResponseEntity<Void> verify(@RequestHeader(value="X-Evidence-Service",required=false) String token,
                                @RequestBody SentenceEvidence.Proof proof) {
        if (!trusted(token)) return ResponseEntity.status(403).build();
        try {
            runtime(catalog()).verify(proof,RequestDeadlineContext::requireActive);
            return ResponseEntity.noContent().build();
        } catch (SecurityException | ProjectionCatalog.StaleView stale) { return ResponseEntity.status(409).header("X-Error","EVIDENCE_STALE").build(); }
        catch (RuntimeException unavailable) { return ResponseEntity.status(503).build(); }
    }
}
