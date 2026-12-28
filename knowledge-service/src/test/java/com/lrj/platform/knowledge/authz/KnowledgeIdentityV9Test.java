package com.lrj.platform.knowledge.authz;

import com.lrj.authz.protocol.AuthzEngine;
import com.lrj.platform.audit.AuditLogger;
import com.lrj.platform.knowledge.DocumentMirror;
import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.KnowledgeIdentity;
import com.lrj.platform.knowledge.controller.IngestionController;
import com.lrj.platform.knowledge.controller.KnowledgeExceptionHandler;
import com.lrj.platform.knowledge.ingest.job.DocumentSourceRef;
import com.lrj.platform.knowledge.ingest.job.InMemoryDocumentSourceStore;
import com.lrj.platform.knowledge.ingest.job.InMemoryIngestionJobStore;
import com.lrj.platform.knowledge.ingest.job.IngestionAuthorizationException;
import com.lrj.platform.knowledge.ingest.job.IngestionJob;
import com.lrj.platform.knowledge.ingest.job.IngestionJobStateMachine;
import com.lrj.platform.knowledge.ingest.job.IngestionSink;
import com.lrj.platform.knowledge.ingest.job.IngestionSubmissionService;
import com.lrj.platform.knowledge.ingest.job.IngestionSubmissionService.SubmitCommand;
import com.lrj.platform.knowledge.ingest.job.IngestionSubmissionService.SubmitRequest;
import com.lrj.platform.knowledge.ingest.sync.KnowledgeSyncProperties;
import com.lrj.platform.knowledge.lifecycle.DocumentRegistry;
import com.lrj.platform.knowledge.lifecycle.DocumentService;
import com.lrj.platform.knowledge.lifecycle.InMemoryDocumentRegistry;
import com.lrj.platform.knowledge.store.EmbeddingStoreRouter;
import com.lrj.platform.security.TenantContext;
import dev.langchain4j.model.embedding.EmbeddingModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 在本地验证认证字段的原始边界，防止入库、部门授权与离线核查各自改写身份。 */
class KnowledgeIdentityV9Test {
    private static final Set<String> INGEST = Set.of("ingest");

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void nonBreakingAndControlCharactersAreRejectedWithoutChangingLegalIds() {
        for (int cp : new int[]{0xa0, 0x2007, 0x202f, 0x85, 0, 0x7f, 0x9f, 0x3000, 0x20}) {
            String padding = Character.toString(cp);
            for (String id : List.of("unit" + padding, padding + "unit")) {
                assertThrows(IllegalArgumentException.class, () -> KnowledgeResourceIds.document(id, "manual"));
                assertThrows(IllegalArgumentException.class, () -> request(id, "alice", "sales"));
                assertThrows(IllegalArgumentException.class, () -> request("unit", id, "sales"));
                assertThrows(IllegalArgumentException.class, () -> request("unit", "alice", id));
            }
        }
        assertThrows(IllegalArgumentException.class, () -> KnowledgeResourceIds.document("u\0nit", "manual"));
        assertEquals("Unit-2_report_v3", KnowledgeResourceIds.document("Unit-2", "report_v3"));
        var original = request("Unit-2", "user_a", "sales_east");
        assertEquals("sales_east", original.department());
        assertEquals("user_a", original.userId());
        assertNull(request("Unit-2", "alice", null).department());
    }

    @Test
    void singleUtf16UnitsMatchTheOfflineIdentityPolicy() throws Exception {
        var left = new java.util.ArrayList<Integer>();
        var right = new java.util.ArrayList<Integer>();
        var interior = new java.util.ArrayList<Integer>();
        int rejectedSurrogates = 0;
        // 以单个 UTF-16 码元替换不同位置。导出只包含类别边界与计数，不含真实主体。
        for (int i = 0; i <= Character.MAX_VALUE; i++) {
            String unit = String.valueOf((char) i);
            boolean start = KnowledgeIdentity.isExact(unit + "a");
            boolean end = KnowledgeIdentity.isExact("a" + unit);
            boolean inside = KnowledgeIdentity.isExact("a" + unit + "b");
            if (Character.isSurrogate((char) i)) {
                assertFalse(start || end || inside, "孤立代理码元会在 UTF-8 编码时被替换");
                rejectedSurrogates++;
            } else {
                if (!start) left.add(i);
                if (!end) right.add(i);
                if (!inside) interior.add(i);
            }
        }
        assertEquals(left, right);
        assertEquals(84, left.size());
        assertEquals(65, interior.size());
        assertEquals(2048, rejectedSurrogates);
        boolean paired = KnowledgeIdentity.isExact(Character.toString(0x20000));
        assertTrue(paired);
        if (Boolean.getBoolean("v9.export.synthetic")) {
            var evidence = java.util.Map.of("left", left, "right", right, "interior", interior,
                    "unpaired", rejectedSurrogates, "paired", paired, "production", "HOLD");
            new tools.jackson.databind.ObjectMapper().writeValue(
                    java.nio.file.Path.of("target", "v9-identity.json").toFile(), evidence);
        }
    }

    @Test
    void departmentIsNeverTrimmedIntoAnotherOwnerOnSubmissionOrReload() {
        var source = new DocumentSourceRef("bucket", "original", "hash", "text/plain", 1);
        assertThrows(IllegalArgumentException.class, () -> request("unit", "alice", "sales "));
        assertThrows(IllegalArgumentException.class, () -> new SubmitCommand(
                "key", "unit", "alice", INGEST, " sales", null, "doc", "label", null, 1, "text/plain", new byte[]{1}));
        assertThrows(IllegalArgumentException.class, () -> IngestionJob.received(
                "job", "key", "unit", "alice", INGEST, "sales ", "trace", "doc", "label", null,
                1, true, source, Set.of(IngestionSink.VECTOR), Instant.EPOCH));
    }

    @Test
    void malformedSubjectsDoNotReachIamOrUseShadowErrorFallback() {
        var engine = mock(AuthzEngine.class);
        for (var mode : List.of(AuthzMode.SHADOW, AuthzMode.ENFORCE)) {
            var auth = new RealKnowledgeAuthz(engine, mode);
            assertThrows(IllegalArgumentException.class, () -> auth.checkDocument("unit", "alice\u00a0", "d", "view"));
            assertThrows(IllegalArgumentException.class, () -> auth.filterReadable("unit", " alice", Set.of("d")));
            assertThrows(IllegalArgumentException.class, () -> auth.onDocumentCreated("unit", "d", "alice", "ops "));
            assertThrows(IllegalArgumentException.class, () -> auth.onDocumentCreated("unit", "d", "alice ", "ops"));
            assertThrows(IllegalArgumentException.class, () -> auth.grantDocumentViewer("unit", "d", "bob "));
            assertThrows(IllegalArgumentException.class, () -> auth.revokeDocumentViewer("unit", "d", "bob "));
        }
        TenantContext.set(new TenantContext.Tenant("unit", "alice ", INGEST, "ops"));
        assertThrows(IllegalArgumentException.class, () -> new KnowledgeAccessConfig().subjectResolver().currentSubject());
        verifyNoInteractions(engine);
    }

    @Test
    void syncSourceAndOperatorAreCheckedBeforeStartingTheCollector() {
        var endpoint = URI.create("https://example.invalid/feed");
        for (String value : List.of("sales\u00a0", "\u2007sales", "sa\u0085les")) {
            assertThrows(IllegalArgumentException.class, () -> new KnowledgeSyncProperties.Source(
                    "faq", "unit", "sync", value, endpoint, null, false).validate());
            assertThrows(IllegalArgumentException.class, () -> new KnowledgeSyncProperties.Source(
                    "faq", "unit", "sync", "sales", endpoint, null, false, List.of(value)).validate());
        }
    }

    @Test
    void synchronousUploadRejectsAnAmbiguousDepartmentBeforeSplittingOrStorage() {
        var router = mock(EmbeddingStoreRouter.class);
        var model = mock(EmbeddingModel.class);
        var splitter = mock(DocumentSplitterFactory.class);
        var registry = mock(DocumentRegistry.class);
        var engine = mock(AuthzEngine.class);
        var service = new DocumentService(router, model, new DocumentMirror(), splitter, registry, mock(AuditLogger.class), null);
        service.setKnowledgeAuthz(new RealKnowledgeAuthz(engine));
        TenantContext.set(new TenantContext.Tenant("unit", "alice", INGEST, "sales "));
        assertThrows(IllegalArgumentException.class, () -> service.upload("plan.txt", "text/plain", "test", "manual"));
        verifyNoInteractions(router, model, splitter, registry, engine);
    }

    @Test
    void replayCannotCarryTheOriginalGrantAcrossADepartmentChange() throws Exception {
        var jobs = new InMemoryIngestionJobStore();
        var service = submissions(jobs);
        var accepted = service.submitStream(request("unit", "alice", "sales"), input(), 1);
        assertEquals(accepted, service.submitStream(request("unit", "alice", "sales"), input(), 1));
        for (String changed : java.util.Arrays.asList("Sales", "finance", null)) {
            var bytes = input();
            assertThrows(IngestionAuthorizationException.class,
                    () -> service.submitStream(request("unit", "alice", changed), bytes, 1));
            assertEquals(1, bytes.available());
        }
        assertEquals(accepted, jobs.find("unit", accepted.jobId()).orElseThrow());
    }

    @Test
    void manualRetryChecksCurrentDepartmentBeforeReturningTheJobToTheWorker() throws Exception {
        var jobs = new InMemoryIngestionJobStore();
        var service = submissions(jobs);
        var accepted = service.submitStream(request("unit", "alice", "sales"), input(), 1);
        var held = jobs.save(IngestionJobStateMachine.manualReview(accepted, Instant.now()), accepted.revision());
        var mvc = MockMvcBuilders.standaloneSetup(new IngestionController(service))
                .setControllerAdvice(new KnowledgeExceptionHandler()).build();
        String endpoint = "/rag/ingestions/" + accepted.jobId() + "/retry";
        TenantContext.set(new TenantContext.Tenant("unit", "bob", INGEST, "sales"));
        mvc.perform(post(endpoint)).andExpect(status().isNotFound());
        for (String changed : java.util.Arrays.asList("Sales", "finance", null)) {
            TenantContext.set(new TenantContext.Tenant("unit", "alice", INGEST, changed));
            mvc.perform(post(endpoint)).andExpect(status().isForbidden());
        }
        assertThrows(IngestionAuthorizationException.class, () -> service.retry("unit", "alice", INGEST, held.jobId()));
        assertEquals(held, jobs.find("unit", held.jobId()).orElseThrow());
        TenantContext.set(new TenantContext.Tenant("unit", "alice", INGEST, "sales"));
        mvc.perform(post(endpoint)).andExpect(status().isAccepted());
        assertEquals("sales", jobs.find("unit", held.jobId()).orElseThrow().department());
    }

    private static IngestionSubmissionService submissions(InMemoryIngestionJobStore jobs) {
        return new IngestionSubmissionService(new InMemoryDocumentSourceStore(), jobs, new InMemoryDocumentRegistry(),
                new RealKnowledgeAuthz(mock(AuthzEngine.class)), Clock.systemUTC(),
                Set.of(IngestionSink.AUTHORIZATION, IngestionSink.REGISTRY));
    }

    private static ByteArrayInputStream input() {
        return new ByteArrayInputStream(new byte[]{42});
    }

    private static SubmitRequest request(String tenant, String user, String department) {
        return new SubmitRequest("key", tenant, user, INGEST, department, null, "doc", "label", null, 1, "text/plain");
    }
}
