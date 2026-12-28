package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.authz.*;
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
            check(!partition.isBlank() && !"public".equals(partition) && !actor.isBlank() && !source.equals(target) && !scope.isEmpty()
                    && scope.size()<=64 && !samples.isEmpty() && samples.size()<=100 && new HashSet<>(samples).size()==samples.size());
            for (var entry:scope.entrySet()) check(entry.getKey().equals(entry.getValue().id()) && !entry.getValue().deleted());
            for (var sample:samples) check(scope.containsKey(sample.gold()));
        }
        String digest() { return GenerationSpec.hash(List.of("shadow/1",JSON.writeValueAsString(this))); }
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
        long start=System.nanoTime();
        String outcome="invalid";
        try {
            check(approval.equals(plan.digest()));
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
                var a=score(plan,sample,active,guard,trace);
                var b=score(plan,sample,candidate,guard,trace);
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

    private Score score(Manifest plan, Sample sample, GenerationRoute route, Runnable guard, List<String> trace) throws IOException {
        guard.run();
        var vector=new float[sample.vector.size()];
        check(vector.length==route.spec().space().dimension());
        for (int i=0;i<vector.length;i++) vector[i]=sample.vector.get(i);
        var view=new GenerationRoute.ReadView(route.partition(),route.generation(),route.epoch(),route.readFence(),
                route.spec().fingerprint(),route.spec().space().id());
        var target=stores.resolve(view,vector.length);
        var request=EmbeddingSearchRequest.builder().queryEmbedding(Embedding.from(vector)).maxResults(3).minScore(0d)
                .filter(Filter.and(metadataKey("tenantId").isEqualTo(plan.partition),
                        metadataKey("docId").isIn(List.copyOf(plan.scope.keySet())))).build();
        var matches=target.vectors().search(request).matches();
        check(matches.size()<=3);
        trace.add(route.generation());
        trace.add(Integer.toString(matches.size()));
        int rank=0, document=4, evidence=4;
        for (var match:matches) {
            guard.run();
            rank++;
            var meta=match.embedded().metadata();
            var doc=plan.scope.get(meta.getString("docId"));
            check(doc!=null && plan.partition.equals(meta.getString("tenantId"))
                    && Long.toString(doc.version()).equals(meta.getString("version")));
            var item=catalog.checked(route,doc);
            check(item.artifact().equals(meta.getString("v9_artifact")) && item.evidenceRoot()!=null);
            trace.add(GenerationSpec.hash(List.of(JSON.writeValueAsString(item),meta.getString("index"))));
            var published=new EvidenceArchive.Published(item.identity(),item.evidenceRoot());
            var selection=EvidenceArchive.read(published,List.of(Integer.parseInt(meta.getString("index"))),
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
