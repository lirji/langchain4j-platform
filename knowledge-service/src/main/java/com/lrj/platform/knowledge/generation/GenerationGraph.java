package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.PublicKb;
import com.lrj.platform.knowledge.authz.*;
import com.lrj.platform.knowledge.evidence.EvidenceArchive;
import com.lrj.platform.knowledge.graph.RuleBasedGraphExtractor;
import com.lrj.platform.knowledge.graph.mapper.*;
import com.lrj.platform.knowledge.lifecycle.DocumentRegistry;
import com.lrj.platform.protocol.knowledge.SentenceEvidence;
import com.lrj.platform.security.RequestDeadlineContext;
import com.lrj.platform.security.TenantContext;
import java.io.IOException;
import java.text.Normalizer;
import java.util.*;
import tools.jackson.databind.ObjectMapper;
import static com.lrj.platform.knowledge.generation.GenerationRoute.ReadView;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;

/** 隔离图谱验收。图只帮助定位已发布的原句，不允许将推断出的关系直接充当证据。 */
final class GenerationGraph {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final int MAX_CHUNKS=64, MAX_SOURCE_EDGES=64, MAX_EDGES=1024;
    private final CatalogStore store;
    private final ProjectionCatalog catalog;
    private final GraphStoreMapper mapper;
    private final KnowledgeAuthz auth;
    private final DocumentRegistry documents;
    private final EvidenceArchive.Reader reader;
    private final VerifiedEvidenceQuery evidence;
    private final RuleBasedGraphExtractor extractor=new RuleBasedGraphExtractor();
    private final String tenant;

    GenerationGraph(CatalogStore store,String tenant,GraphStoreMapper mapper,KnowledgeAuthz auth,DocumentRegistry documents,
                    EvidenceArchive.Reader reader,EvidenceReceipts receipts) {
        require(!tenant.isBlank() && !PublicKb.isPublic(tenant) && tenant.length()<=128);
        this.store=store;
        this.tenant=tenant;
        this.catalog=new ProjectionCatalog(store,tenant);
        this.mapper=mapper;
        this.auth=auth;
        this.documents=documents;
        this.reader=reader;
        this.evidence=new VerifiedEvidenceQuery(catalog,auth,reader,receipts,this::committed);
    }

    record Chunk(String document,int index) {
        Chunk { require(!document.isBlank() && document.length()<=256 && index>=0 && index<100000); }
    }
    private record Source(Projection projection,int index,String key) {
        String field() { return "graph:"+key; }
        VerifiedEvidenceQuery.Hit hit() { return new VerifiedEvidenceQuery.Hit(projection.identity(),index); }
    }

    private static void require(boolean ok) {
        if (!ok) throw new IllegalStateException("INDEX_GRAPH_INVALID");
    }

    private boolean committed(EvidenceArchive.Identity id) {
        return tenant.equals(id.partition()) && documents.get(tenant,id.document()).filter(info ->
                tenant.equals(info.tenantId()) && id.document().equals(info.docId()) && !info.deleted()
                && id.version()==info.version()).isPresent();
    }

    private void guard(TenantContext.Tenant actor,ReadView view,boolean write) {
        RequestDeadlineContext.requireActive();
        if (actor==null || !actor.equals(TenantContext.captureRaw()) || !tenant.equals(actor.tenantId())
                || actor.userId().isBlank() || "anonymous".equals(actor.userId()) || auth.mode()!=AuthzMode.ENFORCE
                || !actor.hasScope(write ? "ingest":"chat") || !actor.hasScope(write ? "v9.graph.project":"v9.graph.read"))
            throw new GenerationStores.Denied();
        if (!view.equals(catalog.current().view())) throw new GenerationStores.StaleView();
    }

    private void authorize(TenantContext.Tenant actor,ReadView view,Collection<Source> sources,boolean write) {
        guard(actor,view,write);
        var checked=new HashSet<String>();
        for (var source:sources) {
            var projection=source.projection;
            if (!checked.add(projection.document())) continue;
            if (!committed(projection.identity()) || !projection.equals(catalog.visible(view,projection.document()))
                    || !auth.checkDocument(tenant,actor.userId(),projection.document(),write?"edit":"view"))
                throw new GenerationStores.Denied();
        }
        guard(actor,view,write);
    }

    private Source source(ReadView view,Chunk chunk) {
        var projection=catalog.visible(view,chunk.document());
        if (projection==null || projection.evidenceRoot()==null) throw new GenerationStores.Denied();
        String value=GenerationSpec.hash(List.of("graph-source/1",JSON.writeValueAsString(projection),
                Integer.toString(chunk.index())));
        return new Source(projection,chunk.index(),value);
    }

    private static String key(ReadView view,String raw) {
        String value=Normalizer.normalize(raw,Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
        require(!value.isBlank() && value.length()<=512);
        return GenerationSpec.hash(List.of("graph-term/1",view.partition(),view.generation(),view.profile(),value));
    }

    private static String manifest(Source source,List<GraphEdgeRow> rows) {
        require(rows.size()<=MAX_SOURCE_EDGES);
        var ids=new TreeSet<String>();
        for (var edge:rows) {
            String expected=GenerationSpec.hash(List.of("graph-edge/1",source.key,edge.subjectKey(),edge.relationKey(),edge.objectKey()));
            require(source.key.equals(edge.sourceKey()) && expected.equals(edge.edgeId()) && ids.add(expected));
        }
        return GenerationSpec.hash(List.of("graph-set/1",source.key,JSON.writeValueAsString(ids)));
    }

    /** 从带原件身份的证据读取，不接收调用者传入的实体或自由文本。SQL 写完且逐边回读通过才登记。 */
    void project(Chunk chunk) throws IOException {
        var actor=TenantContext.captureRaw();
        var active=catalog.current();
        var view=active.view();
        guard(actor,view,true);
        require(active.gate()==GenerationRoute.Gate.OPEN);
        var source=source(view,chunk);
        var fixed=List.of(source);
        authorize(actor,view,fixed,true);
        var selected=catalog.evidence(view,source.projection.identity(),List.of(chunk.index()),reader,id->{
            authorize(actor,view,fixed,true);
            return true;
        },16384,128);
        require(!selected.partial() && !selected.groups().isEmpty());
        var parsed=new TreeMap<String,GraphEdgeRow>();
        for (var group:selected.groups()) for (var entry:group.entries()) {
            for (var fact:extractor.extract(entry.text()).triples()) {
                String from=key(view,fact.subject()), relation=key(view,fact.relation()), to=key(view,fact.object());
                String edge=GenerationSpec.hash(List.of("graph-edge/1",source.key,from,relation,to));
                parsed.put(edge,new GraphEdgeRow(edge,source.key,from,relation,to));
                require(parsed.size()<=MAX_SOURCE_EDGES);
            }
        }
        String digest=manifest(source,List.copyOf(parsed.values()));
        authorize(actor,view,fixed,true);
        if (!parsed.isEmpty()) mapper.addGenerationEdges(tenant,view.generation(),view.profile(),List.copyOf(parsed.values()));
        var rows=mapper.generationEdges(tenant,view.generation(),view.profile(),List.of(source.key),MAX_SOURCE_EDGES+1);
        require(digest.equals(manifest(source,rows)));
        authorize(actor,view,fixed,true);
        var proof=Map.of("route",JSON.writeValueAsString(active),projection(view.generation(),chunk.document()),
                JSON.writeValueAsString(source.projection),source.field(),"");
        store.commit(new CatalogStore.Change(digest,digest,proof,Map.of(source.field(),digest),digest));
        require(digest.equals(store.read(source.field())));
        authorize(actor,view,fixed,true);
    }

    /** 仅加载已授权的小范围子图，先复核完整登记，随后每一跳重新检查整个路径。 */
    SentenceEvidence query(List<Chunk> scope,Set<String> seeds,int hops) throws IOException {
        var actor=TenantContext.captureRaw();
        var view=catalog.current().view();
        guard(actor,view,false);
        scope=List.copyOf(scope);
        seeds=Set.copyOf(seeds);
        require(hops>=1 && hops<=3 && !scope.isEmpty() && scope.size()<=MAX_CHUNKS && !seeds.isEmpty() && seeds.size()<=32);
        var sources=new LinkedHashMap<String,Source>();
        for (var chunk:scope) {
            var source=source(view,chunk);
            require(sources.put(source.key,source)==null);
        }
        var fixed=List.copyOf(sources.values());
        authorize(actor,view,fixed,false);
        var rows=mapper.generationEdges(tenant,view.generation(),view.profile(),List.copyOf(sources.keySet()),MAX_EDGES+1);
        require(rows.size()<=MAX_EDGES);
        var bySource=new HashMap<String,List<GraphEdgeRow>>();
        for (var row:rows) {
            require(sources.containsKey(row.sourceKey()));
            bySource.computeIfAbsent(row.sourceKey(),ignored->new ArrayList<>()).add(row);
        }
        var fields=fixed.stream().map(Source::field).toList();
        var approved=store.readAll(fields);
        for (int i=0;i<fixed.size();i++) {
            var source=fixed.get(i);
            require(manifest(source,bySource.getOrDefault(source.key,List.of())).equals(approved.get(i)));
        }
        var visited=new HashSet<String>();
        for (var seed:seeds) visited.add(key(view,seed));
        var frontier=Set.copyOf(visited);
        var hits=new LinkedHashSet<VerifiedEvidenceQuery.Hit>();
        for (int depth=0;depth<hops && !frontier.isEmpty();depth++) {
            authorize(actor,view,fixed,false);
            var next=new HashSet<String>();
            for (var edge:rows) {
                if (!frontier.contains(edge.subjectKey()) && !frontier.contains(edge.objectKey())) continue;
                hits.add(sources.get(edge.sourceKey()).hit());
                if (visited.add(edge.subjectKey())) next.add(edge.subjectKey());
                if (visited.add(edge.objectKey())) next.add(edge.objectKey());
            }
            frontier=next;
        }
        authorize(actor,view,fixed,false);
        var selected=evidence.select(view,List.copyOf(hits),()->guard(actor,view,false));
        require(!selected.partial() && approved.equals(store.readAll(fields)));
        authorize(actor,view,fixed,false);
        return selected;
    }
}
