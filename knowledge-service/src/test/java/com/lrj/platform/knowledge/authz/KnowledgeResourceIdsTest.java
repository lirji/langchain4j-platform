package com.lrj.platform.knowledge.authz;

import com.lrj.authz.protocol.AuthzEngine;
import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.DocumentRegistry;
import java.io.ByteArrayInputStream;
import java.time.Clock;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 授权平台 v1 使用首个下划线分隔租户和局部标识。不同主体不能在同一资源上获得权限。 */
class KnowledgeResourceIdsTest {
    @Test void prefixMustBeUnambiguousWithoutRenamingExistingDocuments() {
        assertEquals("unit_a_manual",KnowledgeResourceIds.document("unit","a_manual"));
        assertEquals("unit-2_d1",KnowledgeResourceIds.document("unit-2","d1"));
        for (String invalid : java.util.Arrays.asList(null,"", "unit ", " unit", "unit_a", "__public__")) {
            assertThrows(IllegalArgumentException.class,()->KnowledgeResourceIds.document(invalid,"manual"));
            assertThrows(IllegalArgumentException.class,()->KnowledgeResourceIds.department(invalid,"sales"));
            assertThrows(IllegalArgumentException.class,()->KnowledgeResourceIds.space(invalid,"default"));
        }
    }

    @Test void invalidIdentityNeverReachesRemoteGrantsOrShadowFallback() {
        var engine=mock(AuthzEngine.class);
        for (var mode:java.util.List.of(AuthzMode.ENFORCE,AuthzMode.SHADOW)) {
            var auth=new RealKnowledgeAuthz(engine,mode);
            assertThrows(IllegalArgumentException.class,()->auth.checkDocument("unit_a","user","manual","view"));
            assertThrows(IllegalArgumentException.class,()->auth.filterReadable("unit_a","user",Set.of("manual")));
            assertThrows(IllegalArgumentException.class,()->auth.onDocumentCreated("unit_a","manual","user","sales"));
            assertThrows(IllegalArgumentException.class,()->auth.onDocumentDeleted("unit_a","manual"));
            assertThrows(IllegalArgumentException.class,()->auth.grantDocumentViewer("unit_a","manual","user"));
            assertThrows(IllegalArgumentException.class,()->auth.revokeDocumentViewer("unit_a","manual","user"));
        }
        verifyNoInteractions(engine);
    }

    @Test void ambiguousUploadStopsBeforeStorageOrReservation() {
        var engine=mock(AuthzEngine.class);
        var source=mock(DocumentSourceStore.class);
        var registry=mock(DocumentRegistry.class);
        var jobs=mock(IngestionJobStore.class);
        var submit=new IngestionSubmissionService(source,jobs,registry,new RealKnowledgeAuthz(engine),
                Clock.systemUTC(),Set.of(IngestionSink.VECTOR));
        var request=new IngestionSubmissionService.SubmitRequest("key","unit_a","user",Set.of("ingest"),
                "staff",null,"manual","example",null,1,"text/plain");
        var bytes=new ByteArrayInputStream(new byte[]{1});
        assertThrows(IllegalArgumentException.class,()->submit.submitStream(request,bytes,1));
        assertEquals(1,bytes.available());
        verifyNoInteractions(source,registry,jobs,engine);
    }
}
