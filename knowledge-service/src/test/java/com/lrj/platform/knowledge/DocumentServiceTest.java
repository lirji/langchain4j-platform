package com.lrj.platform.knowledge;

import com.lrj.platform.audit.AuditLogger;
import com.lrj.platform.knowledge.cache.SemanticCacheInvalidator;
import com.lrj.platform.knowledge.graph.GraphIngestor;
import com.lrj.platform.knowledge.graph.InMemoryGraphStore;
import com.lrj.platform.knowledge.graph.RuleBasedGraphExtractor;
import com.lrj.platform.knowledge.graph.Triple;
import com.lrj.platform.knowledge.ingest.job.DocumentSourceRef;
import com.lrj.platform.knowledge.ingest.job.InMemoryIngestionJobStore;
import com.lrj.platform.knowledge.ingest.job.IngestionJob;
import com.lrj.platform.knowledge.ingest.job.IngestionJobStateMachine;
import com.lrj.platform.knowledge.ingest.job.IngestionSink;
import com.lrj.platform.knowledge.lifecycle.DocumentInfo;
import com.lrj.platform.knowledge.lifecycle.DocumentRegistry;
import com.lrj.platform.knowledge.lifecycle.DocumentService;
import com.lrj.platform.knowledge.lifecycle.InMemoryDocumentRegistry;
import com.lrj.platform.security.TenantContext;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * DocumentServiceTest：验证 {@link DocumentService} 的文档生命周期——上传/列举/读取/删除的租户隔离、同名重传
 * 版本递增覆盖、多模态原始字节大小、开启 GraphRAG 时三元组随上传/删除同步，以及语义缓存失效器的调用与容错。
 */
class DocumentServiceTest {
    @Test void overwriteReusesDimensionGuardAndDimensionProbeSharesUploadBudget() {
        TenantContext.set(new TenantContext.Tenant("acme","alice",Set.of("ingest")));
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        dev.langchain4j.model.embedding.EmbeddingModel model=values->{calls.incrementAndGet();return dev.langchain4j.model.output.Response.from(
                values.stream().map(s->dev.langchain4j.data.embedding.Embedding.from(new float[]{1,0})).toList());};
        var svc=new DocumentService(new InMemoryEmbeddingStore<>(),model,new DocumentMirror(),splitterFactory(),
                new InMemoryDocumentRegistry(),mock(AuditLogger.class));
        calls.set(0); // store 构造时的一次维度初始化不属于任何上传准备。
        svc.upload("guard.txt","text/plain","first",null);
        svc.upload("guard.txt","text/plain","second",null);
        assertThat(calls).hasValue(4); // 每次维度探测 + 最终向量；删除旧版不再加一次探测。
        var limits=new com.lrj.platform.knowledge.ingest.job.IngestionResourceProperties();limits.setMaxModelCalls(1);svc.setIngestionResources(limits);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->svc.upload("guard.txt","text/plain","third",null))
                .isInstanceOf(com.lrj.platform.knowledge.ingest.job.IngestionResourceException.class);
        assertThat(calls).hasValue(5);assertThat(svc.list()).singleElement().satisfies(info->assertThat(info.version()).isEqualTo(2));
    }

    private final DocumentMirror mirror = new DocumentMirror();
    private final DocumentRegistry registry = new InMemoryDocumentRegistry();
    private final DocumentService service = new DocumentService(
            new InMemoryEmbeddingStore<>(),
            new KnowledgeEmbeddingConfig.HashEmbeddingModel(),
            mirror,
            splitterFactory(),
            registry,
            mock(AuditLogger.class));

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void uploadListGetAndDelete_areTenantScoped() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));

        DocumentInfo info = service.upload("guide.md", "text/markdown", "hello knowledge base", "manual");

        assertThat(info.tenantId()).isEqualTo("acme");
        assertThat(info.version()).isEqualTo(1);
        assertThat(info.category()).isEqualTo("manual");
        assertThat(service.list()).extracting(DocumentInfo::docId).containsExactly(info.docId());
        assertThat(service.get(info.docId())).isPresent();
        assertThat(mirror.size()).isGreaterThan(0);

        TenantContext.set(new TenantContext.Tenant("globex", "bob", Set.of("ingest")));
        assertThat(service.list()).isEmpty();
        assertThat(service.get(info.docId())).isEmpty();

        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        assertThat(service.delete(info.docId())).isTrue();
        assertThat(service.list()).isEmpty();
        assertThat(mirror.size()).isZero();
    }

    @Test
    void deniedDeleteDoesNotRevealVersionOrRevokeAccess() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        var doc = service.upload("guide.md", "text/plain", "published", null);
        var authz = mock(com.lrj.platform.knowledge.authz.KnowledgeAuthz.class);
        service.setKnowledgeAuthz(authz);
        TenantContext.set(new TenantContext.Tenant("acme", "bob", Set.of("ingest")));
        assertThat(service.delete(doc.docId(), false, doc.version() + 1, doc.uploadedAt())).isFalse();
        org.mockito.Mockito.verify(authz).checkDocument("acme", "bob", doc.docId(), "edit");
        org.mockito.Mockito.verifyNoMoreInteractions(authz);
        assertThat(registry.get("acme", doc.docId())).contains(doc);
    }

    @Test
    void taskStoreFailureUnderGuardDoesNotCleanSegmentsAndAllowsRetry() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        var jobs = mock(com.lrj.platform.knowledge.ingest.job.IngestionJobStore.class);
        var indexer = mock(com.lrj.platform.knowledge.es.SegmentIndexer.class);
        service.setIngestionJobs(jobs);
        service.setSegmentIndexer(indexer);
        org.mockito.Mockito.when(jobs.findByDocumentVersion(org.mockito.Mockito.eq("acme"),
                        org.mockito.Mockito.anyString(), org.mockito.Mockito.eq(1L)))
                .thenReturn(java.util.Optional.empty()).thenThrow(new IllegalStateException("unavailable"))
                .thenReturn(java.util.Optional.empty());
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                service.upload("guide.md", "text/plain", "first", null)).hasMessage("unavailable");
        org.mockito.Mockito.verifyNoInteractions(indexer);
        assertThat(registry.list("acme")).isEmpty();
        assertThat(service.upload("guide.md", "text/plain", "retry", null).version()).isEqualTo(1);
    }

    @Test
    void synchronousOverwriteBetweenAsyncStagesCannotWriteOrCleanCandidateSegments() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        var old = service.upload("guide.md", "text/plain", "old text", null);
        // 模拟预检尚无任务，到同步请求取得文档锁时异步向量阶段已经完成。
        var jobs = new InMemoryIngestionJobStore() {
            private boolean preflight = true;
            @Override
            public java.util.Optional<IngestionJob> findByDocumentVersion(String tenant, String doc, long version) {
                if (preflight) {
                    preflight = false;
                    return java.util.Optional.empty();
                }
                return super.findByDocumentVersion(tenant, doc, version);
            }
        };
        service.setIngestionJobs(jobs);
        var now = old.uploadedAt();
        var job = IngestionJob.received("job", "key", "acme", "alice", Set.of("ingest"),
                "dept", "trace", old.docId(), "guide.md", null, 2, false,
                new DocumentSourceRef("knowledge", "guide-v2", "sha256:abc", "text/plain", 8),
                Set.of(IngestionSink.VECTOR, IngestionSink.REGISTRY), now);
        var started = IngestionJobStateMachine.start(job, now);
        var writing = IngestionJobStateMachine.beginSink(started, IngestionSink.VECTOR, now);
        jobs.createOrGet(IngestionJobStateMachine.sinkSucceeded(writing, IngestionSink.VECTOR, now));
        var indexer = mock(com.lrj.platform.knowledge.es.SegmentIndexer.class);
        service.setSegmentIndexer(indexer);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                service.upload("guide.md", "text/plain", "conflicting text", null)).hasMessageContaining("409");
        org.mockito.Mockito.verifyNoInteractions(indexer);
        assertThat(registry.get("acme", old.docId())).contains(old);
        assertThat(registry.commitVersion(new DocumentInfo(old.docId(), "acme", "guide.md", "text/plain",
                8, 1, 2, now.plusNanos(1), null))).isTrue();
        assertThat(mirror.all("acme")).extracting(TextSegment::text).containsExactly("old text");
        assertThat(service.upload("other.md", "text/plain", "independent", null).version()).isEqualTo(1);
    }

    @Test
    void concurrentOverwriteDuringAuthorizationCannotMixSegmentsOfSameVersion() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        var old = service.upload("guide.md", "text/plain", "old text", null);
        var other = new DocumentService(new InMemoryEmbeddingStore<>(),
                new KnowledgeEmbeddingConfig.HashEmbeddingModel(), mirror, splitterFactory(),
                registry, mock(AuditLogger.class));
        var access = mock(com.lrj.platform.knowledge.authz.KnowledgeAuthz.class);
        service.setKnowledgeAuthz(access);
        org.mockito.Mockito.when(access.checkDocument("acme", "alice", old.docId(), "edit")).thenAnswer(call -> {
            other.upload("guide.md", "text/plain", "winning text", null);
            return true;
        });
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                service.upload("guide.md", "text/plain", "stale text", null)).hasMessageContaining("409");
        assertThat(registry.get("acme", old.docId()).orElseThrow().version()).isEqualTo(2);
        assertThat(mirror.all("acme")).extracting(TextSegment::text).containsExactly("winning text");
    }

    @Test
    void publisherWinningDuringAuthorizationPreventsRevocationAndRemoval() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        var old = service.upload("guide.md", "text/plain", "old text", null);
        var latest = new DocumentInfo(old.docId(), "acme", "guide.md", "text/plain", 10, 1, 2,
                old.uploadedAt().plusSeconds(1), null);
        var access = mock(com.lrj.platform.knowledge.authz.KnowledgeAuthz.class);
        service.setKnowledgeAuthz(access);
        org.mockito.Mockito.when(access.checkDocument("acme", "alice", old.docId(), "edit")).thenAnswer(call -> {
            assertThat(registry.commitVersion(latest)).isTrue();
            return true;
        });
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                service.delete(old.docId(), false, old.version(), old.uploadedAt())).hasMessageContaining("412");
        org.mockito.Mockito.verify(access, org.mockito.Mockito.never()).onDocumentDeleted("acme", old.docId());
        assertThat(registry.get("acme", old.docId())).contains(latest);
        assertThat(mirror.size()).isPositive();
    }

    @Test
    void staleDeletePreservesCurrentVersionAndSegments() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        var old = service.upload("guide.md", "text/plain", "old text", null);
        var latest = service.upload("guide.md", "text/plain", "published", null);
        String id = latest.docId();
        assertThat(old.docId()).isEqualTo(id);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.delete(id, false, old.version(), old.uploadedAt()))
                .hasMessageContaining("412");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.delete(id, false, latest.version(), latest.uploadedAt().minusSeconds(1)))
                .hasMessageContaining("412");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.delete(id, false, latest.version(), null))
                .hasMessageContaining("400");
        assertThat(service.get(id)).contains(latest);
        assertThat(mirror.all("acme")).extracting(TextSegment::text).containsExactly("published");
        assertThat(service.delete(id, false, latest.version(), latest.uploadedAt())).isTrue();
        assertThat(service.get(id)).isEmpty();
    }

    @Test
    void failedOverwriteRetainsPublishedSegmentsAndRetryCanPublish() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        var v1 = service.upload("guide.md", "text/plain", "old text", null);
        var indexer = mock(com.lrj.platform.knowledge.es.SegmentIndexer.class);
        service.setSegmentIndexer(indexer);
        org.mockito.Mockito.doThrow(new IllegalStateException("index failed")).doNothing()
                .when(indexer).index(org.mockito.ArgumentMatchers.anyList());
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                service.upload("guide.md", "text/plain", "failed candidate", null))
                .hasMessage("index failed");
        assertThat(service.get(v1.docId())).contains(v1);
        assertThat(mirror.all("acme")).extracting(TextSegment::text).containsExactly("old text");
        org.mockito.Mockito.verify(indexer).deleteByDocVersion("acme", v1.docId(), 2);
        var v2 = service.upload("guide.md", "text/plain", "published", null);
        assertThat(v2.version()).isEqualTo(2);
        assertThat(mirror.all("acme")).extracting(TextSegment::text).containsExactly("published");
        org.mockito.Mockito.verify(indexer).deleteByDocVersion("acme", v1.docId(), 1);
    }

    @Test
    void compensationStopsBetweenStoresWhenOwnershipIsLost() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        var info = service.upload("guide", "text/plain", "replacement", null);
        var indexer = mock(com.lrj.platform.knowledge.es.SegmentIndexer.class);
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                com.lrj.platform.knowledge.ingest.job.KnowledgeVersionGarbageCollector.purgeVersion(
                        info, info.version(), InMemoryEmbeddingStore::new, mirror, indexer, null, () -> {
                            if (checks.incrementAndGet() == 2) throw new IllegalStateException("lost ownership");
                        })).hasMessage("lost ownership");
        assertThat(mirror.all("acme")).extracting(TextSegment::text).containsExactly("replacement");
        org.mockito.Mockito.verifyNoInteractions(indexer);
    }

    @Test
    void unknownCommitOutcomeNeverRemovesPublishedCandidate() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        var ambiguous = new InMemoryDocumentRegistry() {
            @Override
            public boolean applyIfCurrent(Change change, GuardedWrite write) {
                super.applyIfCurrent(change, write);
                throw new IllegalStateException("response lost");
            }
        };
        var svc = new DocumentService(new InMemoryEmbeddingStore<>(), new KnowledgeEmbeddingConfig.HashEmbeddingModel(),
                mirror, splitterFactory(), ambiguous, mock(AuditLogger.class));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> svc.upload("guide", "text/plain", "published", null))
                .hasMessage("response lost");
        assertThat(svc.list()).hasSize(1);
        assertThat(mirror.all("acme")).extracting(TextSegment::text).containsExactly("published");
    }

    @Test
    void concurrentDeleteAndOverwriteAreRejectedDuringPublication() throws Exception {
        var tenant = new TenantContext.Tenant("acme", "alice", Set.of("ingest"));
        TenantContext.set(tenant);
        var original = service.upload("guide", "text/plain", "old", null);
        var started = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        var indexer = mock(com.lrj.platform.knowledge.es.SegmentIndexer.class);
        service.setSegmentIndexer(indexer);
        org.mockito.Mockito.doAnswer(call -> {
            started.countDown();
            assertThat(resume.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(indexer).index(org.mockito.ArgumentMatchers.anyList());
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var writing = pool.submit(() -> {
                TenantContext.set(tenant);
                try { return service.upload("guide", "text/plain", "new", null); }
                finally { TenantContext.clear(); }
            });
            try {
                assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(service.get(original.docId())).contains(original);
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.delete(original.docId()))
                        .isInstanceOf(org.springframework.web.server.ResponseStatusException.class).hasMessageContaining("409");
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.upload("guide", "text/plain", "other", null))
                        .isInstanceOf(org.springframework.web.server.ResponseStatusException.class).hasMessageContaining("409");
            } finally {
                resume.countDown();
            }
            assertThat(writing.get(5, java.util.concurrent.TimeUnit.SECONDS).version()).isEqualTo(2);
        }
    }

    @Test
    void reuploadSameDisplayName_replacesOldVersion() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));

        DocumentInfo v1 = service.upload("guide.md", "text/markdown", "first version", null);
        DocumentInfo v2 = service.upload("guide.md", "text/markdown", "second version", null);

        assertThat(v2.docId()).isEqualTo(v1.docId());
        assertThat(v2.version()).isEqualTo(2);
        assertThat(service.list()).hasSize(1);
        assertThat(mirror.all()).allSatisfy(seg ->
                assertThat(seg.metadata().getString("version")).isEqualTo("2"));
    }

    @Test
    void upload_canUseOriginalSourceSizeForMultimodalPayloads() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));

        DocumentInfo info = service.upload(
                "chart.png",
                "image/png",
                "Image caption:\n退款趋势图",
                "report",
                12_345);

        assertThat(info.contentType()).isEqualTo("image/png");
        assertThat(info.sizeBytes()).isEqualTo(12_345);
        assertThat(mirror.all()).singleElement()
                .satisfies(segment -> assertThat(segment.text()).contains("退款趋势图"));
    }

    @Test
    void delete_isBestEffort_whenVectorStoreRemoveThrows() {
        // 回归：Qdrant 等后端的 removeAll(Filter) 删除失败会抛普通 RuntimeException（非 UnsupportedOperationException），
        // 早期窄 catch 漏网导致删除 RAG 文档报 500。此处用一个 removeAll(Filter) 恒抛的 store 复现，断言删除仍成功、
        // 逻辑元数据与词法镜像照常清除（向量残留仅记 WARN，尽力而为）。
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        DocumentMirror localMirror = new DocumentMirror();
        DocumentRegistry localRegistry = new InMemoryDocumentRegistry();
        DocumentService svc = new DocumentService(
                new ThrowingRemoveEmbeddingStore(),
                new KnowledgeEmbeddingConfig.HashEmbeddingModel(),
                localMirror,
                splitterFactory(),
                localRegistry,
                mock(AuditLogger.class));

        DocumentInfo info = svc.upload("guide.md", "text/markdown", "hello knowledge base", "manual");
        assertThat(localMirror.size()).isGreaterThan(0);

        assertThat(svc.delete(info.docId())).isTrue();   // 不再抛异常 / 不再 500
        assertThat(svc.list()).isEmpty();
        assertThat(localMirror.size()).isZero();
    }

    @Test
    void uploadAndDeleteSynchronizeGraphTriplesWhenGraphEnabled() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        InMemoryGraphStore graphStore = new InMemoryGraphStore();
        GraphIngestor graphIngestor = new GraphIngestor(
                new RuleBasedGraphExtractor(),
                graphStore,
                10,
                Set.of(),
                Map.of(),
                Runnable::run,
                false);
        DocumentService graphEnabledService = new DocumentService(
                new InMemoryEmbeddingStore<>(),
                new KnowledgeEmbeddingConfig.HashEmbeddingModel(),
                new DocumentMirror(),
                splitterFactory(),
                new InMemoryDocumentRegistry(),
                mock(AuditLogger.class),
                graphIngestor);

        DocumentInfo info = graphEnabledService.upload(
                "people.md",
                "text/markdown",
                "张三|隶属于|研发部",
                "org");

        assertThat(graphStore.size()).isEqualTo(1);
        assertThat(graphStore.entities("acme", "org")).containsExactly("张三", "研发部");

        assertThat(graphEnabledService.delete(info.docId())).isTrue();
        assertThat(graphStore.size()).isZero();
    }

    @Test
    void deleteRemovesObsidianWikilinksThatUseDocIdAsSource() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        InMemoryGraphStore graphStore = new InMemoryGraphStore();
        GraphIngestor graphIngestor = new GraphIngestor(
                new RuleBasedGraphExtractor(), graphStore, 10, Set.of(), Map.of(), Runnable::run, false);
        DocumentService graphEnabledService = new DocumentService(
                new InMemoryEmbeddingStore<>(),
                new KnowledgeEmbeddingConfig.HashEmbeddingModel(),
                new DocumentMirror(),
                splitterFactory(),
                new InMemoryDocumentRegistry(),
                mock(AuditLogger.class),
                graphIngestor);

        DocumentInfo info = graphEnabledService.upload(
                "请假制度.md", "text/markdown", "正文不含规则三元组", "hr");
        graphStore.add(List.of(new Triple(
                "请假制度", "链接到", "考勤制度", info.docId(), "acme", "hr")));
        assertThat(graphStore.size()).isEqualTo(1);

        assertThat(graphEnabledService.delete(info.docId())).isTrue();
        assertThat(graphStore.size()).isZero();
    }

    @Test
    void uploadAndDelete_invalidateSemanticCacheWhenConfigured() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        CountingInvalidator invalidator = new CountingInvalidator();
        DocumentService svc = new DocumentService(
                new InMemoryEmbeddingStore<>(),
                new KnowledgeEmbeddingConfig.HashEmbeddingModel(),
                new DocumentMirror(),
                splitterFactory(),
                new InMemoryDocumentRegistry(),
                mock(AuditLogger.class),
                (GraphIngestor) null,
                invalidator);

        DocumentInfo info = svc.upload("guide.md", "text/markdown", "hello", "manual");
        assertThat(invalidator.calls).isEqualTo(1); // 上传后失效一次

        assertThat(svc.delete(info.docId())).isTrue();
        assertThat(invalidator.calls).isEqualTo(2); // 删除后再失效一次
    }

    @Test
    void invalidatorThatThrows_doesNotBreakIngest() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        DocumentService svc = new DocumentService(
                new InMemoryEmbeddingStore<>(),
                new KnowledgeEmbeddingConfig.HashEmbeddingModel(),
                new DocumentMirror(),
                splitterFactory(),
                new InMemoryDocumentRegistry(),
                mock(AuditLogger.class),
                (GraphIngestor) null,
                () -> { throw new RuntimeException("conversation down"); });

        // 失效器抛异常也不能影响上传结果（尽力而为）
        DocumentInfo info = svc.upload("guide.md", "text/markdown", "hello", "manual");
        assertThat(info.version()).isEqualTo(1);
    }

    @Test
    void contextualEnricher_prependsContextToStoredSegments() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("ingest")));
        // 桩增强器：给每个 chunk 前缀 [CTX]，模拟 contextual retrieval 开启
        service.setContextualEnricher((docText, segments) -> segments.stream()
                .map(s -> TextSegment.from("[CTX] " + s.text(), s.metadata()))
                .toList());

        service.upload("guide.md", "text/markdown", "hello knowledge base", "manual");

        // 入库前经 enrich，存进 mirror / 向量库的是加了前缀的 chunk
        assertThat(mirror.all()).isNotEmpty();
        assertThat(mirror.all()).allSatisfy(seg -> assertThat(seg.text()).startsWith("[CTX] "));
    }

    static final class CountingInvalidator implements SemanticCacheInvalidator {
        int calls = 0;
        @Override
        public void invalidateCurrentTenant() {
            calls++;
        }
    }

    /** 模拟 Qdrant 等后端：addAll 正常入库，但 removeAll(Filter) 删除失败抛普通 RuntimeException。 */
    static final class ThrowingRemoveEmbeddingStore extends InMemoryEmbeddingStore<TextSegment> {
        @Override
        public void removeAll(Filter filter) {
            throw new RuntimeException("simulated qdrant delete failure");
        }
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
