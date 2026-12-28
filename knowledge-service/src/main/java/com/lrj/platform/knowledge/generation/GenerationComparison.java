package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.PublicKb;
import com.lrj.platform.knowledge.authz.*;
import com.lrj.platform.knowledge.search.*;
import com.lrj.platform.knowledge.evidence.EvidenceArchive;
import com.lrj.platform.knowledge.lifecycle.DocumentRegistry;
import com.lrj.platform.security.RequestDeadlineContext;
import com.lrj.platform.security.TenantContext;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.filter.Filter;
import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.*;
import java.util.*;
import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

/** 隔离演练的只读双代对照。仅接受受信编排层固定的私有范围和预计算向量，无用户查询入口。 */
final class GenerationComparison {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(GenerationComparison.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final GenerationBuildService build;
    private final ProjectionCatalog catalog;
    private final GenerationStores stores;
    private final KnowledgeAuthz authz;
    private final DocumentRegistry documents;
    private final EvidenceArchive.Reader reader;
    private final MeterRegistry metrics;
    private final String approval;
    private final Clock clock;

    record Sample(List<Float> vector, String gold, List<EvidenceArchive.Entry> required) {
        Sample {
            vector = List.copyOf(vector);
            required = List.copyOf(required);
            check(!vector.isEmpty() && vector.size()<=16384 && vector.stream().allMatch(Float::isFinite)
                    && vector.stream().anyMatch(v -> v!=0) && !required.isEmpty() && required.size()<=128 && new HashSet<>(required).size()==required.size());
            for (var entry:required) check(entry.location()!=null && entry.unit()>=0 && entry.from()>=0
                    && entry.to()>entry.from() && entry.to()-entry.from()==entry.text().length() && !entry.text().isBlank());
        }
    }

    record Manifest(String partition, String actor, String run, String source, String target,
                    long epoch, long sequence, String sourceProfile, String targetProfile,
                    Map<String,ProjectionCatalog.Document> scope, List<Sample> samples) {
        Manifest {
            scope = Collections.unmodifiableMap(new TreeMap<>(scope));
            samples = List.copyOf(samples);
            check(!partition.isBlank() && !"public".equals(partition) && !PublicKb.isPublic(partition) && !actor.isBlank() && !source.equals(target) && !scope.isEmpty()
                    && scope.size()<=64 && !samples.isEmpty() && samples.size()<=100 && new HashSet<>(samples).size()==samples.size());
            for (var entry:scope.entrySet()) check(entry.getKey().equals(entry.getValue().id()) && !entry.getValue().deleted());
            for (var sample:samples) check(scope.containsKey(sample.gold()));
        }
        String digest() { return GenerationSpec.hash(List.of("shadow/1",JSON.writeValueAsString(this))); }
    }
    /** 混排另行批准，固定逐样本查询、两侧一致的截断深度及融合参数。回执中不包含查询。 */
    record HybridPlan(Manifest manifest,List<String> queries,FusionStrategy strategy,int rrfK,int depth) {
        HybridPlan {
            queries=List.copyOf(queries);
            check(queries.size()==manifest.samples().size() && queries.stream().allMatch(q -> !q.isBlank() && q.length()<=4096)
                    && strategy!=null && rrfK>0 && rrfK<=1000 && depth>=3 && depth<=64);
        }
        String digest() { return GenerationSpec.hash(List.of("hybrid-shadow/1",JSON.writeValueAsString(this))); }
    }

    record Score(int documentRank, int evidenceRank) {}
    record Summary(double documentRecall3, double evidenceRecall3, double documentMrr, double evidenceMrr) {}
    record Report(String manifest, String receipt, int cases, Summary active, Summary candidate,
                  int regressions, int missing, String productionDecision) {}

    GenerationComparison(GenerationBuildService build, GenerationStores stores, KnowledgeAuthz authz,
                         DocumentRegistry documents, EvidenceArchive.Reader reader, MeterRegistry metrics,
                         String approval, Clock clock) {
        this.build=build;
        this.stores=stores;
        this.authz=authz;
        this.documents=documents;
        this.reader=reader;
        this.metrics=metrics;
        this.approval=approval;
        this.clock=clock;
        this.catalog=new ProjectionCatalog(build.store(),build.partition());
        GenerationSpec.checkDigest(approval);
    }

    private static void check(boolean ok) {
        if (!ok) throw new IllegalStateException("INDEX_SHADOW_INVALID");
    }

    /** 每次对象读取前后重新核对主体、原件版本、活动指针和候选所有权。 */
    private void validate(Manifest plan, GenerationBuildService.Job job, GenerationRoute active, Instant deadline) {
        RequestDeadlineContext.requireActive();
        var caller=TenantContext.captureRaw();
        check(clock.instant().isBefore(deadline) && !Thread.currentThread().isInterrupted()
                && caller!=null && caller.hasScope("v9.generation.shadow") && caller.hasScope("chat")
                && plan.actor.equals(caller.userId()) && plan.partition.equals(caller.tenantId())
                && authz.mode()==AuthzMode.ENFORCE && job.idle() && job.phase()==GenerationBuildService.Phase.REPLAY
                && job.applied()==plan.sequence && job.run().equals(plan.run) && job.target().equals(plan.target)
                && job.profile().equals(plan.targetProfile) && active.equals(build.route(job))
                && plan.source.equals(active.generation()) && plan.epoch==active.epoch()
                && plan.sequence==active.sequence() && plan.sourceProfile.equals(active.spec().fingerprint())
                && job.equals(build.status()));
        for (var doc:plan.scope.values()) {
            check(JSON.writeValueAsString(doc).equals(build.store().read("doc:"+doc.id()))
                    && documents.get(plan.partition,doc.id()).filter(d -> !d.deleted() && d.version()==doc.version()
                    && d.tenantId().equals(plan.partition) && d.docId().equals(doc.id())).isPresent()
                    && authz.checkDocument(plan.partition,plan.actor,doc.id(),"view"));
        }
        check(clock.instant().isBefore(deadline));
    }

    /** 双侧使用同一向量、过滤条件和 topK。结果只用于核验，禁止流入用户回答或记忆。 */
    Report shadow(Manifest plan, Instant deadline) throws IOException {
        return compare(plan,null,deadline);
    }

    Report shadow(HybridPlan hybrid,Instant deadline) throws IOException {
        return compare(hybrid.manifest,hybrid,deadline);
    }

    private Report compare(Manifest plan,HybridPlan hybrid,Instant deadline) throws IOException {
        long start=System.nanoTime();
        String outcome="invalid";
        try {
            check(approval.equals(hybrid==null ? plan.digest() : hybrid.digest()));
            var job=build.status();
            var active=catalog.current();
            var candidate=new GenerationRoute(plan.partition,job.target(),Math.incrementExact(active.epoch()),
                    active.readFence(),active.sequence(),GenerationRoute.Gate.FROZEN,true,build.spec());
            check(active.spec().space().equals(candidate.spec().space()));
            Runnable guard=() -> validate(plan,job,active,deadline);
            guard.run();
            var trace=new ArrayList<String>(List.of("shadow-result/1",approval,JSON.writeValueAsString(job)));
            var left=new ArrayList<Score>();
            var right=new ArrayList<Score>();
            int worse=0, missing=0;
            for (var sample:plan.samples) {
                var query=hybrid==null ? null : hybrid.queries.get(left.size());
                var a=score(plan,sample,active,guard,trace,hybrid,query);
                var b=score(plan,sample,candidate,guard,trace,hybrid,query);
                left.add(a);
                right.add(b);
                if (b.documentRank>a.documentRank || b.evidenceRank>a.evidenceRank) worse++;
                if (b.evidenceRank>3) missing++;
            }
            guard.run();
            trace.add(JSON.writeValueAsString(left));
            trace.add(JSON.writeValueAsString(right));
            String receipt=GenerationSpec.hash(trace);
            outcome=worse>0 ? "regressed" : missing>0 ? "missing" : "compared";
            LOG.info("shadow comparison receipt={} outcome={} cases={}",receipt,outcome,left.size());
            return new Report(approval,receipt,left.size(),summary(left),summary(right),worse,missing,"HOLD");
        } finally {
            metrics.timer("rag.generation.shadow","outcome",outcome)
                    .record(System.nanoTime()-start,java.util.concurrent.TimeUnit.NANOSECONDS);
        }
    }

    private Score score(Manifest plan, Sample sample, GenerationRoute route, Runnable guard, List<String> trace,
                        HybridPlan hybrid,String query) throws IOException {
        guard.run();
        var vector=new float[sample.vector.size()];
        check(vector.length==route.spec().space().dimension());
        for (int i=0;i<vector.length;i++) vector[i]=sample.vector.get(i);
        var view=new GenerationRoute.ReadView(route.partition(),route.generation(),route.epoch(),route.readFence(),
                route.spec().fingerprint(),route.spec().space().id());
        var target=stores.resolve(view,vector.length);
        int depth=hybrid==null ? 3 : hybrid.depth;
        var versions=new TreeMap<String,String>();
        var allowed=new TreeMap<String,ProjectionCatalog.Projection>();
        // 两侧均在 topK 之前固定版本。旧物理片段可能尚在回滚保护期，不能挤掉已发布的片段。
        for (var doc:plan.scope.values()) {
            versions.put(doc.id(),Long.toString(doc.version()));
            var item=catalog.checked(route,doc);
            check(item.evidenceRoot()!=null);
            allowed.put(doc.id(),item);
        }
        var request=EmbeddingSearchRequest.builder().queryEmbedding(Embedding.from(vector)).maxResults(depth).minScore(0d)
                .filter(Filter.and(metadataKey("tenantId").isEqualTo(plan.partition),
                        Filter.and(metadataKey("docId").isIn(List.copyOf(versions.keySet())),
                                metadataKey("v9_artifact").isIn(allowed.values().stream()
                                        .map(ProjectionCatalog.Projection::artifact).distinct().toList())))).build();
        guard.run();
        var matches=target.vectors().search(request).matches();
        guard.run();
        check(matches.size()<=depth);
        trace.add(route.generation());
        var vectors=new ArrayList<RetrievalHit>();
        for (var match:matches) {
            var segment=match.embedded();
            var meta=segment.metadata();
            check(plan.partition.equals(meta.getString("tenantId")));
            vectors.add(new RetrievalHit(match.embeddingId(),Segments.key(segment,match.embeddingId()),match.score(),
                    meta.getString("docId"),meta.getString("displayName"),meta.getString("category"),
                    meta.getString("index"),meta.getString("version"),segment.text(),"vector",false,
                    com.lrj.platform.knowledge.lifecycle.SourceProvenance.retrievalMetadata(meta.toMap())));
        }
        var groups=new ArrayList<List<RetrievalHit>>();
        groups.add(verified(vectors,"vector",allowed,versions,trace));
        if (hybrid!=null) {
            check(target.keyword() instanceof EsKeywordRetrievalSource);
            var keyword=(EsKeywordRetrievalSource)target.keyword();
            var es=keyword.retrieveStrict(new RetrievalRequest(query,List.of(query),plan.partition,null,depth,0d,null,
                    versions.keySet()),versions);
            guard.run();
            check(es.size()<=depth);
            groups.add(verified(es,"es",allowed,versions,trace));
            for (int i=0;i<groups.size();i++) {
                var group=groups.get(i);
                String outcome=group.isEmpty() ? "empty" : group.stream().anyMatch(h->sample.gold.equals(h.docId())) ?
                        "gold" : "other";
                metrics.counter("rag.generation.shadow.source","side",route.generation().equals(plan.source) ?
                        "active":"candidate","source",i==0 ? "vector":"es","outcome",outcome).increment();
            }
        }
        var ranked=new HybridFusionService().fuse(groups,hybrid==null ? FusionStrategy.WEIGHTED_MAX : hybrid.strategy,
                hybrid==null ? 60 : hybrid.rrfK);
        int rank=0, document=4, evidence=4;
        for (var hit:ranked.stream().limit(3).toList()) {
            guard.run();
            rank++;
            var doc=plan.scope.get(hit.docId());
            var item=allowed.get(doc.id());
            check(item.equals(catalog.checked(route,doc)));
            trace.add(GenerationSpec.hash(List.of(JSON.writeValueAsString(item),hit.index(),hit.source())));
            var published=new EvidenceArchive.Published(item.identity(),item.evidenceRoot());
            var selection=EvidenceArchive.read(published,List.of(Integer.parseInt(hit.index())),
                    reader,ignored -> guard.run(),16384,128);
            check(!selection.partial() && !selection.groups().isEmpty());
            if (doc.id().equals(sample.gold)) {
                document=Math.min(document,rank);
                if (selection.groups().stream().anyMatch(g -> g.entries().containsAll(sample.required)))
                    evidence=Math.min(evidence,rank);
            }
        }
        guard.run();
        return new Score(document,evidence);
    }

    /** 同一源若返回重复身份、越界版本或错制品，整次验收无效，不能取最高分掩盖不一致。 */
    private static List<RetrievalHit> verified(List<RetrievalHit> hits,String source,
            Map<String,ProjectionCatalog.Projection> allowed,Map<String,String> versions,List<String> trace) {
        var seen=new HashSet<String>();
        trace.add(source);
        trace.add(Integer.toString(hits.size()));
        for (var hit:hits) {
            check(!hit.shared() && source.equals(hit.source()) && hit.docId()!=null && allowed.containsKey(hit.docId())
                    && versions.get(hit.docId()).equals(hit.version()) && Double.isFinite(hit.score())
                    && hit.index()!=null && hit.index().matches("0|[1-9][0-9]{0,8}")
                    && (hit.docId()+"#v"+hit.version()+"#"+hit.index()).equals(hit.mergeKey())
                    && seen.add(hit.mergeKey()));
            var artifact=allowed.get(hit.docId()).artifact();
            check(artifact.equals(hit.sourceMetadata().get("v9_artifact")));
            trace.add(GenerationSpec.hash(List.of(artifact,hit.mergeKey(),Double.toHexString(hit.score()))));
        }
        return List.copyOf(hits);
    }

    private static Summary summary(List<Score> scores) {
        double docs=0, evidence=0, dr=0, er=0;
        for (var score:scores) {
            if (score.documentRank<=3) { docs++; dr+=1d/score.documentRank; }
            if (score.evidenceRank<=3) { evidence++; er+=1d/score.evidenceRank; }
        }
        int n=scores.size();
        return new Summary(docs/n,evidence/n,dr/n,er/n);
    }
}
