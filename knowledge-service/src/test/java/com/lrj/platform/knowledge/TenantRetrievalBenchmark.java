package com.lrj.platform.knowledge;

import com.lrj.platform.knowledge.hybrid.KeywordSearchService;
import com.lrj.platform.knowledge.hybrid.SimpleKeywordTokenizer;
import com.lrj.platform.security.TenantContext;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** 显式运行的本机基准。计时不含造数，混合负载的每次查询都校验分区和命中数量。 */
@EnabledIfSystemProperty(named = "perf.tenant", matches = "true")
class TenantRetrievalBenchmark {
    private static final int TENANTS = 4;
    private static final int ROUNDS = 100;

    @Test
    void batchAndConcurrentHybridQueries() throws Exception {
        var batch = segments(8192, "bulk");
        var allocations = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
        long[] times = new long[9];
        long[] bytes = new long[times.length];
        for (int i = -3; i < times.length; i++) {
            var mirror = new DocumentMirror();
            long before = allocations.getCurrentThreadAllocatedBytes();
            long start = System.nanoTime();
            mirror.add(batch);
            long elapsed = System.nanoTime() - start;
            long allocated = allocations.getCurrentThreadAllocatedBytes() - before;
            assertThat(mirror.size()).isEqualTo(batch.size());
            if (i >= 0) {
                times[i] = elapsed;
                bytes[i] = allocated;
            }
        }
        Arrays.sort(times);
        Arrays.sort(bytes);
        System.out.printf(Locale.ROOT, "TENANT_PERF add8192 medianMs=%.3f medianBytes=%d%n",
                times[4] / 1e6, bytes[4]);

        var mirror = new DocumentMirror();
        var model = new KnowledgeEmbeddingConfig.HashEmbeddingModel();
        var vectors = new InMemoryEmbeddingStore<TextSegment>();
        var base = segments(2048, "base");
        mirror.add(base);
        vectors.addAll(model.embedAll(base).content(), base);
        var queries = new KnowledgeQueryService(vectors, model,
                new KeywordSearchService(mirror, new SimpleKeywordTokenizer()), 5, 0.0, true, 5);
        var updates = segments(256, "update");
        var barrier = new CyclicBarrier(TENANTS + 1);
        long[] latency = new long[TENANTS * ROUNDS];
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var readers = IntStream.range(0, TENANTS).mapToObj(index -> pool.submit(() -> {
                String tenant = "tenant" + index;
                TenantContext.set(new TenantContext.Tenant(tenant, "reader", Set.of("chat")));
                try {
                    for (int i = -20; i < ROUNDS; i++) {
                        barrier.await(15, TimeUnit.SECONDS);
                        long start = System.nanoTime();
                        var result = queries.query("refund policy", 5, 0.0, null);
                        long elapsed = System.nanoTime() - start;
                        assertThat(result.tenantId()).isEqualTo(tenant);
                        assertThat(result.hits()).hasSize(5).allSatisfy(hit ->
                                assertThat(hit.docId()).startsWith(tenant + "-"));
                        if (i >= 0) latency[index * ROUNDS + i] = elapsed;
                    }
                    return true;
                } finally {
                    TenantContext.clear();
                }
            })).toList();
            for (int i = -20; i < ROUNDS; i++) {
                barrier.await(15, TimeUnit.SECONDS);
                if (i % 2 == 0) mirror.add(updates);
                else assertThat(mirror.removeWhere(s -> "update".equals(s.metadata().getString("category"))))
                        .isEqualTo(updates.size());
            }
            for (var reader : readers) reader.get(20, TimeUnit.SECONDS);
        }
        Arrays.sort(latency);
        assertThat(mirror.size()).isEqualTo(base.size());
        System.out.printf(Locale.ROOT, "TENANT_PERF queries=%d p50Ms=%.3f p95Ms=%.3f p99Ms=%.3f%n",
                latency.length, latency[199] / 1e6, latency[379] / 1e6, latency[395] / 1e6);
    }

    private static List<TextSegment> segments(int count, String category) {
        return IntStream.range(0, count).mapToObj(i -> {
            String tenant = "tenant" + i % TENANTS;
            var metadata = new Metadata().put("tenantId", tenant).put("category", category)
                    .put("docId", tenant + "-" + category + i).put("index", "0");
            return TextSegment.from("refund policy " + tenant + " " + i, metadata);
        }).toList();
    }
}
