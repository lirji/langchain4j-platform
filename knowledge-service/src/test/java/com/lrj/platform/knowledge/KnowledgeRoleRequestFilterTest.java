package com.lrj.platform.knowledge;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeRoleRequestFilterTest {

    @Test void adminDoesNotServeBusinessTraffic() {
        var admin=new KnowledgeRoleRequestFilter(KnowledgeRuntimeProperties.Role.COMBINED,false,true);
        assertThat(admin.allows(request("POST","/internal/knowledge/evidence/templates"))).isTrue();
        assertThat(admin.allows(request("POST","/internal/knowledge/generation/inspect"))).isTrue();
        assertThat(admin.allows(request("GET","/internal/knowledge/generation/inspect"))).isFalse();
        String bootstrap = "/internal/knowledge/generation/bootstrap";
        assertThat(admin.allows(request("POST",bootstrap))).isTrue();
        assertThat(admin.allows(request("GET",bootstrap))).isFalse();
        for (var role : KnowledgeRuntimeProperties.Role.values())
            if (role != KnowledgeRuntimeProperties.Role.COMBINED)
                assertThat(new KnowledgeRoleRequestFilter(role).allows(request("POST",bootstrap))).isFalse();
        for(String path:java.util.List.of("/rag/ingestions","/rag/query","/internal/knowledge/evidence/query"))
            assertThat(admin.allows(request("POST",path))).isFalse();
    }

    @Test
    void queryRoleExposesOnlyReadSurface() {
        KnowledgeRoleRequestFilter filter =
                new KnowledgeRoleRequestFilter(KnowledgeRuntimeProperties.Role.QUERY);

        assertThat(filter.allows(request("POST", "/internal/knowledge/evidence/query"))).isTrue();
        assertThat(filter.allows(request("POST", "/internal/knowledge/evidence/verify"))).isTrue();
        assertThat(filter.allows(request("POST", "/internal/knowledge/evidence/templates"))).isFalse();
        assertThat(filter.allows(request("POST", "/rag/query"))).isTrue();
        assertThat(filter.allows(request("POST", "/knowledge/query"))).isTrue();
        assertThat(filter.allows(request("POST", "/rag/image-search"))).isTrue();
        assertThat(filter.allows(request("GET", "/rag/documents"))).isTrue();
        assertThat(filter.allows(request("POST", "/rag/documents"))).isFalse();
        assertThat(filter.allows(request("POST", "/rag/image"))).isFalse();
        assertThat(filter.allows(request("GET", "/rag/ingestions/job-1"))).isFalse();
        assertThat(filter.allows(request("GET", "/rag/operations/candidates"))).isFalse();
        assertThat(filter.allows(request("POST", "/rag/operations/feedback"))).isFalse();
    }

    @Test
    void ingestApiRoleExposesOnlyDurableIngestionContract() {
        KnowledgeRoleRequestFilter filter =
                new KnowledgeRoleRequestFilter(KnowledgeRuntimeProperties.Role.INGEST_API);

        assertThat(filter.allows(request("POST", "/rag/ingestions"))).isTrue();
        assertThat(filter.allows(request("GET", "/rag/ingestions/job-1"))).isTrue();
        assertThat(filter.allows(request("GET", "/rag/operations/candidates"))).isTrue();
        assertThat(filter.allows(request("POST", "/rag/operations/feedback"))).isTrue();
        assertThat(filter.allows(request("GET", "/rag/query"))).isFalse();
        assertThat(filter.allows(request("POST", "/rag/documents"))).isFalse();
    }

    @Test
    void workerHasNoBusinessHttpSurfaceButKeepsProbes() {
        KnowledgeRoleRequestFilter filter =
                new KnowledgeRoleRequestFilter(KnowledgeRuntimeProperties.Role.INGEST_WORKER);

        assertThat(filter.allows(request("POST", "/rag/ingestions"))).isFalse();
        assertThat(filter.allows(request("GET", "/actuator/health/readiness"))).isTrue();
    }

    @Test
    void combinedCanDisableAllSynchronousUploadEntrypointsWithoutHidingReadsOrShare() {
        var filter = new KnowledgeRoleRequestFilter(KnowledgeRuntimeProperties.Role.COMBINED, false);
        for (String path : java.util.List.of("/rag/documents", "/rag/documents/", "/rag/%64ocuments", "/rag/documents;mode=sync", "/rag//documents", "/rag/image", "/rag/obsidian/import")) {
            assertThat(filter.allows(request("POST", path))).isFalse();
        }
        assertThat(filter.allows(request("GET", "/rag/documents"))).isTrue();
        assertThat(filter.allows(request("POST", "/rag/ingestions"))).isTrue();
        assertThat(filter.allows(request("DELETE", "/rag/documents/doc-1"))).isTrue();
        assertThat(filter.allows(request("POST", "/rag/documents/doc-1/share"))).isTrue();
    }

    private MockHttpServletRequest request(String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setRequestURI(path);
        return request;
    }
}
