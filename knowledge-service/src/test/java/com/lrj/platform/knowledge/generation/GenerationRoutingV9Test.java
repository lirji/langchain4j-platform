package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.*;
import com.lrj.platform.knowledge.authz.*;
import com.lrj.platform.knowledge.es.EsRagProperties;
import com.lrj.platform.knowledge.hybrid.*;
import com.lrj.platform.knowledge.lifecycle.*;
import com.lrj.platform.knowledge.store.CollectionManager;
import com.lrj.platform.security.TenantContext;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GenerationRoutingV9Test {
    private static final String H="1".repeat(64);
    private final GenerationSpec spec=new GenerationSpec(Map.of("mode","recursive"),H,H,H,
            new GenerationSpec.Space("hash",H,H,H,"q","d",64,true,"cosine"));
    private final CatalogStore store=new CatalogStore.Memory();
    private final ProjectionCatalog catalog=new ProjectionCatalog(store,"A");
    private final CollectionManager manager=mock(CollectionManager.class);
    private final KnowledgeAuthz authz=mock(KnowledgeAuthz.class);
    private final EsRagProperties props=new EsRagProperties();
    private final InMemoryEmbeddingStore<TextSegment> vectors=new InMemoryEmbeddingStore<>();
    private final GenerationStores.Binding binding=new GenerationStores.Binding("G1",spec.fingerprint(),
            spec.space().id(),64,"col","idx");

    @BeforeEach void setup() {
        props.setEnabled(true);
        props.setQueryEnabled(false);
        when(manager.existingDimension("col")).thenReturn(OptionalInt.of(64));
        when(manager.buildStore("col")).thenReturn(vectors);
        when(authz.mode()).thenReturn(AuthzMode.ENFORCE);
        when(authz.enabled()).thenReturn(true);
        catalog.initialize(new GenerationRoute("A","G1",1,0,0,GenerationRoute.Gate.OPEN,false,spec),"init",H);
        TenantContext.set(new TenantContext.Tenant("A","u",Set.of("chat")));
    }
    @AfterEach void clear() { TenantContext.clear(); }

    @Test void noAliasingWrongPartitionOrOldFence() {
        var alias=new GenerationStores.Binding("G2",spec.fingerprint(),spec.space().id(),64,"col","other");
        assertThrows(IllegalStateException.class,()->new GenerationStores(store,"A",manager,props,authz,1,binding,alias));
        try(var router=new GenerationStores(store,"A",manager,props,authz,1,binding)) {
            var view=router.capture("A");
            assertThrows(SecurityException.class,()->router.capture("B"));
            assertThrows(IllegalStateException.class,()->router.resolve(view,63));
            assertThrows(IllegalStateException.class,()->router.resolve(
                    new GenerationRoute.ReadView("A","G2",2,0,spec.fingerprint(),spec.space().id()),64));
            assertThrows(IllegalStateException.class,()->router.resolve(
                    new GenerationRoute.ReadView("A","G1",1,0,H,spec.space().id()),64));
            suspendAndResume();
            assertThrows(GenerationStores.StaleView.class,()->router.verify(view));
            assertEquals(1,router.capture("A").readFence());
        }
    }

    @Test void stoppedRouteCannotReopenWithOldApproval() {
        var active=catalog.current();
        var stopped=active.transition(GenerationRoute.Gate.SUSPENDED);
        catalog.move(active,stopped,"stop",H);
        var proof=new ProjectionCatalog.ReadApproval(stopped,"reviewer",H,store.nowMillis()+60000);
        assertThrows(IllegalStateException.class,()->catalog.move(stopped,stopped.resumeRead(),"open",H));
        assertThrows(IllegalStateException.class,()->catalog.resume(proof,"reviewer","self",p->true));
        assertThrows(IllegalStateException.class,()->catalog.resume(proof,"operator","denied",p->false));
        String result=catalog.resume(proof,"operator","approved",p->true);
        var again=catalog.current().transition(GenerationRoute.Gate.SUSPENDED);
        catalog.move(catalog.current(),again,"stop2",H);
        assertThrows(IllegalStateException.class,()->catalog.resume(proof,"operator","stale",p->true));
        assertEquals(result,catalog.resume(proof,"operator","approved",p->false));
        assertEquals(again,catalog.current());
    }

    private void suspendAndResume() {
        var route=catalog.current();
        var paused=route.transition(GenerationRoute.Gate.SUSPENDED);
        catalog.move(route,paused,"pause",H);
        catalog.resume(new ProjectionCatalog.ReadApproval(paused,"reviewer",H,System.currentTimeMillis()+60000),
                "operator","resume",approval->true);
    }

    @Test void batchIsBoundedDeduplicatedAndRejectsWrongArtifact() {
        var sizes=new ArrayList<Integer>();
        var counted=new CatalogStore() {
            public String read(String key) { return store.read(key); }
            public String commit(Change change) { return store.commit(change); }
            public List<String> readAll(List<String> fields) {
                sizes.add(fields.size());
                return store.readAll(fields);
            }
        };
        var hits=new ArrayList<KnowledgeQueryService.Hit>();
        for (int i=0;i<65;i++) {
            String id="d"+i;
            var doc=new ProjectionCatalog.Document(id,1,"r"+id,i+1,false);
            var item=new ProjectionCatalog.Projection("A","G1",spec.fingerprint(),id,1,doc.revision(),H,1,1);
            catalog.publish(catalog.current(),null,doc,item,id,H);
            hits.add(new KnowledgeQueryService.Hit(id,1d,id,id,null,"0","1","text","vector",false,Map.of("v9_artifact",H)));
        }
        hits.add(new KnowledgeQueryService.Hit("bad",1d,"d64","d64",null,"1","1","old","es",false,Map.of("v9_artifact","old")));
        try(var router=new GenerationStores(counted,"A",manager,props,authz,1,binding)) {
            assertEquals(hits.subList(0,65),router.published(router.capture("A"),hits));
            assertEquals(List.of(129,3),sizes);
            sizes.clear();
            var raw=hits.stream().map(h->new com.lrj.platform.knowledge.search.RetrievalHit(h.id(),h.id(),
                    h.score(),h.docId(),h.displayName(),h.category(),h.index(),h.version(),h.text(),h.source(),
                    h.shared(),h.sourceMetadata())).toList();
            var groups=router.publishedSources(router.capture("A"),List.of(raw,List.of(raw.getLast())));
            assertEquals(List.of(raw.subList(0,65),List.of()),groups);
            assertEquals(List.of(129,3),sizes);
        }
    }

    @Test void linkedRecallPinsBothHopsAndRechecksAnchor() {
        var model=new KnowledgeEmbeddingConfig.HashEmbeddingModel();
        var docs=new InMemoryDocumentRegistry();
        for (String id:List.of("first","second")) {
            var doc=new ProjectionCatalog.Document(id,1,"r"+id,catalog.current().sequence()+1,false);
            var projection=new ProjectionCatalog.Projection("A","G1",spec.fingerprint(),id,1,doc.revision(),H,1,1);
            catalog.publish(catalog.current(),null,doc,projection,id,H);
            docs.put(new DocumentInfo(id,"A","a","text/plain",1,1,1,Instant.now(),null));
            var segment=TextSegment.from(id.equals("first")?"manual [[ref:second]]":"manual policy",
                    new Metadata().put("tenantId","A").put("docId",id).put("index","0").put("version","1")
                            .put("v9_artifact",H));
            vectors.add(model.embed(segment).content(),segment);
        }
        var scope=List.of("first","second");
        try(var router=new GenerationStores(store,"A",manager,props,authz,1,binding);
            var service=new KnowledgeQueryService(new InMemoryEmbeddingStore<>(),model,
                    new KeywordSearchService(new DocumentMirror(),new SimpleKeywordTokenizer()),5,0,false,5)) {
            service.setGenerationStores(router);
            service.setDocumentRegistry(docs);
            service.setKnowledgeAuthz(authz);
            when(authz.filterReadable(eq("A"),eq("u"),anySet())).thenAnswer(call->call.getArgument(2));
            when(authz.checkDocument("A","u","first","view")).thenReturn(true,false);
            assertEquals(2,service.linked("manual",2,0d,null,scope,"first").hits().size());
            assertTrue(service.linked("manual",2,0d,null,scope,"first").hits().isEmpty());
            when(authz.filterReadable("A","u",Set.of("second"))).thenAnswer(call->{
                suspendAndResume();
                return Set.of("second");
            });
            assertThrows(GenerationStores.StaleView.class,()->service.linked("manual",2,0d,null,scope,"first"));
        }
    }
}
