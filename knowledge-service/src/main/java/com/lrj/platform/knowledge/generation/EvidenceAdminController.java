package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.ingest.job.DocumentSourceStore;
import com.lrj.platform.knowledge.ingest.job.IngestionJobStore;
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
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(EvidenceAdminController.class);
    private final LegacyInventory inventory;
    private final java.util.concurrent.Semaphore inspection=new java.util.concurrent.Semaphore(1);
    private final CatalogStore store;
    private final String partition, source;
    private final byte[] token;
    private final Environment env;
    private final DocumentSplitterFactory splitter;
    private final DocumentParsingProperties limits;

    EvidenceAdminController(StringRedisTemplate redis,Environment env,DocumentRegistry documents,
                            DocumentSplitterFactory splitter,DocumentParsingProperties limits,
                            IngestionJobStore jobs,DocumentSourceStore sources) {
        this.env=env;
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
        inventory=new LegacyInventory(partition,store,documents,jobs,sources);
    }

    enum Check { STATUS, INVENTORY }

    /** 管理面仅返回当前分区的脱敏汇总，盘点并发有界。 */
    @PostMapping("/internal/knowledge/generation/inspect")
    ResponseEntity<?> inspect(@RequestHeader(value="X-Evidence-Admin",required=false) String supplied,
                              @RequestBody Check check) {
        var actor=TenantContext.captureRaw();
        if (!trusted(supplied) || !actor.hasScope("v9.generation."+check.name().toLowerCase(Locale.ROOT)))
            return ResponseEntity.status(403).build();
        if (!inspection.tryAcquire()) return ResponseEntity.status(429).build();
        String subject=GenerationSpec.hash(List.of(partition,actor.userId()));
        try {
            Object report=check==Check.STATUS?inventory.status():inventory.inspect();
            LOG.info("generation inspection actor={} action={} result=ok",subject,check);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(report);
        } catch (RuntimeException failure) {
            LOG.warn("generation inspection actor={} action={} result=unavailable",subject,check);
            return ResponseEntity.status(503).build();
        } finally { inspection.release(); }
    }

    record StageRequest(boolean apply, String digest) {}

    /** 停写和历史授权核对由维护窗口负责，服务端批准号与清单必须成对配置。 */
    @PostMapping("/internal/knowledge/generation/bootstrap")
    ResponseEntity<?> stage(@RequestHeader(value="X-Evidence-Admin",required=false) String supplied,
                            @RequestBody StageRequest request) {
        var actor = TenantContext.captureRaw();
        if (!trusted(supplied) || !actor.hasScope("v9.generation.inventory")
                || !actor.hasScope("v9.generation.bootstrap")) return ResponseEntity.status(403).build();
        String subject = GenerationSpec.hash(List.of(partition, actor.userId()));
        if (!inspection.tryAcquire()) return ResponseEntity.status(429).build();
        try {
            String ticket = env.getProperty("app.rag.v9.bootstrap-ticket", "");
            if (request.apply() && (ticket.isBlank() || request.digest() == null
                    || !request.digest().matches("[a-f0-9]{64}")
                    || !request.digest().equals(env.getProperty("app.rag.v9.bootstrap-approved-digest")))) {
                LOG.warn("generation bootstrap actor={} result=unapproved", subject);
                return ResponseEntity.status(403).build();
            }
            var artifacts = new ObjectMapper().readValue(env.getRequiredProperty("app.rag.v9.artifacts"),
                    GenerationSpec.Artifacts.class);
            var registry = new TableTemplateRegistry(store, partition, (p,s,a) -> actor.userId(), Clock.systemUTC());
            var approved = registry.resolve(source, artifacts.templates());
            var service = new LegacyBootstrap(store, inventory, partition,
                    GenerationSpec.from(splitter, limits, artifacts), approved.conditions());
            var plan = request.apply() ? service.stage(request.digest(), ticket, actor.userId()) : service.preview();
            LOG.info("generation bootstrap actor={} digest={} result={}", subject, plan.digest(), plan.state());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(plan);
        } catch (IllegalStateException conflict) {
            LOG.warn("generation bootstrap actor={} result=conflict", subject);
            return ResponseEntity.status(409).build();
        } catch (RuntimeException unavailable) {
            LOG.warn("generation bootstrap actor={} result=unavailable", subject);
            return ResponseEntity.status(503).build();
        } finally { inspection.release(); }
    }

    private boolean trusted(String supplied) {
        var actor=TenantContext.captureRaw();
        return supplied!=null && MessageDigest.isEqual(token,supplied.getBytes(StandardCharsets.UTF_8))
                && actor!=null && partition.equals(actor.tenantId()) && actor.userId()!=null && !actor.userId().isBlank()
                && !"anonymous".equals(actor.userId()) && actor.hasScope("ingest");
    }

    enum Operation { SUBMIT, REVIEW, REVOKE, READ, BOOTSTRAP }
    record Command(Operation operation,int revision,String digest,Definition definition,Decision decision) {}

    /** 每种操作独立授权。审批、撤销均需提供读到的精确摘要。 */
    @PostMapping("/internal/knowledge/evidence/templates")
    ResponseEntity<?> apply(@RequestHeader(value="X-Evidence-Admin",required=false) String supplied,
                            @RequestBody Command request) {
        var actor=TenantContext.captureRaw();
        if (request.operation()==null || request.revision()<1) return ResponseEntity.badRequest().build();
        if (!trusted(supplied) || !actor.hasScope("v9.template."+request.operation().name().toLowerCase(Locale.ROOT)))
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
        check(approved.revision()==request.revision() && artifacts.templates().equals(request.digest()));
        var spec=GenerationSpec.from(splitter,limits,artifacts);
        var route=new GenerationRoute(partition,"G1",1,0,0,GenerationRoute.Gate.OPEN,false,spec);
        String existing=store.read("route");
        if (existing==null) check(inventory.inspect().empty());
        else check(existing.equals(json.writeValueAsString(route)) && store.read("result:bootstrap")!=null);
        var expected=new HashMap<>(approved.conditions());
        expected.put(ManagedAdmission.PENDING,"");
        expected.put(LegacyBootstrap.MARKER,"");
        expected.put("route","");
        return store.commit(new CatalogStore.Change("bootstrap",spec.fingerprint(),expected,
                Map.of("route",json.writeValueAsString(route)),spec.fingerprint()));
    }
}
