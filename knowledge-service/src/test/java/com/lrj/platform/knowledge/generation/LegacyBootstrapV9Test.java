package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.*;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LegacyBootstrapV9Test {
    private final String hash = "1".repeat(64);
    private final GenerationSpec spec = new GenerationSpec(Map.of("policy","test"),hash,hash,hash,
            new GenerationSpec.Space("local",hash,hash,hash,"q","d",16,true,"cosine"));
    private final CatalogStore store = spy(new CatalogStore.Memory());
    private final InMemoryDocumentRegistry docs = new InMemoryDocumentRegistry();
    private final IngestionJobStore jobs = mock(IngestionJobStore.class);
    private final DocumentSourceStore sources = mock(DocumentSourceStore.class);
    private final LegacyInventory inventory = new LegacyInventory("A",store,docs,jobs,sources);
    private final List<IngestionJob> tasks = new ArrayList<>();

    LegacyBootstrap service() { return new LegacyBootstrap(store,inventory,"A",spec,Map.of()); }

    IngestionJob add(String id) throws Exception {
        docs.put(new DocumentInfo(id,"A","a","text/plain",1,1,3,Instant.now(),null));
        var job = mock(IngestionJob.class);
        var ref = new DocumentSourceRef("s","A/"+id,
                "sha256:4bf5122f344554c53bde2ebb8cd2b7e3d1600ad631c385a5d7cce23c7785459a","text/plain",1);
        when(job.tenantId()).thenReturn("A");
        when(job.jobId()).thenReturn(id);
        when(job.idempotencyKey()).thenReturn(id);
        when(job.userId()).thenReturn("owner");
        when(job.documentId()).thenReturn(id);
        when(job.documentVersion()).thenReturn(3L);
        when(job.displayName()).thenReturn("a");
        when(job.source()).thenReturn(ref);
        when(job.status()).thenReturn(IngestionStatus.READY);
        when(job.requiredSinks()).thenReturn(Set.of(IngestionSink.REGISTRY,IngestionSink.AUTHORIZATION));
        when(job.sinks()).thenReturn(Map.of(IngestionSink.REGISTRY,IngestionSinkState.SUCCEEDED,
                IngestionSink.AUTHORIZATION,IngestionSinkState.SUCCEEDED));
        when(sources.open("A",ref)).thenAnswer(call -> new ByteArrayInputStream(new byte[]{1}));
        tasks.add(job);
        when(jobs.inventory(eq("A"),anyInt())).thenReturn(tasks);
        return job;
    }

    @Test void resumeAfterLostReplyAndProtectEmptyInitialization() throws Exception {
        for (int i=0; i<21; i++) add("doc"+i);
        var plan = service().preview();
        assertNull(store.read(LegacyBootstrap.MARKER));
        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("lost reply");
        }).doCallRealMethod().when(store).commit(any());
        assertThrows(IllegalStateException.class, () -> service().stage(plan.digest(),"op","owner"));
        assertNotNull(store.read(LegacyBootstrap.MARKER));
        assertThrows(IllegalStateException.class, () -> service().stage(plan.digest(),"op","another"));
        var result = service().stage(plan.digest(),"op","owner");
        assertEquals("STAGED",result.state());
        assertEquals(result, service().stage(plan.digest(),"op","owner"));
        assertEquals(21,result.live());
        var route = new GenerationRoute("A","G1",1,0,0,GenerationRoute.Gate.OPEN,false,spec);
        assertThrows(IllegalStateException.class, () -> new ProjectionCatalog(store,"A").initialize(route,"init",hash));
        assertNull(store.read("route"));
        assertTrue(store.documents().isEmpty());
    }

    @Test void deletionDuringStageBlocksRegistrationAndApprovalReplay() throws Exception {
        var job = add("doc");
        var plan = service().preview();
        doAnswer(call -> {
            var result = call.callRealMethod();
            assertTrue(docs.retireVersion("A","doc",3));
            when(job.status()).thenReturn(IngestionStatus.DELETED);
            return result;
        }).when(store).commit(any());
        assertThrows(IllegalStateException.class, () -> service().stage(plan.digest(),"op","owner"));
        assertThrows(IllegalStateException.class, () -> service().stage(plan.digest(),"op","owner"));
        assertEquals(1,service().preview().tombstones());
        assertNull(store.read("route"));
    }

    @Test void acceptOnlyCurrentLiveG0AndRecheckAfterRetirement() throws Exception {
        var job = add("doc");
        var removed = add("gone");
        assertTrue(docs.retireVersion("A","gone",3));
        when(removed.status()).thenReturn(IngestionStatus.DELETED);
        var plan = service().preview();
        assertEquals(1,plan.tombstones());
        var valid = new ProjectionCatalog.Projection("A","G0",spec.fingerprint(),"doc",3,
                TemplateIngestion.revisionOf(job),hash,3,3);
        var tombstone = new ProjectionCatalog.Projection("A","G0",spec.fingerprint(),"gone",3,
                TemplateIngestion.revisionOf(removed),hash,3,3);
        assertThrows(IllegalStateException.class, () -> service().register(plan.digest(),valid));
        service().stage(plan.digest(),"op","owner");
        assertEquals("BOOTSTRAP",inventory.status().gate());
        assertThrows(IllegalStateException.class, () -> service().register(plan.digest(),tombstone));
        service().register(plan.digest(),valid);
        service().register(plan.digest(),valid);
        assertTrue(docs.retireVersion("A","doc",3));
        when(job.status()).thenReturn(IngestionStatus.DELETED);
        assertThrows(IllegalStateException.class, () -> service().register(plan.digest(),valid));
        assertNull(store.read("route"));
    }

    @Test void rejectMissingAuthorizationPendingWorkOrUnconfirmedDeletion() throws Exception {
        var job = add("doc");
        when(job.sinks()).thenReturn(Map.of());
        assertThrows(IllegalStateException.class, service()::preview);
        when(job.status()).thenReturn(IngestionStatus.PROCESSING);
        assertThrows(IllegalStateException.class, service()::preview);
        docs.retireVersion("A","doc",3);
        tasks.clear();
        assertThrows(IllegalStateException.class, service()::preview);
    }

    @Test void partialPublicationCannotServeAndRequiresIndependentCurrentApproval() throws Exception {
        for (int i=0;i<7;i++) add("doc"+i);
        var gone=add("gone");
        assertTrue(docs.retireVersion("A","gone",3));
        when(gone.status()).thenReturn(IngestionStatus.DELETED);
        var builder=service();
        var plan=builder.preview();
        builder.stage(plan.digest(),"initial","operator");
        builder.build(plan.digest(),(doc,target,guard)->{
            guard.run();
            return new ProjectionCatalog.Projection("A","G0",target.profile(),doc.id(),3,doc.revision(),hash,3,3);
        });
        String manifest=builder.inspect(plan.digest(),p->true);
        long deadline=store.nowMillis()+60000;
        var self=new LegacyBootstrap.Acceptance(plan.digest(),manifest,hash,"operator",deadline);
        var approved=new LegacyBootstrap.Acceptance(plan.digest(),manifest,hash,"review",deadline);
        assertThrows(IllegalStateException.class,()->builder.activate(self,"self",p->true));
        assertThrows(IllegalStateException.class,()->builder.activate(approved,"reject",p->false));
        doAnswer(call->{
            call.callRealMethod();
            throw new IllegalStateException("lost page");
        }).doCallRealMethod().when(store).commit(any());
        assertThrows(IllegalStateException.class,()->builder.activate(approved,"activate",p->true));
        assertEquals(5,store.documents().size());
        assertNull(store.read("route"));
        assertThrows(IllegalStateException.class,()->service().activate(approved,"activate",p->false));
        String result=service().activate(approved,"activate",p->true);
        assertEquals(result,service().activate(approved,"activate",p->false));
        assertThrows(IllegalStateException.class,()->service().activate(self,"activate",p->true));
        var catalog=new ProjectionCatalog(store,"A");
        var route=catalog.current();
        assertEquals("G0",route.generation());
        assertEquals(0,route.sequence());
        assertEquals(8,store.documents().size());
        assertNull(catalog.visible(route.view(),"gone"));
        assertEquals(3,catalog.visible(route.view(),"doc6").version());
    }
}
