package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.authz.*;
import com.lrj.platform.knowledge.KnowledgeQueryService.Hit;
import com.lrj.platform.knowledge.es.*;
import com.lrj.platform.knowledge.search.*;
import com.lrj.platform.knowledge.store.*;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingStore;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import com.lrj.platform.knowledge.search.RetrievalHit;
import java.util.*;

/** 专用分区的物理索引白名单。每次请求只选一次目标，不从请求或 Redis 拼接物理名称。 */
@Component
@ConditionalOnExpression("${app.rag.v9.enabled:false} && ${app.rag.v9.routing:false} && '${app.rag.runtime.role:combined}' != 'ingest-api'")
public final class GenerationStores implements AutoCloseable {
    /** 已确认请求视图失效，重试必须重新捕获视图。 */
    public static final class StaleView extends IllegalStateException {
        public StaleView() { super("INDEX_VIEW_UNAVAILABLE"); }
    }

    /** 禁止跨分区访问或重排后权限失效。 */
    public static final class Denied extends SecurityException {
        public Denied() { super("INDEX_ACCESS_DENIED"); }
    }

    /** 未装载的物理目标或停读状态不向调用方透露底层地址。 */
    public static final class Unavailable extends IllegalStateException {
        public Unavailable() { super("INDEX_TARGET_MISMATCH"); }
    }

    record Binding(String generation,String profile,String space,int dimension,String collection,String index) {
        Binding {
            GenerationSpec.checkDigest(profile);
            GenerationSpec.checkDigest(space);
            if (!generation.matches("[A-Za-z0-9_-]{1,64}") || dimension<1
                    || !collection.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
                    || !index.matches("[a-z0-9][a-z0-9_-]{0,127}")) throw invalid();
        }
    }

    /** 客户端绑定物理代次，供同一视图的所有并行召回或写批次复用。 */
    public record Target(EmbeddingStore<TextSegment> vectors,RetrievalSource keyword,SegmentIndexer indexer) {}
    private record Slot(Binding binding,Target target,ElasticsearchEsGateway gateway) {}
    private final CatalogStore directory;
    private final boolean strictIndex;
    private final String partition;
    private final ProjectionCatalog catalog;
    private final Map<String,Slot> slots=new HashMap<>();

    @Autowired
    GenerationStores(StringRedisTemplate redis,CollectionManager collections,EsRagProperties properties,
                     KnowledgeAuthz authz,@Value("${app.rag.v9.partition}") String partition,
                     @Value("${app.rag.v9.prefix:v9:}") String prefix,
                     @Value("${app.rag.v9.targets}") String targets,
                     @Value("${app.rag.v9.artifacts}") String artifacts,
                     @Value("${app.rag.ranking.es-weight:1.0}") double weight) {
        this(new CatalogStore.Redis(redis,prefix,partition),partition,collections,properties,authz,weight,
                validateBindings(targets,artifacts));
    }

    private static Binding[] validateBindings(String targets,String artifacts) {
        var json=new ObjectMapper();
        var bindings=json.readValue(targets,Binding[].class);
        var space=json.readValue(artifacts,GenerationSpec.Artifacts.class).space();
        for (var item:bindings)
            if (!space.id().equals(item.space()) || space.dimension()!=item.dimension()) throw invalid();
        return bindings;
    }

    GenerationStores(CatalogStore store,String partition,CollectionManager collections,EsRagProperties properties,
                     KnowledgeAuthz authz,double weight,Binding... bindings) {
        directory=store;
        this.partition=partition;
        strictIndex=properties.isIndexActive() && properties.isFailFast();
        catalog=new ProjectionCatalog(store,partition);
        if (authz.mode()!=AuthzMode.ENFORCE || !properties.isEnabled() || bindings.length==0 || bindings.length>8)
            throw invalid();
        var names=new HashSet<String>();
        var indexes=new HashSet<String>();
        var generations=new HashSet<String>();
        // 当前进程只装载一个向量模型，禁止跨空间重用，包括同维异模型。
        for (var binding:bindings) {
            if (!generations.add(binding.generation()) || !names.add(binding.collection()) || !indexes.add(binding.index())
                    || !bindings[0].space().equals(binding.space()) || bindings[0].dimension()!=binding.dimension())
                throw invalid();
        }
        try {
            for (var binding:bindings) {
                // 只绑定预建集合，不在读请求中隐式建空库。
                if (collections.existingDimension(binding.collection()).orElse(-1)!=binding.dimension()) throw invalid();
                var vectors=Objects.requireNonNull(collections.buildStore(binding.collection()));
                var props=new EsRagProperties();
                BeanUtils.copyProperties(properties,props);
                props.setIndexName(binding.index());
                var gateway=new ElasticsearchEsGateway(props);
                var target=new Target(vectors,new EsKeywordRetrievalSource(gateway,props,weight),
                        new ElasticsearchSegmentIndexer(gateway,props));
                slots.put(binding.generation(),new Slot(binding,target,gateway));
            }
        } catch (RuntimeException failure) {
            close();
            throw failure;
        }
    }

    private static IllegalStateException invalid() { return new Unavailable(); }

    /** 固定租户、纪元和停读栅栏。未注册的代次不允许回退到单库。 */
    public GenerationRoute.ReadView capture(String tenant) {
        if (!partition.equals(tenant)) throw new Denied();
        GenerationRoute route;
        try { route=catalog.current(); }
        catch (IllegalStateException missing) { throw new Unavailable(); }
        if (route.blocked()) throw new Unavailable();
        var view=route.view();
        resolve(view,route.spec().space().dimension());
        return view;
    }

    /** 请求结束和批次提交前核实视图，正切后回到同名旧代也会失效。 */
    public void verify(GenerationRoute.ReadView view) {
        if (!view.equals(capture(view.partition()))) throw new StaleView();
    }

    /** 只有绑定任务的准备规格与当前部署一致时才能取写客户端。 */
    public Target resolve(GenerationRoute.ReadView view,int dimension) {
        var slot=slots.get(view.generation());
        if (slot==null || !partition.equals(view.partition()) || !view.profile().equals(slot.binding.profile())
                || !view.embeddingSpace().equals(slot.binding.space()) || dimension!=slot.binding.dimension()) throw invalid();
        return slot.target;
    }

    /** 首次接管只能绑定无活动指针的专用 G0。登记和发布仍需复查接管快照。 */
    Target initialTarget(GenerationRoute.ReadView view,int dimension) {
        if (!strictIndex || !"G0".equals(view.generation()) || view.epoch()!=1
                || directory.read(LegacyBootstrap.MARKER)==null || directory.read("route")!=null) throw invalid();
        return resolve(view,dimension);
    }

    /** 候选必须写入独立物理目标，全文写入失败不得降级为成功。 */
    Target buildTarget(GenerationRoute.ReadView view,int dimension) {
        if (!strictIndex || catalog.current().generation().equals(view.generation())) throw invalid();
        return resolve(view,dimension);
    }

    /** 在融合计分前批量过滤历史版本和其他制品，避免残留向量占用当前结果的 RRF 名次。 */
    public List<List<RetrievalHit>> publishedSources(GenerationRoute.ReadView view,List<List<RetrievalHit>> groups) {
        var ids=groups.stream().flatMap(List::stream).filter(h->!h.shared() && h.docId()!=null)
                .map(RetrievalHit::docId).distinct().toList();
        var visible=catalog.visibleBatch(view,ids);
        var result=groups.stream().map(group->group.stream().filter(hit->!hit.shared() && hit.docId()!=null
                && matches(visible.get(hit.docId()),hit.version(),hit.sourceMetadata().get("v9_artifact"))).toList()).toList();
        verify(view);
        return result;
    }

    private boolean matches(ProjectionCatalog.Projection item,String version,String artifact) {
        return item!=null && item.artifact().equals(artifact) && Long.toString(item.version()).equals(version);
    }

    /** 查询只接纳目录中同版本同制品的私有命中。 */
    public List<Hit> published(GenerationRoute.ReadView view,List<Hit> hits) {
        var ids=hits.stream().filter(hit->!hit.shared() && hit.docId()!=null)
                .map(Hit::docId).distinct().toList();
        var visible=catalog.visibleBatch(view,ids);
        var accepted=hits.stream().filter(hit->{
            if (hit.shared() || hit.docId()==null) return false;
            return matches(visible.get(hit.docId()),hit.version(),hit.sourceMetadata().get("v9_artifact"));
        }).toList();
        verify(view);
        return accepted;
    }

    /** Qdrant 客户端由 Spring 共用，仅释放本对象创建的 ES 客户端。 */
    @Override public void close() {
        slots.values().forEach(slot->slot.gateway.close());
    }
}
