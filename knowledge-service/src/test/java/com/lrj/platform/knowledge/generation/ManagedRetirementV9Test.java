package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.authz.*;
import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.*;
import com.lrj.platform.security.TenantContext;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import static com.lrj.platform.knowledge.generation.GenerationRoute.Gate.*;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证跨存储的两个故障窗口。任何一次逻辑删除只产生一条增量。 */
class ManagedRetirementV9Test {
    private static final String H="1".repeat(64);
    private final GenerationSpec spec=new GenerationSpec(Map.of("limit","512"),H,H,H,
            new GenerationSpec.Space("local",H,H,H,"q","d",16,true,"cosine"));
    private final CatalogStore store=spy(new CatalogStore.Memory());
    private final ProjectionCatalog catalog=new ProjectionCatalog(store,"A");
    private final InMemoryDocumentRegistry docs=new InMemoryDocumentRegistry();
    private final InMemoryIngestionJobStore jobs=new InMemoryIngestionJobStore();
    private final KnowledgeAuthz auth=mock(KnowledgeAuthz.class);
    private final Instant now=Instant.now();
    private final DocumentInfo info=new DocumentInfo("doc","A","notice","text/plain",1,1,1,now,null);
    private ManagedRetirement service;

    @BeforeEach void setup() {
        TenantContext.set(new TenantContext.Tenant("A","editor",Set.of("ingest")));
        when(auth.mode()).thenReturn(AuthzMode.ENFORCE);
        when(auth.checkDocument("A","editor","doc","edit")).thenReturn(true);
        service=new ManagedRetirement(store,"A",docs,jobs,auth,Clock.systemUTC());
        var job=IngestionJob.received("job","intent","A","editor",Set.of("ingest"),"team","trace",
                "doc","notice",null,1,true,new DocumentSourceRef("test","A/doc","sha256:"+H,"text/plain",1),
                Set.of(IngestionSink.REGISTRY),now);
        var running=IngestionJobStateMachine.beginSink(IngestionJobStateMachine.start(job,now),IngestionSink.REGISTRY,now);
        jobs.createOrGet(IngestionJobStateMachine.sinkSucceeded(running,IngestionSink.REGISTRY,now));
        docs.put(info);
        var route=new GenerationRoute("A","G0",7,0,0,OPEN,false,spec);
        catalog.initialize(route,"init",H);
        String revision=TemplateIngestion.revisionOf(job);
        catalog.publish(route,null,new Document("doc",1,revision,1,false),
                new Projection("A","G0",spec.fingerprint(),"doc",1,revision,"work",1,1),"publish",H);
    }

    @AfterEach void clear() { TenantContext.clear(); }

    private IngestionJob upload(String request,String doc,long version) {
        return IngestionJob.received("next",request,"A","editor",Set.of("ingest"),"team","trace",
                doc,"notice",null,version,version==1,new DocumentSourceRef("test","A/doc","sha256:"+H,"text/plain",1),
                Set.of(IngestionSink.REGISTRY),now);
    }

    @Test void combinedControllerRequiresCompleteVersionAndDoesNotTouchLegacyIndex() {
        var vectors=mock(com.lrj.platform.knowledge.store.EmbeddingStoreRouter.class);
        var facade=new DocumentService(vectors,mock(dev.langchain4j.model.embedding.EmbeddingModel.class),
                new com.lrj.platform.knowledge.DocumentMirror(),
                mock(com.lrj.platform.knowledge.DocumentSplitterFactory.class),docs,
                mock(com.lrj.platform.audit.AuditLogger.class),null);
        facade.setManagedRetirement(service);
        var controller=new com.lrj.platform.knowledge.controller.DocumentController(facade,null,null);
        var malformed=assertThrows(org.springframework.web.server.ResponseStatusException.class,
                ()->controller.delete("doc","tenant",1,null));
        assertEquals(400,malformed.getStatusCode().value());
        var stale=assertThrows(org.springframework.web.server.ResponseStatusException.class,
                ()->controller.delete("doc","tenant",1,now.minusSeconds(1)));
        assertEquals(412,stale.getStatusCode().value());
        assertEquals(1,catalog.current().sequence());
        var result=controller.delete("doc","tenant",1,now);
        assertEquals(200,result.getStatusCode().value());
        assertEquals(Map.of("docId","doc","deleted",true),result.getBody());
        assertEquals(200,controller.delete("doc","tenant",1,now).getStatusCode().value());
        assertEquals(2,catalog.current().sequence());
        assertNull(catalog.visible(catalog.current().view(),"doc"));
        assertFalse(facade.delete("doc",true,1,now));
        verifyNoInteractions(vectors);
        verify(auth,times(1)).onDocumentDeleted("A","doc");
    }

    @Test void concurrentVersionBlocksRetirementAndDuplicateReservation() {
        var admission=new ManagedAdmission(store,"A");
        admission.reserve(upload("v2","doc",2));
        admission.reserve(upload("v2","doc",2));
        assertThrows(IngestionJobConflictException.class,()->admission.reserve(upload("v2-copy","doc",2)));
        assertThrows(IngestionJobConflictException.class,()->service.retire("A","doc",1L,now));
        assertEquals("1",store.read(ManagedAdmission.PENDING));
        assertEquals(1,catalog.current().sequence());
        assertEquals(info,docs.get("A","doc").orElseThrow());
    }

    @Test void otherDocumentDoesNotBlockAndDeletedIdCannotBeResurrected() {
        var admission=new ManagedAdmission(store,"A");
        admission.reserve(upload("unrelated","other",1));
        assertTrue(service.retire("A","doc",1L,now));
        assertThrows(IngestionJobConflictException.class,()->admission.reserve(upload("late","doc",2)));
        assertThrows(IngestionJobConflictException.class,()->admission.reserve(upload("new","doc",1)));
        assertEquals("1",store.read(ManagedAdmission.PENDING));
        assertEquals("0",store.read(ManagedRetirement.PENDING));
    }

    @Test void deniedAndStaleRequestsCannotRetire() {
        assertFalse(service.retire("B","doc",1L,now));
        assertThrows(ManagedRetirement.StaleDocument.class,()->service.retire("A","doc",2L,now));
        assertThrows(IngestionJobConflictException.class,()->service.retire("A","doc",1L,now.minusMillis(1)));
        when(auth.checkDocument("A","editor","doc","edit")).thenReturn(false);
        assertFalse(service.retire("A","doc",1L,now));
        assertEquals(1,catalog.current().sequence());
        assertEquals(info,docs.get("A","doc").orElseThrow());
        verify(auth,never()).onDocumentDeleted(anyString(),anyString());
    }

    @Test void lostCatalogReplyIsRecoveredWithoutSecondEvent() {
        doAnswer(call->{
            call.callRealMethod();
            throw new IllegalStateException("lost reply");
        }).doCallRealMethod().when(store).commit(any());
        assertThrows(IllegalStateException.class,()->service.retire("A","doc",1L,now));
        assertNull(catalog.visible(catalog.current().view(),"doc"));
        assertEquals("1",store.read(ManagedRetirement.PENDING));
        assertTrue(docs.get("A","doc").isPresent());
        assertTrue(service.retire("A","doc",1L,now));
        assertTrue(service.retire("A","doc",1L,now));
        assertEquals(2,catalog.current().sequence());
        assertEquals("0",store.read(ManagedRetirement.PENDING));
        assertTrue(docs.get("A","doc").isEmpty());
        assertEquals(IngestionStatus.DELETED,jobs.find("A","job").orElseThrow().status());
        assertThrows(IngestionJobConflictException.class,()->new ManagedAdmission(store,"A")
                .reserve(jobs.find("A","job").orElseThrow()));
        verify(auth,times(1)).onDocumentDeleted("A","doc");
    }

    @Test void failedRevocationBlocksSealingAndCannotBeStolen() {
        doThrow(new IllegalStateException("iam")).doNothing().when(auth).onDocumentDeleted("A","doc");
        assertThrows(IllegalStateException.class,()->service.retire("A","doc",1L,now));
        assertTrue(docs.get("A","doc").isEmpty());
        assertEquals(IngestionStatus.DELETING,jobs.find("A","job").orElseThrow().status());
        var active=catalog.current();
        var drain=active.transition(DRAINING);
        var frozen=drain.transition(FROZEN);
        catalog.move(active,drain,"drain",H);
        catalog.move(drain,frozen,"freeze",H);
        var proof=new Seal(frozen,frozen.activate(frozen,2,"G1",spec),2,H,0,store.nowMillis()+60000,catalog.freezeId());
        assertThrows(IllegalStateException.class,()->catalog.seal(proof,"seal",H));
        TenantContext.set(new TenantContext.Tenant("A","other",Set.of("ingest")));
        assertFalse(service.retire("A","doc",1L,now));
        TenantContext.set(new TenantContext.Tenant("A","editor",Set.of("ingest")));
        when(auth.checkDocument("A","editor","doc","edit")).thenReturn(false);
        assertTrue(service.retire("A","doc",1L,now));
        catalog.seal(proof,"seal",H);
        assertEquals(2,catalog.current().sequence());
        assertEquals("0",store.read(ManagedRetirement.PENDING));
    }
}
