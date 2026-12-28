package com.lrj.platform.knowledge;

import com.lrj.platform.knowledge.hybrid.KeywordSearchService;
import com.lrj.platform.knowledge.lifecycle.DocumentInfo;
import com.lrj.platform.knowledge.lifecycle.InMemoryDocumentRegistry;
import com.lrj.platform.security.TenantContext;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 新版本已写入向量但尚未提交 Registry 时，旧版本仍可查询，新版本不提前曝光。 */
class KnowledgeCommittedVersionTest {
    @Test
    void onlyCommittedVersionIsVisibleDuringPartialIngestion() {
        var model = new KnowledgeEmbeddingConfig.HashEmbeddingModel();
        var store = new InMemoryEmbeddingStore<TextSegment>();
        var registry = new InMemoryDocumentRegistry();
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("chat")));
        try (var queries = new KnowledgeQueryService(store, model, mock(KeywordSearchService.class), 5, 0, false, 5)) {
            queries.setDocumentRegistry(registry);
            var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
            var observations = io.micrometer.observation.ObservationRegistry.create();
            observations.observationConfig().observationHandler(
                    new io.micrometer.core.instrument.observation.DefaultMeterObservationHandler(meters));
            queries.setObservations(observations);
            for (int version : new int[]{1, 2}) {
                var segment = TextSegment.from("guide version " + version);
                segment.metadata().put("tenantId", "acme").put("docId", "doc")
                        .put("index", "0").put("version", Integer.toString(version));
                store.add(model.embed(segment).content(), segment);
            }
            registry.commitVersion(info(1));
            assertThat(queries.query("guide", 5, 0.0, null).hits())
                    .extracting(KnowledgeQueryService.Hit::version).containsExactly("1");
            registry.commitVersion(info(2));
            assertThat(queries.query("guide", 5, 0.0, null).hits())
                    .extracting(KnowledgeQueryService.Hit::version).containsExactly("2");
            for (String stage : Set.of("expand", "retrieve", "fusion", "versions", "authorize", "rerank")) {
                assertThat(meters.get("rag.query.stage").tag("stage", stage).timer().count()).isEqualTo(2);
            }
        } finally { TenantContext.clear(); }
    }

    private DocumentInfo info(int version) {
        return new DocumentInfo("doc", "acme", "guide", "text/plain", 5, 1, version, Instant.now(), null);
    }

    @Test void enforceRejectsUnversionedHitsEvenForReadableDocument() {
        var model = new KnowledgeEmbeddingConfig.HashEmbeddingModel();
        var store = new InMemoryEmbeddingStore<TextSegment>();
        var registry = new InMemoryDocumentRegistry();
        registry.commitVersion(info(1));
        var auth = mock(com.lrj.platform.knowledge.authz.KnowledgeAuthz.class);
        org.mockito.Mockito.when(auth.enabled()).thenReturn(true);
        org.mockito.Mockito.when(auth.mode()).thenReturn(com.lrj.platform.knowledge.authz.AuthzMode.ENFORCE);
        org.mockito.Mockito.when(auth.filterReadable("acme","alice",Set.of("doc"))).thenReturn(Set.of("doc"));
        TenantContext.set(new TenantContext.Tenant("acme","alice",Set.of("chat")));
        try (var queries = new KnowledgeQueryService(store,model,mock(KeywordSearchService.class),5,0,false,5)) {
            queries.setDocumentRegistry(registry);
            queries.setKnowledgeAuthz(auth);
            for (String index : Set.of("0","1")) {
                var segment = TextSegment.from("guide " + index);
                segment.metadata().put("tenantId","acme").put("docId","doc").put("index",index)
                        .put("parent_id","p").put("parent_text","guide " + index + " with exception");
                if ("1".equals(index)) segment.metadata().put("version","1");
                store.add(model.embed(segment).content(),segment);
            }
            assertThat(queries.query("guide",5,0.0,null).hits()).singleElement().satisfies(hit -> {
                assertThat(hit.version()).isEqualTo("1");
                assertThat(hit.sourceMetadata()).containsEntry("parent_text","guide 1 with exception");
            });
        } finally { TenantContext.clear(); }
    }

    @Test void keywordSourceKeepsParentAndOriginalWithoutGeneratedPrefix() {
        var service = mock(KeywordSearchService.class);
        var segment = TextSegment.from("generated guide");
        segment.metadata().put("docId","doc").put("version","1").put("index","0")
                .put(com.lrj.platform.knowledge.lifecycle.ParsedDocument.SOURCE_TEXT,"guide")
                .put("parent_id","p").put("parent_text","guide with exception");
        org.mockito.Mockito.when(service.search("guide",5,null,null))
                .thenReturn(java.util.List.of(new KeywordSearchService.KeywordHit(1.0,segment)));
        var source = new com.lrj.platform.knowledge.search.InMemoryKeywordRetrievalSource(service,1.0,5,true);
        var request = new com.lrj.platform.knowledge.search.RetrievalRequest("guide",java.util.List.of("guide"),"acme",null,5,0.0);
        assertThat(source.retrieve(request)).singleElement().satisfies(hit -> {
            assertThat(hit.text()).isEqualTo("guide");
            assertThat(hit.sourceMetadata()).containsEntry("parent_text","guide with exception");
        });
    }
}
