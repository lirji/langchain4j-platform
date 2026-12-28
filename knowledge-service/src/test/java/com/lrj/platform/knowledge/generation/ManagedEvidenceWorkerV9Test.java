package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import static com.lrj.platform.knowledge.generation.TableTemplateRegistry.*;
import static com.lrj.platform.knowledge.generation.TableTemplateRegistry.Decision.*;
import static org.junit.jupiter.api.Assertions.*;

import com.lrj.platform.knowledge.authz.*;
import com.lrj.platform.security.TenantContext;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.output.Response;
import static com.lrj.platform.knowledge.ingest.job.IngestionSink.*;
import static com.lrj.platform.knowledge.ingest.job.IngestionJobStateMachine.*;
import static org.mockito.Mockito.*;

class ManagedEvidenceWorkerV9Test {
    private static final String H="1".repeat(64);
    @Test void snapshotLeaseAndApproval() throws Exception {
        var store=new CatalogStore.Memory();
        var registry=new TableTemplateRegistry(store,"A",(p,t,a)->a==Action.SUBMIT?"writer":"reviewer",Clock.systemUTC());
        String digest=registry.submit("orders",1,new Definition(List.of(),List.of())).digest();
        registry.review("orders",1,digest,APPROVE);
        var splitter = new DocumentSplitterFactory("recursive", "chars", 120, 2, 0, null,
                "recursive", 120, 0, 1, 95, 120, 0, null);
        var limits = new DocumentParsingProperties();
        var artifacts = new GenerationSpec.Artifacts(H,H,H,H,digest,H,H,
                new GenerationSpec.Space("local",H,H,H,"q","d",16,true,"cosine"));
        var route = new GenerationRoute("A", "G1", 1, 0, 0, GenerationRoute.Gate.OPEN, false,
                GenerationSpec.from(splitter, limits, artifacts));
        new ProjectionCatalog(store, "A").initialize(route, "init", H);
        var jobs = new InMemoryIngestionJobStore();
        var sources = new InMemoryDocumentSourceStore();
        byte[] bytes = "ID,Price\n001,17\n002,19\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String hash = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var source = sources.put(new DocumentSourceStore.PutSource("A","doc",1,"text/csv",bytes.length,hash,
                new ByteArrayInputStream(bytes)));
        var received=IngestionJob.received("job","id","A","u",Set.of("ingest"),null,"trace","doc",
                "test.csv",null,1,true,source,Set.of(VECTOR,ELASTICSEARCH,AUTHORIZATION,REGISTRY),Instant.now());
        var admission=new ManagedAdmission(store,"A");
        admission.reserve(received);
        var audit=new LegacyInventory("A",store,new InMemoryDocumentRegistry(),jobs,sources);
        assertEquals(1,audit.inspect().unmatchedReservations());
        var initial=new ProjectionCatalog(store,"A");
        assertThrows(IllegalStateException.class,()->initial.move(route,route.transition(GenerationRoute.Gate.DRAINING),"lost",H));
        admission.reserve(received);
        assertEquals("1",store.read(ManagedAdmission.PENDING));
        jobs.createOrGet(received);
        assertEquals(0,audit.inspect().unmatchedReservations());
        var job=jobs.claim(new IngestionJobStore.ClaimRequest("A","job",Instant.now(),Duration.ofMinutes(3),2,1))
                .orElseThrow().leased();
        var documents=new InMemoryDocumentRegistry();
        var authz=mock(KnowledgeAuthz.class);
        when(authz.mode()).thenReturn(AuthzMode.ENFORCE);
        when(authz.checkDocument("A","u","doc","edit")).thenReturn(true);
        TenantContext.set(new TenantContext.Tenant("A","u",Set.of("ingest")));
        var objects=new HashMap<String,byte[]>();
        try(var worker=new ManagedEvidenceWorker(store,"A","orders",artifacts,jobs,sources,splitter,limits,
                documents,authz,(scope,ref,data)->objects.put(ref.hash(),data),Clock.systemUTC())) {
            var work=new IngestionModelWork(new IngestionResourceProperties(),()->{});
            var prepared=worker.prepare(job,work,items->Response.from(items.stream()
                    .map(i->Embedding.from(new float[16])).toList()));
            assertThrows(IllegalStateException.class,()->worker.beforeCommit(job,prepared,()->{}));
            var snapshots=new ObjectStorageIngestionPreparedStore(sources,new tools.jackson.databind.ObjectMapper(),
                    new IngestionPreparedProperties(),Map.of("profile","v9"));
            var binding=snapshots.save(job,prepared);
            var current=jobs.save(job.withPreparation(binding),job.revision());
            var loaded=snapshots.load(current,binding);
            assertNull(worker.derived(current,loaded,()->{}).segments().getFirst().metadata().getString("v9_root"));
            for(var sink:List.of(VECTOR,ELASTICSEARCH,AUTHORIZATION)) {
                current=jobs.save(beginSink(current,sink,Instant.now()),current.revision());
                current=jobs.save(sinkSucceeded(current,sink,Instant.now()),current.revision());
            }
            var running=jobs.save(beginSink(current,REGISTRY,Instant.now()),current.revision());
            var late=running.withExecution(running.execution().lease("obsolete",Instant.now().plusSeconds(60)));
            assertThrows(IngestionJobConflictException.class,()->worker.beforeCommit(late,loaded,()->{}));
            worker.beforeCommit(running,loaded,()->{});
            assertThrows(IllegalStateException.class,()->worker.publish(running,loaded,()->{}));
            assertTrue(documents.commitVersion(loaded.info()));
            worker.publish(running,loaded,()->{});
            worker.publish(running,loaded,()->{});
            var catalog=new ProjectionCatalog(store,"A");
            assertEquals(1,catalog.current().sequence());
            assertEquals("0",store.read(ManagedAdmission.PENDING));
            assertThrows(IngestionJobConflictException.class,()->admission.reserve(received));
            assertTrue(objects.containsKey(catalog.visible(route.view(),"doc").evidenceRoot().hash()));
            registry.revoke("orders",1,digest);
            assertThrows(IllegalStateException.class,()->worker.publish(running,loaded,()->{}));
        } finally { TenantContext.clear(); }
    }
}
