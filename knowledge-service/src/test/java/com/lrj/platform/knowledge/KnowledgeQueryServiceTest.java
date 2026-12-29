package com.lrj.platform.knowledge;

import com.lrj.platform.knowledge.hybrid.KeywordSearchService;
import com.lrj.platform.knowledge.hybrid.SimpleKeywordTokenizer;
import com.lrj.platform.audit.AuditLogger;
import com.lrj.platform.knowledge.graph.GraphIngestor;
import com.lrj.platform.knowledge.graph.GraphSearchService;
import com.lrj.platform.knowledge.graph.InMemoryGraphStore;
import com.lrj.platform.knowledge.graph.RuleBasedGraphExtractor;
import com.lrj.platform.knowledge.graph.TokenEntityLinker;
import com.lrj.platform.knowledge.lifecycle.DocumentRegistry;
import com.lrj.platform.knowledge.lifecycle.DocumentInfo;
import com.lrj.platform.knowledge.lifecycle.DocumentService;
import com.lrj.platform.knowledge.lifecycle.InMemoryDocumentRegistry;
import com.lrj.platform.knowledge.search.RetrievalHit;
import com.lrj.platform.knowledge.search.RetrievalSource;
import com.lrj.platform.security.TenantContext;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * KnowledgeQueryServiceTest：验证 {@link KnowledgeQueryService} 的检索行为——查询的租户隔离与 category 过滤、
 * 空查询拒绝、向量高阈值下的关键词/混合命中与可配置关键词权重打分，以及开启 GraphRAG 时融合图检索命中。
 */
class KnowledgeQueryServiceTest {

    private final EmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();
    private final EmbeddingModel model = new KnowledgeEmbeddingConfig.HashEmbeddingModel();
    private final DocumentMirror mirror = new DocumentMirror();
    private final DocumentRegistry registry = new InMemoryDocumentRegistry();
    private final DocumentService documents = new DocumentService(
            store,
            model,
            mirror,
            splitterFactory(),
            registry,
            mock(AuditLogger.class));
    private final KeywordSearchService keywordSearch = new KeywordSearchService(mirror, new SimpleKeywordTokenizer());
    private final KnowledgeQueryService queries = new KnowledgeQueryService(
            store,
            model,
            keywordSearch,
            5,
            0.0,
            true,
            5);

    @Test
    void adaptiveRetrievalKeepsDocumentScopeAndRespectsScorePolicy() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        var allowed = documents.upload("allowed", "text/plain", "退款规则", "faq");
        documents.upload("hidden", "text/plain", "退款时限", "faq");
        var ranker = mock(com.lrj.platform.knowledge.rerank.Reranker.class);
        queries.setReranker(ranker);
        assertThat(queries.simpleLookup("退款时限")).isFalse();
        org.springframework.test.util.ReflectionTestUtils.setField(queries, "adaptive", true);
        assertThat(queries.simpleLookup("退款时限")).isTrue();
        assertThat(queries.simpleLookup("退款和换货区别")).isFalse();
        assertThat(queries.simpleLookup("如何修改地址")).isFalse();
        assertThat(queries.query("退款时限", 2, 0.0, null, List.of(allowed.docId())).hits())
                .extracting(KnowledgeQueryService.Hit::docId).containsExactly(allowed.docId());
        org.mockito.Mockito.verifyNoInteractions(ranker);
        org.springframework.test.util.ReflectionTestUtils.setField(queries, "rerankFloor", 0.5);
        assertThat(queries.simpleLookup("退款时限")).isFalse();
    }

    @Test
    void confidenceWindowNeverBypassesHardFloor() {
        var pool = java.util.stream.IntStream.range(0, 10)
                .mapToObj(i -> new KnowledgeQueryService.Hit("h"+i, i == 0 ? .95 : .8,
                        "d"+i, "", "", "", "", "", "vector", false)).toList();
        org.springframework.test.util.ReflectionTestUtils.setField(queries, "adaptive", true);
        assertThat(queries.shortlist(pool, 3, true)).isZero();
        assertThat(queries.shortlist(pool, 3, false)).isZero();
        assertThat(queries.shortlist(List.of(pool.get(0), pool.get(0), pool.get(2)), 3, false)).isEqualTo(2);
        assertThat(queries.shortlist(pool.subList(1, 10), 3, true)).isEqualTo(6);
        org.springframework.test.util.ReflectionTestUtils.setField(queries, "rerankFloor", 0.5);
        assertThat(queries.shortlist(pool, 3, true)).isEqualTo(10);
    }

    @Test
    void authorizedEntryCannotDelegateItsReadPermissionToTheLinkedTarget() {
        TenantContext.set(new TenantContext.Tenant("one", "alice", Set.of("ingest")));
        String policy = documents.upload("policy", "text/plain", "退款七天", "faq").docId();
        String entry = documents.upload("entry", "text/plain", "退款规则 [[ref:" + policy + "]]", "faq").docId();
        var acl = mock(com.lrj.platform.knowledge.authz.KnowledgeAuthz.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        org.mockito.Mockito.when(acl.mode()).thenReturn(com.lrj.platform.knowledge.authz.AuthzMode.ENFORCE);
        org.mockito.Mockito.when(acl.filterReadable("one", "bob", Set.of(entry))).thenReturn(Set.of(entry));
        org.mockito.Mockito.when(acl.filterReadable("one", "bob", Set.of(policy))).thenReturn(Set.of());
        queries.setKnowledgeAuthz(acl);
        TenantContext.set(new TenantContext.Tenant("one", "bob", Set.of("chat"), "sales"));
        assertThat(queries.linked("退款", 3, 0.0, "faq", List.of(entry, policy), entry).hits()).isEmpty();
        org.mockito.Mockito.verify(acl, org.mockito.Mockito.never()).filterReadable("one", "bob", Set.of(policy));
        queries.setDocumentRegistry(registry);
        assertThat(queries.linked("退款", 3, 0.0, "faq", List.of(entry, policy), entry).hits()).isEmpty();
        org.mockito.Mockito.verify(acl).filterReadable("one", "bob", Set.of(policy));
    }

    @Test
    void linkedRequiresBothAuthorizedDocumentsAndNeverFollowsThirdHop() {
        TenantContext.set(new TenantContext.Tenant("one", "u", Set.of("ingest")));
        String hidden = documents.upload("secret", "text/plain", "退款内部", "faq").docId();
        String policy = documents.upload("policy", "text/plain", "退款七天 [[ref:" + hidden + "]]", "faq").docId();
        String entry = documents.upload("entry", "text/plain", "退款规则 [[ref:" + policy + "]]", "faq").docId();
        var scope = List.of(entry, policy, hidden);
        var hits = queries.linked("退款", 3, 0.0, "faq", scope, entry).hits();
        assertThat(hits).extracting(KnowledgeQueryService.Hit::text).containsExactly("退款规则", "退款七天");
        assertThat(queries.linked("退款", 3, 0.0, "faq", List.of(entry), entry).hits()).isEmpty();
        assertThat(queries.linked("退款", 3, 0.0, "faq", List.of(policy), entry).hits()).isEmpty();
        assertThatThrownBy(() -> queries.linked("退款", 3, 0.0, "faq", null, entry))
                .isInstanceOf(IllegalArgumentException.class);
        TenantContext.set(new TenantContext.Tenant("two", "u", Set.of("chat")));
        assertThat(queries.linked("退款", 3, 0.0, "faq", scope, entry).hits()).isEmpty();
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void query_isTenantScoped() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        var acme = documents.upload("acme.md", "text/markdown", "refund policy alpha", "manual");

        TenantContext.set(new TenantContext.Tenant("globex", "bob", Set.of("ingest")));
        documents.upload("globex.md", "text/markdown", "refund policy alpha", "manual");

        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("chat")));
        var result = queries.query("refund policy alpha", 10, 0.0, null);

        assertThat(result.tenantId()).isEqualTo("acme");
        assertThat(result.hits()).isNotEmpty();
        assertThat(result.hits()).allSatisfy(hit -> assertThat(hit.docId()).isEqualTo(acme.docId()));
    }

    @Test
    void collectionRestrictsBeforeTopK() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        documents.upload("exact.md", "text/markdown", "refund policy alpha", "manual");
        var other = documents.upload("other.md", "text/markdown", "refund beta", "manual");
        var result = queries.query("refund policy alpha", 1, 0.0, null, java.util.List.of(other.docId()));
        assertThat(result.hits()).extracting(KnowledgeQueryService.Hit::docId).containsExactly(other.docId());
        assertThat(queries.query("refund", 1, 0.0, null, java.util.List.of()).hits()).isEmpty();
        assertThatThrownBy(() -> queries.query("refund", 1, 0.0, null, java.util.List.of("bad id")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void query_canFilterByCategory() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        var manual = documents.upload("manual.md", "text/markdown", "refund policy alpha", "manual");
        documents.upload("faq.md", "text/markdown", "refund policy alpha", "faq");

        var result = queries.query("refund policy alpha", 10, 0.0, "manual");

        assertThat(result.hits()).isNotEmpty();
        assertThat(result.hits()).allSatisfy(hit -> {
            assertThat(hit.docId()).isEqualTo(manual.docId());
            assertThat(hit.category()).isEqualTo("manual");
        });
    }

    @Test
    void blankQuery_isRejected() {
        assertThatThrownBy(() -> queries.query(" ", 5, 0.0, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("query");
    }

    @Test
    void hybrid_canReturnKeywordHitsWithStrictVectorThreshold() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        var info = documents.upload("manual.md", "text/markdown", "hybrid keyword phoenix marker", "manual");

        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("chat")));
        var result = queries.query("phoenix", 5, 1.0, "manual");

        assertThat(result.hits()).isNotEmpty();
        assertThat(result.hits()).allSatisfy(hit -> {
            assertThat(hit.docId()).isEqualTo(info.docId());
            assertThat(hit.source()).isIn("keyword", "hybrid");
        });
    }

    @Test
    void hybrid_appliesConfiguredKeywordRankingWeight() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        documents.upload("manual.md", "text/markdown", "hybrid keyword phoenix marker", "manual");
        KnowledgeQueryService weightedQueries = new KnowledgeQueryService(
                store,
                model,
                keywordSearch,
                5,
                0.0,
                true,
                5,
                (GraphSearchService) null,
                false,
                0,
                1.0,
                0.25,
                1.0);

        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("chat")));
        var result = weightedQueries.query("phoenix", 5, 1.0, "manual");

        assertThat(result.hits()).singleElement().satisfies(hit -> {
            assertThat(hit.source()).isEqualTo("keyword");
            assertThat(hit.score()).isEqualTo(0.25);
        });
    }

    @Test
    void query_canIncludeGraphHitsWhenEnabled() {
        InMemoryGraphStore graphStore = new InMemoryGraphStore();
        GraphIngestor graphIngestor = new GraphIngestor(
                new RuleBasedGraphExtractor(),
                graphStore,
                10,
                Set.of(),
                Map.of(),
                Runnable::run,
                false);
        DocumentMirror graphMirror = new DocumentMirror();
        DocumentService graphDocuments = new DocumentService(
                store,
                model,
                graphMirror,
                splitterFactory(),
                new InMemoryDocumentRegistry(),
                mock(AuditLogger.class),
                graphIngestor);
        GraphSearchService graphSearch = new GraphSearchService(
                graphStore,
                new TokenEntityLinker(graphStore, new SimpleKeywordTokenizer()),
                2,
                20);
        KnowledgeQueryService graphQueries = new KnowledgeQueryService(
                store,
                model,
                new KeywordSearchService(graphMirror, new SimpleKeywordTokenizer()),
                5,
                1.0,
                true,
                5,
                graphSearch,
                true,
                5);

        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        graphDocuments.upload("people.md", "text/markdown", "张三|隶属于|研发部", "org");

        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("chat")));
        var result = graphQueries.query("张三负责哪个团队", 5, 1.0, "org");

        assertThat(result.hits())
                .anySatisfy(hit -> {
                    assertThat(hit.source()).isEqualTo("graph");
                    assertThat(hit.displayName()).isEqualTo("people.md");
                    assertThat(hit.text()).isEqualTo("张三 --隶属于-> 研发部");
                });
    }

    @Test
    void queryOnlyExposesVersionCommittedByRegistry() {
        registry.put(new DocumentInfo(
                "doc-1", "acme", "guide.md", "text/markdown",
                10, 1, 1, Instant.parse("2026-07-30T00:00:00Z"), "manual"));
        queries.setDocumentRegistry(registry);
        queries.setExtraSources(List.of(new RetrievalSource() {
            @Override
            public String name() {
                return "version-test";
            }

            @Override
            public boolean enabled() {
                return true;
            }

            @Override
            public List<RetrievalHit> retrieve(
                    com.lrj.platform.knowledge.search.RetrievalRequest request
            ) {
                return List.of(
                        new RetrievalHit(
                                "old", "doc-1#v1#0", 0.5, "doc-1", "guide.md",
                                "manual", "0", "1", "committed", "es", false),
                        new RetrievalHit(
                                "new", "doc-1#v2#0", 0.9, "doc-1", "guide.md",
                                "manual", "0", "2", "not committed", "es", false));
            }
        }));
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("chat")));

        var result = queries.query("guide", 10, 0.0, null);

        assertThat(result.hits()).extracting(KnowledgeQueryService.Hit::id)
                .contains("old")
                .doesNotContain("new");
    }

    @Test
    void versionCheckSeparatesPublicAndPrivateCandidatesAndDeduplicatesMissingIds() {
        var versions = org.mockito.Mockito.mock(DocumentRegistry.class);
        org.mockito.Mockito.when(versions.committedVersions("acme", Set.of("doc", "missing")))
                .thenReturn(java.util.Map.of("doc", 1));
        org.mockito.Mockito.when(versions.committedVersions("shared", Set.of("doc")))
                .thenReturn(java.util.Map.of("doc", 2));
        queries.setDocumentRegistry(versions);
        queries.setPublicKb(true, "shared");
        queries.setExtraSources(List.of(new RetrievalSource() {
            public String name() { return "test"; }
            public boolean enabled() { return true; }
            public List<RetrievalHit> retrieve(com.lrj.platform.knowledge.search.RetrievalRequest request) {
                return List.of(
                        hit("missing-a", "missing", "1", false),
                        hit("missing-b", "missing", "1", false),
                        hit("private", "doc", "1", false),
                        hit("private-next", "doc", "2", false),
                        hit("public-old", "doc", "1", true),
                        hit("public", "doc", "2", true));
            }
            private RetrievalHit hit(String id, String doc, String version, boolean shared) {
                return new RetrievalHit(id, id, 0.9, doc, "guide", "manual", "0", version, id, "es", shared);
            }
        }));
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("chat")));
        assertThat(queries.query("guide", 10, 0.0, null).hits()).extracting(KnowledgeQueryService.Hit::id)
                .containsExactly("private", "public");
        org.mockito.Mockito.verify(versions).committedVersions("acme", Set.of("doc", "missing"));
        org.mockito.Mockito.verify(versions).committedVersions("shared", Set.of("doc"));
        org.mockito.Mockito.verifyNoMoreInteractions(versions);
    }

    private static DocumentSplitterFactory splitterFactory() {
        return new DocumentSplitterFactory(
                "recursive",
                "chars",
                80,
                0,
                0,
                "gpt-4o-mini",
                "recursive",
                300,
                0,
                1,
                95,
                200,
                0,
                new KnowledgeEmbeddingConfig.HashEmbeddingModel());
    }
}
