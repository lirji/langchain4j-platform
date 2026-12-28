package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.lifecycle.*;
import com.lrj.platform.security.TenantContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.*;
import static com.lrj.platform.knowledge.generation.TableTemplateRegistry.*;

/** 仅在隔离管理实例启用。调用方不能指定分区、代次、审批主体或存储键。 */
@RestController
@ConditionalOnExpression("${app.rag.v9.admin-enabled:false} && '${app.rag.runtime.role:combined}' == 'combined'")
final class EvidenceAdminController {
    private final CatalogStore store;
    private final String partition, source;
    private final byte[] token;
    private final Environment env;
    private final DocumentRegistry documents;
    private final DocumentSplitterFactory splitter;
    private final DocumentParsingProperties limits;

    EvidenceAdminController(StringRedisTemplate redis,Environment env,DocumentRegistry documents,
                            DocumentSplitterFactory splitter,DocumentParsingProperties limits) {
        this.env=env;
        this.documents=documents;
        this.splitter=splitter;
        this.limits=limits;
        partition=env.getRequiredProperty("app.rag.v9.partition");
        source=env.getRequiredProperty("app.rag.v9.source-type");
        String key=env.getRequiredProperty("app.rag.v9.admin-token");
        if (!key.matches("[a-zA-Z0-9._~-]{32,256}") || key.equals(env.getProperty("app.rag.v9.service-token"))
                || !"redis".equals(env.getProperty("app.rag.registry.store"))
                || env.getProperty("app.rag.runtime.legacy-write-enabled",Boolean.class,true))
            throw new IllegalStateException("INDEX_ADMIN_CONFIG");
        token=key.getBytes(StandardCharsets.UTF_8);
        store=new CatalogStore.Redis(redis,env.getProperty("app.rag.v9.prefix","v9:"),partition);
    }

    enum Operation { SUBMIT, REVIEW, REVOKE, READ, BOOTSTRAP }
    record Command(Operation operation,int revision,String digest,Definition definition,Decision decision) {}

    /** 每种操作独立授权。审批、撤销均需提供读到的精确摘要。 */
    @PostMapping("/internal/knowledge/evidence/templates")
    ResponseEntity<?> apply(@RequestHeader(value="X-Evidence-Admin",required=false) String supplied,
                            @RequestBody Command request) {
        var actor=TenantContext.captureRaw();
        if (request.operation()==null || request.revision()<1) return ResponseEntity.badRequest().build();
        if (supplied==null || !MessageDigest.isEqual(token,supplied.getBytes(StandardCharsets.UTF_8))
                || actor==null || !partition.equals(actor.tenantId()) || "anonymous".equals(actor.userId())
                || !actor.hasScope("ingest") || !actor.hasScope("v9.template."+request.operation().name().toLowerCase(Locale.ROOT)))
            return ResponseEntity.status(403).build();
        var registry=new TableTemplateRegistry(store,partition,(p,s,a)->actor.userId(),Clock.systemUTC());
        try {
            Object result=switch(request.operation()) {
                case SUBMIT -> registry.submit(source,request.revision(),Objects.requireNonNull(request.definition()));
                case REVIEW -> registry.review(source,request.revision(),request.digest(),Objects.requireNonNull(request.decision()));
                case REVOKE -> registry.revoke(source,request.revision(),request.digest());
                case READ -> registry.history(source,request.revision());
                case BOOTSTRAP -> bootstrap(registry,request);
            };
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
        } catch (SecurityException denied) { return ResponseEntity.status(403).build(); }
        catch (IllegalArgumentException | NullPointerException invalid) { return ResponseEntity.badRequest().build(); }
        catch (IllegalStateException conflict) { return ResponseEntity.status(409).build(); }
    }

    /** 仅用于已停写的空分区。复核审批与创建首代共用一个条件提交，禁止覆盖已有代次。 */
    private String bootstrap(TableTemplateRegistry registry,Command request) {
        var json=new ObjectMapper();
        var artifacts=json.readValue(env.getRequiredProperty("app.rag.v9.artifacts"),GenerationSpec.Artifacts.class);
        var approved=registry.resolve(source,artifacts.templates());
        check(approved.revision()==request.revision() && artifacts.templates().equals(request.digest())
                && documents.list(partition).isEmpty());
        var spec=GenerationSpec.from(splitter,limits,artifacts);
        var route=new GenerationRoute(partition,"G1",1,0,0,GenerationRoute.Gate.OPEN,false,spec);
        var expected=new HashMap<>(approved.conditions());
        expected.put("route","");
        return store.commit(new CatalogStore.Change("bootstrap",spec.fingerprint(),expected,
                Map.of("route",json.writeValueAsString(route)),spec.fingerprint()));
    }
}
