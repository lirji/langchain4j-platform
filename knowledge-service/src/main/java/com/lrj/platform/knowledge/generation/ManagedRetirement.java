package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.authz.AuthzMode;
import com.lrj.platform.knowledge.authz.KnowledgeAuthz;
import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.DocumentInfo;
import com.lrj.platform.knowledge.lifecycle.DocumentRegistry;
import com.lrj.platform.security.TenantContext;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import static com.lrj.platform.knowledge.generation.ProjectionCatalog.Document;

/** 受管分区删除。先永久隐藏所有代次，再依次核对注册表、任务和撤权，失败只允许原意图续办。 */
@Component
@ConditionalOnExpression("${app.rag.v9.enabled:false} && ('${app.rag.runtime.role:combined}' == 'ingest-api' || '${app.rag.runtime.role:combined}' == 'combined')")
public final class ManagedRetirement {
    static final String PENDING="retirement:pending";
    private static final ObjectMapper JSON=new ObjectMapper();
    private final CatalogStore store;
    private final ProjectionCatalog catalog;
    private final DocumentRegistry documents;
    private final IngestionJobStore jobs;
    private final KnowledgeAuthz authz;
    private final String partition;
    private final Clock clock;

    @Autowired
    ManagedRetirement(StringRedisTemplate redis, @Value("${app.rag.v9.prefix:v9:}") String prefix,
                      @Value("${app.rag.v9.partition}") String partition, DocumentRegistry documents,
                      IngestionJobStore jobs, KnowledgeAuthz authz) {
        this(new CatalogStore.Redis(redis,prefix,partition),partition,documents,jobs,authz,Clock.systemUTC());
    }

    ManagedRetirement(CatalogStore store,String partition,DocumentRegistry documents,
                      IngestionJobStore jobs,KnowledgeAuthz authz,Clock clock) {
        this.store=store;
        this.catalog=new ProjectionCatalog(store,partition);
        this.partition=partition;
        this.documents=documents;
        this.jobs=jobs;
        this.authz=authz;
        this.clock=clock;
        require(authz.mode()==AuthzMode.ENFORCE && !partition.isBlank()
                && !com.lrj.platform.knowledge.PublicKb.isPublic(partition));
    }

    record Intent(Document tombstone,String actor,Instant uploadedAt,String job,boolean completed) {
        Intent {
            require(tombstone.deleted() && uploadedAt!=null && !job.isBlank());
            GenerationSpec.checkDigest(actor);
        }
        Intent done() { return new Intent(tombstone,actor,uploadedAt,job,true); }
    }

    /** 列表快照已变更，由调用端保留原来的 HTTP 412 契约。 */
    public static final class StaleDocument extends IngestionJobConflictException {
        private StaleDocument() { super("INDEX_RETIREMENT_STALE"); }
    }

    private static void precondition(Long version,Instant uploadedAt,long actual,Instant upload) {
        if (version!=null && version!=actual || uploadedAt!=null && !uploadedAt.equals(upload))
            throw new StaleDocument();
    }

    private static void require(boolean ok) {
        if (!ok) throw new IngestionJobConflictException("INDEX_RETIREMENT_CONFLICT");
    }

    private static String field(String id) {
        return "retirement:"+GenerationSpec.hash(List.of(id));
    }

    /** 聚合未决数与逐文档意图一起写，避免扫描全部历史墓碑。 */
    static void stage(CatalogStore store,Intent intent,Map<String,String> before,Map<String,String> after) {
        ManagedAdmission.guardRetire(store,intent.tombstone.id(),before);
        String count=store.read(PENDING);
        long n=count==null ? 0 : Long.parseLong(count);
        require(n>=0 && !intent.completed);
        String key=field(intent.tombstone.id());
        before.put(key,"");
        before.put(PENDING,Objects.toString(count,""));
        after.put(key,JSON.writeValueAsString(intent));
        after.put(PENDING,Long.toString(Math.incrementExact(n)));
    }

    static void requireSettled(CatalogStore store,Map<String,String> before) {
        String count=store.read(PENDING);
        if (count!=null && !"0".equals(count)) throw new IllegalStateException("INDEX_RETIREMENT_PENDING");
        before.put(PENDING,Objects.toString(count,""));
    }

    /** 调用方从当前上下文提供身份。同步源必须带已登记的版本，列表请求额外核对上传时间。 */
    public boolean retire(String tenant,String id,Long version,Instant uploadedAt) {
        var user=TenantContext.current();
        if (!partition.equals(tenant) || !partition.equals(user.tenantId()) || !user.hasScope("ingest")
                || authz.mode()!=AuthzMode.ENFORCE) return false;
        String actor=GenerationSpec.hash(List.of(partition,user.userId()));
        String raw=store.read(field(id));
        if (raw==null) {
            var info=documents.get(tenant,id).orElse(null);
            if (info==null || !authz.checkDocument(tenant,user.userId(),id,"edit")) return false;
            precondition(version,uploadedAt,info.version(),info.uploadedAt());
            begin(info,actor,user.userId());
            raw=store.read(field(id));
        }
        require(raw!=null);
        var intent=JSON.readValue(raw,Intent.class);
        if (!intent.actor.equals(actor)) return false;
        var tombstone=intent.tombstone;
        precondition(version,uploadedAt,tombstone.version(),intent.uploadedAt);
        require(id.equals(tombstone.id()) && tombstone.equals(new ChangeReplay(store).current(id)));
        if (!intent.completed) finish(intent);
        return true;
    }

    private void begin(DocumentInfo info,String actor,String user) {
        String id=info.docId();
        var doc=new ChangeReplay(store).current(id);
        var job=jobs.findByDocumentVersion(partition,id,info.version()).orElseThrow();
        require(partition.equals(info.tenantId()) && doc.version()==info.version() && !doc.deleted()
                && matches(job,doc) && job.status()==IngestionStatus.READY);
        require(documents.retireIfCurrent(info,ownership->{
            var route=catalog.current();
            require(authz.checkDocument(partition,user,id,"edit"));
            ownership.run();
            var deleted=new Document(id,doc.version(),doc.revision(),Math.incrementExact(route.sequence()),true);
            catalog.retire(route,doc,new Intent(deleted,actor,info.uploadedAt(),job.jobId(),false));
        }));
    }

    private boolean matches(IngestionJob job,Document doc) {
        return partition.equals(job.tenantId()) && doc.id().equals(job.documentId())
                && doc.version()==job.documentVersion() && doc.revision().equals(TemplateIngestion.revisionOf(job));
    }

    /** 已经撤权时不再以原编辑权限为恢复前提。相同调用只能收尾，不能修改版本或恢复可见性。 */
    private void finish(Intent intent) {
        var doc=intent.tombstone;
        var job=jobs.find(partition,intent.job).orElseThrow();
        require(matches(job,doc));
        var visible=documents.get(partition,doc.id());
        if (visible.isPresent()) require(visible.get().uploadedAt().equals(intent.uploadedAt));
        require(documents.retireVersion(partition,doc.id(),doc.version()));
        if (job.status()==IngestionStatus.READY)
            job=jobs.save(IngestionJobStateMachine.beginRetirement(job,clock.instant()),job.revision());
        if (job.status()==IngestionStatus.DELETING) {
            authz.onDocumentDeleted(partition,doc.id());
            job=jobs.save(IngestionJobStateMachine.finishRetirement(job,clock.instant()),job.revision());
        }
        require(job.status()==IngestionStatus.DELETED);
        String count=store.read(PENDING);
        require(count!=null && Long.parseLong(count)>0);
        String key=field(doc.id());
        String op=GenerationSpec.hash(List.of("retirement-done/1",partition,JSON.writeValueAsString(intent)));
        store.commit(new CatalogStore.Change(op,op,Map.of("route",JSON.writeValueAsString(catalog.current()),
                key,JSON.writeValueAsString(intent),"doc:"+doc.id(),JSON.writeValueAsString(doc),PENDING,count),
                Map.of(key,JSON.writeValueAsString(intent.done()),PENDING,Long.toString(Long.parseLong(count)-1)),op));
    }
}
