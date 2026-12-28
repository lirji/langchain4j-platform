package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.authz.KnowledgeAuthz;
import com.lrj.platform.knowledge.evidence.S3EvidenceObjects;
import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.*;
import dev.langchain4j.model.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.concurrent.TimeUnit;
import static com.lrj.platform.knowledge.generation.GenerationBuildService.require;

/** 默认关闭。专用 worker 按部署声明固定源纪元和唯一目标，由既有入库轮询器每次领取一页。 */
@Component("generationRebuildPage")
@ConditionalOnExpression("${app.rag.v9.rebuild.enabled:false} && ${app.rag.v9.enabled:false} && "
        + "${app.rag.v9.routing:false} && '${app.rag.runtime.role:combined}' == 'ingest-worker'")
final class GenerationRebuildPage implements Runnable {
    private final String partition, run, target, sourceGeneration;
    private final long epoch;
    private final boolean cancel, reverse;
    private final int size;
    private final CatalogStore store;
    private final GenerationBuildService service;
    private final ProjectionWorker worker;
    private final JdbcIngestionJobStore jobs;
    private final IngestionJobProperties limits;
    private final SourceProjector projector;
    private GenerationMetrics metrics;
    private io.micrometer.observation.ObservationRegistry observations=io.micrometer.observation.ObservationRegistry.NOOP;

    /** 只在启用重建的 worker 上注册，实例标签由采集端提供。 */
    @org.springframework.beans.factory.annotation.Autowired
    void observe(io.micrometer.core.instrument.MeterRegistry registry,
                 io.micrometer.observation.ObservationRegistry observations) {
        metrics=new GenerationMetrics(registry,Clock.systemUTC(),reverse);
        this.observations=observations;
    }

    GenerationRebuildPage(StringRedisTemplate redis, IngestionJobStore jobStore, IngestionJobProperties properties,
                          DocumentSourceStore sources, DocumentSplitterFactory splitter, DocumentParsingProperties parsing,
                          DocumentRegistry documents, KnowledgeAuthz authz, IngestionResourceProperties resources,
                          EmbeddingModel model, GenerationStores stores, @Qualifier("documentSourceS3Client") S3Client client,
                          Environment env) {
        limits = properties;
        jobs = (JdbcIngestionJobStore) jobStore;
        String prefix = "app.rag.v9.";
        partition = env.getRequiredProperty(prefix+"partition");
        String source = env.getRequiredProperty(prefix+"source-type");
        store = new CatalogStore.Redis(redis,env.getProperty(prefix+"prefix","v9:"),partition);
        var artifacts = new ObjectMapper().readValue(env.getRequiredProperty(prefix+"artifacts"),GenerationSpec.Artifacts.class);
        var spec = GenerationSpec.from(splitter,parsing,artifacts);
        String config = prefix+"rebuild.";
        target = env.getRequiredProperty(config+"target");
        run = env.getRequiredProperty(config+"run");
        epoch = env.getRequiredProperty(config+"epoch",Long.class);
        sourceGeneration = env.getRequiredProperty(config+"source");
        size = env.getProperty(config+"page-size",Integer.class,4);
        reverse = env.getProperty(config+"reverse",Boolean.class,false);
        cancel = env.getProperty(config+"cancel",Boolean.class,false);
        require(!target.equals(sourceGeneration) && epoch>0 && run.matches("[A-Za-z0-9_-]{1,64}")
                && size>0 && size<=64 && spec.fingerprint().equals(env.getRequiredProperty(config+"profile")));
        service = new GenerationBuildService(store,partition,target,spec);
        var registry = new TableTemplateRegistry(store,partition,(p,s,action) -> {
            require(partition.equals(p) && source.equals(s) && action==TableTemplateRegistry.Action.PREPARE);
            return "projection-worker";
        },Clock.systemUTC());
        projector = new SourceProjector(jobs,sources,documents,authz,registry,source,artifacts,splitter,
                parsing,resources,model,stores,S3EvidenceObjects.writer(client,env.getRequiredProperty(prefix+"bucket")));
        worker = new ProjectionWorker(service,projector);
    }

    /** 先持久化意图，真正执行时再领取共享额度。数据库额度期限 180 秒，目录写资格最多 120 秒。 */
    @Override public void run() {
        var span=io.micrometer.observation.Observation.start("knowledge.generation.poll",observations);
        long start=System.nanoTime();
        var outcome=GenerationMetrics.Outcome.FAILED;
        try (var ignored=span.openScope()) {
            outcome=execute();
        } finally {
            span.lowCardinalityKeyValue("outcome",outcome.name());
            span.stop();
            if (metrics!=null) metrics.record(outcome,System.nanoTime()-start);
        }
    }

    private GenerationMetrics.Outcome execute() {
        var active = new ProjectionCatalog(store,partition).current();
        String seal = store.read("seal:"+target);
        if (!sourceGeneration.equals(active.generation()) || epoch!=active.epoch()) {
            if (metrics!=null) metrics.clear();
            return GenerationMetrics.Outcome.IDLE;
        }
        if (active.blocked() || seal!=null && !"consumed".equals(seal)) {
            if (metrics!=null) metrics.paused(pending());
            return GenerationMetrics.Outcome.IDLE;
        }
        // 退役目标只能由显式反向配置处理，避免旧正向部署接管或取消回放。
        require(reverse == (store.read("retired:"+target)!=null));
        if (cancel) {
            service.cancel(run);
            if (metrics!=null) metrics.clear();
            return GenerationMetrics.Outcome.CANCELLED;
        }
        if (reverse || store.read(GenerationBuildService.field(target))==null) {
            var sourceView = projector.stores().capture(partition);
            require(sourceView.generation().equals(sourceGeneration) && sourceView.epoch()==epoch);
            var space = projector.artifacts().space();
            projector.stores().buildTarget(new GenerationRoute.ReadView(partition,target,Math.incrementExact(epoch),
                    active.readFence(),GenerationSpec.from(projector.splitter(),projector.limits(),projector.artifacts()).fingerprint(),
                    space.id()),space.dimension());
            projector.conditions();
            if (reverse) service.reverse(run,sourceGeneration,epoch);
            else service.create(run,sourceGeneration,epoch);
        }
        var state = service.status();
        require(state.run().equals(run));
        sample(state);
        if (state.phase()==GenerationBuildService.Phase.CANCELLED)
            return GenerationMetrics.Outcome.CANCELLED;
        if (state.until()>store.nowMillis() || state.phase()==GenerationBuildService.Phase.REPLAY
                && state.applied()==active.sequence()) return GenerationMetrics.Outcome.IDLE;
        long start = System.nanoTime();
        var lease = jobs.acquireBuild(partition,limits);
        if (lease.isEmpty()) return GenerationMetrics.Outcome.WAITING;
        String token=lease.get();
        try {
            if (System.nanoTime()-start >= TimeUnit.SECONDS.toNanos(20)) return GenerationMetrics.Outcome.WAITING;
            sample(worker.page(token,120000,size));
            return state.phase()==GenerationBuildService.Phase.SCAN ?
                    GenerationMetrics.Outcome.BUILT : GenerationMetrics.Outcome.REPLAYED;
        } finally { jobs.releaseBuild(token); }
    }

    private void sample(GenerationBuildService.Job job) {
        if (metrics!=null) metrics.sample(job,service.route(job).sequence(),pending());
    }

    private long pending() {
        return Math.addExact(pending(ManagedAdmission.PENDING),pending(ManagedRetirement.PENDING));
    }

    private long pending(String field) {
        long n=Long.parseLong(java.util.Objects.toString(store.read(field),"0"));
        require(n>=0);
        return n;
    }
}
