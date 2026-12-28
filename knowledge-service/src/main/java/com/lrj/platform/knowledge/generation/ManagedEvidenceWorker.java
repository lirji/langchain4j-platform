package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.authz.*;
import com.lrj.platform.knowledge.evidence.*;
import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.*;
import com.lrj.platform.security.TenantContext;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.*;
import java.util.*;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;
import static com.lrj.platform.knowledge.generation.TemplateIngestion.Pin;

/** 专用分区的 v9 准备及发布。快照恢复与首次处理必须使用同一证据根。 */
public final class ManagedEvidenceWorker implements AutoCloseable {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final CatalogStore store;
    private final ProjectionCatalog catalog;
    private final TemplateIngestion ingestion;
    private final IngestionJobStore jobs;
    private final DocumentRegistry documents;
    private final KnowledgeAuthz authz;
    private final EvidenceArchive.Writer writer;
    private final String tenant;
    private final GenerationSpec.Artifacts artifacts;
    private final Clock clock;

    ManagedEvidenceWorker(CatalogStore store,String tenant,String source,GenerationSpec.Artifacts artifacts,
                          IngestionJobStore jobs,DocumentSourceStore sources,DocumentSplitterFactory splitter,
                          DocumentParsingProperties limits,DocumentRegistry documents,KnowledgeAuthz authz,
                          EvidenceArchive.Writer writer,Clock clock) {
        this.store=store;
        this.catalog=new ProjectionCatalog(store,tenant);
        this.tenant=tenant;
        this.artifacts=artifacts;
        this.jobs=jobs;
        this.documents=documents;
        this.authz=authz;
        this.writer=writer;
        this.clock=clock;
        if (authz.mode()!=AuthzMode.ENFORCE) throw new IllegalStateException("EVIDENCE_ACCESS_CONFIG");
        this.ingestion=new TemplateIngestion(store,tenant,(partition,type,action) -> {
            if (!tenant.equals(partition) || !source.equals(type) || action!=TableTemplateRegistry.Action.PREPARE)
                throw new SecurityException("TABLE_ACCESS_DENIED");
            return TenantContext.current().userId();
        },job -> {
            authorize(job);
            return source;
        },jobs,sources,splitter,limits,artifacts);
    }

    private void authorize(IngestionJob job) {
        var user=TenantContext.current();
        if (!tenant.equals(job.tenantId()) || !tenant.equals(user.tenantId()) || !job.userId().equals(user.userId())
                || !user.hasScope("ingest") || authz.mode()!=AuthzMode.ENFORCE
                || !job.newDocument() && !authz.checkDocument(tenant,job.userId(),job.documentId(),"edit"))
            throw new IngestionAuthorizationException("ingestion authority required");
    }

    private IngestionJob lease(IngestionJob job,Runnable checkpoint) {
        checkpoint.run();
        authorize(job);
        var current=jobs.find(tenant,job.jobId()).orElseThrow(ManagedEvidenceWorker::lost);
        var execution=current.execution();
        if (current.status()!=IngestionStatus.PROCESSING || execution.leaseOwner()==null
                || !execution.leaseOwner().equals(job.execution().leaseOwner())
                || !execution.leaseUntil().isAfter(clock.instant()) || current.revision()<job.revision()
                || !current.documentId().equals(job.documentId()) || current.documentVersion()!=job.documentVersion()
                || !current.source().equals(job.source()) || !current.userId().equals(job.userId())) throw lost();
        return current;
    }

    private static IngestionJobConflictException lost() {
        return new IngestionJobConflictException("ingestion lease lost");
    }

    /** 制品身份绑定实际片序和文本。重放相同任务不能把另一份模型输入登记为当前证据。 */
    private static String artifact(Pin pin,List<String> texts) {
        var fields=new ArrayList<>(List.of("projection/1",pin.partition(),pin.job(),pin.input(),pin.generation(),pin.profile()));
        fields.addAll(texts);
        return GenerationSpec.hash(fields);
    }

    /** 使用原始切片做证据和向量输入；生成式上下文不参与严格引用。 */
    public PreparedIngestionDocument prepare(IngestionJob job,IngestionModelWork work,EmbeddingModel model) throws IOException {
        lease(job,work::checkpoint);
        var pin=ingestion.bind(job.jobId());
        ManagedAdmission.require(store,job,catalog.current());
        var plan=ingestion.prepare(pin,work);
        var texts=plan.chunks().stream().map(c -> c.text()).toList();
        var id=artifact(pin,texts);
        var identity=new EvidenceArchive.Identity(tenant,pin.generation(),job.documentId(),job.documentVersion(),
                pin.input(),pin.profile(),id);
        var root=EvidenceArchive.write(identity,plan,writer,work::checkpoint).root();
        var segments=new ArrayList<TextSegment>();
        for (int i=0;i<texts.size();i++) {
            var meta=new Metadata().put("tenantId",tenant).put("docId",job.documentId())
                    .put("version",Long.toString(job.documentVersion())).put("index",Integer.toString(i))
                    .put("displayName",job.displayName()).put("file_name",job.displayName())
                    .put("v9_artifact",id);
            if (job.category()!=null) meta.put("category",job.category());
            segments.add(TextSegment.from(texts.get(i),meta));
        }
        var vectors=work.embed(model,segments,IngestionModelWork.Stage.FINAL_EMBEDDING);
        // 根引用仅存在于快照的首片。模型调用之后才添加，派生存储之前另行剥离。
        segments.getFirst().metadata().put("v9_root",root.hash()).put("v9_size",Integer.toString(root.size()));
        work.validateMetadata(segments);
        if (vectors.stream().anyMatch(v -> v.dimension()!=artifacts.space().dimension()))
            throw new IllegalStateException("INDEX_SPACE_MISMATCH");
        lease(job,work::checkpoint);
        ingestion.conditions(pin);
        var info=new DocumentInfo(job.documentId(),tenant,job.displayName(),job.source().contentType(),
                job.source().size(),segments.size(),Math.toIntExact(job.documentVersion()),clock.instant(),job.category());
        return new PreparedIngestionDocument(info,segments,vectors);
    }

    /** 新代次不能冒领旧快照，写入前先固定原任务所在的物理代次。 */
    public GenerationRoute.ReadView writeView(IngestionJob job,Runnable checkpoint) {
        lease(job,checkpoint);
        var pin=ingestion.bind(job.jobId());
        var view=catalog.current().view();
        if (!pin.generation().equals(view.generation()) || pin.epoch()!=view.epoch()
                || pin.readFence()!=view.readFence() || !pin.profile().equals(view.profile())) throw lost();
        ManagedAdmission.require(store,job,catalog.current());
        return view;
    }

    /** 每个 sink 前复核原始任务，禁止 v8 和 v9 快照相互代用。 */
    public PreparedIngestionDocument derived(IngestionJob job,PreparedIngestionDocument prepared,Runnable checkpoint) {
        lease(job,checkpoint);
        var pin=ingestion.bind(job.jobId());
        var id=artifact(pin,prepared.segments().stream().map(TextSegment::text).toList());
        var output=new ArrayList<TextSegment>();
        for (var segment:prepared.segments()) {
            var meta=segment.metadata().copy();
            if (!id.equals(meta.getString("v9_artifact"))) throw new IllegalStateException("INDEX_ARTIFACT_MISMATCH");
            meta.remove("v9_root");
            meta.remove("v9_size");
            output.add(TextSegment.from(segment.text(),meta));
        }
        return new PreparedIngestionDocument(prepared.info(),output,prepared.embeddings());
    }

    /** 已获新租约的执行者提升栅栏。旧租约即便在网络延迟后恢复，也不能覆盖新栅栏。 */
    private Map<String,String> fence(IngestionJob job,Pin pin,GenerationRoute route,Runnable checkpoint) {
        var current=lease(job,checkpoint);
        String key="worker:"+GenerationSpec.hash(List.of(job.jobId()));
        String old=Objects.toString(store.read(key),"");
        String value=current.revision()+":"+GenerationSpec.hash(List.of(current.execution().leaseOwner()));
        if (!old.equals(value)) {
            if (!old.isEmpty() && Long.parseLong(old.split(":",2)[0])>=current.revision()) throw lost();
            var expected=new HashMap<>(ingestion.conditions(pin));
            expected.put("route",JSON.writeValueAsString(route));
            expected.put(key,old);
            String op=GenerationSpec.hash(List.of("fence",tenant,key,value));
            store.commit(new CatalogStore.Change(op,pin.input(),expected,Map.of(key,value),value,
                    current.execution().leaseUntil().toEpochMilli()));
        }
        var guards=new HashMap<>(ingestion.conditions(pin));
        guards.put(key,value);
        return guards;
    }

    /** 主登记前检查资格，拒绝缺少派生目标或尝试跨版本接管的任务。 */
    public void beforeCommit(IngestionJob job,PreparedIngestionDocument prepared,Runnable checkpoint) {
        var current=lease(job,checkpoint);
        if (!current.requiredSinks().containsAll(Set.of(IngestionSink.VECTOR,IngestionSink.ELASTICSEARCH,IngestionSink.AUTHORIZATION,IngestionSink.REGISTRY))
                || current.sinks().get(IngestionSink.REGISTRY)!=IngestionSinkState.RUNNING
                || current.requiredSinks().stream().anyMatch(s -> s!=IngestionSink.REGISTRY
                && current.sinks().get(s)!=IngestionSinkState.SUCCEEDED)
                || current.preparation()==null || !current.preparation().bound()
                || !current.preparation().equals(job.preparation())
                || !authz.checkDocument(tenant,job.userId(),job.documentId(),"edit"))
            throw new IllegalStateException("INDEX_PUBLICATION_INCOMPLETE");
        var pin=ingestion.bind(job.jobId());
        var route=catalog.current();
        ManagedAdmission.require(store,job,route);
        var previous=store.read("doc:"+job.documentId());
        var prior=previous==null?null:JSON.readValue(previous,Document.class);
        if (route.gate()!=GenerationRoute.Gate.OPEN || (prior==null ? job.documentVersion()!=1 :
                prior.deleted() || Math.incrementExact(prior.version())!=job.documentVersion()))
            throw new IllegalStateException("INDEX_DOCUMENT_CONFLICT");
        var meta=prepared.segments().getFirst().metadata();
        new EvidenceArchive.Ref(meta.getString("v9_root"),Integer.parseInt(meta.getString("v9_size")));
        fence(job,pin,route,checkpoint);
    }

    /** 文档权威登记后才允许逐句可见。断连重放需核对投影和根，不能把同版本误判为成功。 */
    public void publish(IngestionJob job,PreparedIngestionDocument prepared,Runnable checkpoint) {
        lease(job,checkpoint);
        if (documents.get(tenant,job.documentId()).filter(prepared.info()::equals).isEmpty()
                || !authz.checkDocument(tenant,job.userId(),job.documentId(),"edit"))
            throw new IllegalStateException("INDEX_PUBLICATION_INCOMPLETE");
        var pin=ingestion.bind(job.jobId());
        var route=catalog.current();
        var meta=prepared.segments().getFirst().metadata();
        var root=new EvidenceArchive.Ref(meta.getString("v9_root"),Integer.parseInt(meta.getString("v9_size")));
        String artifact=artifact(pin,prepared.segments().stream().map(TextSegment::text).toList());
        if (!artifact.equals(meta.getString("v9_artifact"))) throw new IllegalStateException("INDEX_ARTIFACT_MISMATCH");
        var projection=new Projection(tenant,pin.generation(),pin.profile(),job.documentId(),job.documentVersion(),
                pin.input(),artifact,1,1,root);
        var visible=catalog.visible(route.view(),job.documentId());
        if (projection.equals(visible)) return;
        beforeCommit(job,prepared,checkpoint);
        var guards=fence(job,pin,route,checkpoint);
        String prior=store.read("doc:"+job.documentId());
        var old=prior==null?null:JSON.readValue(prior,Document.class);
        var next=new Document(job.documentId(),job.documentVersion(),pin.input(),Math.incrementExact(route.sequence()),false);
        var live=lease(job,checkpoint);
        String op=GenerationSpec.hash(List.of("publish",tenant,job.jobId(),pin.generation()));
        catalog.publish(route,old,next,projection,op,pin.input(),guards,live.execution().leaseUntil().toEpochMilli(),live);
    }

    /** 关闭隔离解析进程池。 */
    @Override public void close() { ingestion.close(); }
}
