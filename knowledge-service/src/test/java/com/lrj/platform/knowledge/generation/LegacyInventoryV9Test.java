package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.*;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LegacyInventoryV9Test {
    @Test void tombstonesMissingTasksAndInFlightWorkBlockEmptyBootstrap() {
        var docs=new InMemoryDocumentRegistry();
        var jobs=new InMemoryIngestionJobStore();
        var audit=new LegacyInventory("A",new CatalogStore.Memory(),docs,jobs,new InMemoryDocumentSourceStore());
        docs.put(new DocumentInfo("foreign","B","b","text/plain",1,1,1,Instant.now(),null));
        assertTrue(audit.inspect().empty());
        docs.put(new DocumentInfo("old","A","a","text/plain",1,1,1,Instant.now(),null));
        assertEquals(1,audit.inspect().inconsistent());
        assertTrue(docs.retireVersion("A","old",1));
        assertTrue(docs.list("A").isEmpty());
        assertFalse(audit.inspect().empty());
        assertEquals(1,audit.inspect().tombstones());
        var ref=new DocumentSourceRef("data","A/src","sha256:"+"1".repeat(64),"text/plain",1);
        jobs.createOrGet(IngestionJob.received("job","key","A","user",Set.of("ingest"),"sales","trace",
                "future","new.txt",null,1,true,ref,Set.of(IngestionSink.VECTOR),Instant.now()));
        assertEquals(1,audit.inspect().unsettled());
        assertThrows(IllegalStateException.class,()->jobs.inventory("A",0));
    }

    @Test void corruptedSourceAndConcurrentRetirementNeverProduceCleanManifest() throws Exception {
        var docs=new InMemoryDocumentRegistry();
        var jobs=mock(IngestionJobStore.class);
        var sources=mock(DocumentSourceStore.class);
        var job=mock(IngestionJob.class);
        var ref=new DocumentSourceRef("data","A/src","sha256:"+"1".repeat(64),"text/plain",1);
        when(job.tenantId()).thenReturn("A");
        when(job.jobId()).thenReturn("job");
        when(job.idempotencyKey()).thenReturn("request");
        when(job.documentId()).thenReturn("old");
        when(job.documentVersion()).thenReturn(1L);
        when(job.displayName()).thenReturn("a");
        when(job.source()).thenReturn(ref);
        when(job.status()).thenReturn(IngestionStatus.READY);
        when(jobs.inventory(eq("A"),anyInt())).thenReturn(List.of(job));
        docs.put(new DocumentInfo("old","A","a","text/plain",1,1,1,Instant.now(),null));
        var audit=new LegacyInventory("A",new CatalogStore.Memory(),docs,jobs,sources);
        when(sources.open("A",ref)).thenReturn(new ByteArrayInputStream(new byte[]{1}));
        assertEquals(1,audit.inspect().brokenSources());
        when(sources.open("A",ref)).thenAnswer(call->{
            docs.retireVersion("A","old",1);
            return new ByteArrayInputStream(new byte[]{1});
        });
        assertThrows(IllegalStateException.class,audit::inspect);
    }
}
