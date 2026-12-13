package com.lrj.platform.knowledge.lifecycle;

import com.lrj.platform.knowledge.store.EmbeddingStoreRouter;
import com.lrj.platform.security.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 仅由 tools/performance/redis-baseline.sh 显式运行，计时不含造数与连接初始化。 */
@EnabledIfEnvironmentVariable(named = "PERF_REDIS_PORT", matches = "[0-9]+")
class RedisBaselineBenchmark {

    @Test
    void measureLocalRedis() {
        var connection = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("PERF_REDIS_PORT")));
        connection.afterPropertiesSet();
        try {
            run(new StringRedisTemplate(connection), JsonMapper.builder().build());
        } finally {
            TenantContext.clear();
            connection.destroy();
        }
    }

    private void run(StringRedisTemplate redis, JsonMapper mapper) {
        var registry = new RedisDocumentRegistry(redis, mapper);
        var service = new DocumentService((EmbeddingStoreRouter) null, null, null, null, registry, null, null, null);
        for (int count : new int[]{100, 1000, 10000}) {
            String tenant = UUID.randomUUID().toString();
            TenantContext.set(new TenantContext.Tenant(tenant, "sample", Set.of("rag")));
            Map<String, String> rows = new HashMap<>();
            for (int i = 0; i < count; i++) {
                String id = "policy-" + i;
                var info = new DocumentInfo(id, tenant, id + ".txt", "text/plain", 512, 2, 1,
                        Instant.ofEpochSecond(1789000000L + i), "policy", false);
                rows.put(id, mapper.writeValueAsString(info));
            }
            redis.opsForHash().putAll("rag:docs:" + tenant, rows);
            if (count == 100) {
                var ids = java.util.stream.IntStream.range(0, 64).mapToObj(i -> "policy-" + i)
                        .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
                measure("versions-serial", ids.size(), () -> {
                    for (String id : ids) {
                        if (registry.get(tenant, id).orElseThrow().version() != 1) throw new AssertionError(id);
                    }
                });
                measure("versions-batch", ids.size(), () -> {
                    var versions = registry.committedVersions(tenant, ids);
                    if (!versions.keySet().equals(ids) || versions.values().stream().anyMatch(v -> v != 1)) {
                        throw new AssertionError("版本批量查询结果错误");
                    }
                });
            }
            Runnable firstPage = () -> {
                var page = service.listPaged(false, 1, 20);
                if (page.total() != count || page.items().size() != 20
                        || !page.items().getFirst().docId().equals("policy-" + (count - 1))) {
                    throw new AssertionError("分页结果不符合预期");
                }
            };
            registry.setPageIndexGeneration("");
            measure("documents-first-page", count, firstPage);
            registry.setPageIndexGeneration("benchmark");
            long start = System.nanoTime();
            firstPage.run();
            System.out.printf(Locale.ROOT, "COLD entries=%d ms=%.2f%n", count, (System.nanoTime() - start) / 1e6);
            measure("documents-indexed-page", count, firstPage);
            var last = service.listPaged(false, Integer.MAX_VALUE, 20);
            if (!last.items().getLast().docId().equals("policy-0") || last.page() != count / 20) {
                throw new AssertionError("跨批次末页不符合预期");
            }
        }
    }

    private static void measure(String scenario, int count, Runnable operation) {
        for (int i = 0; i < 20; i++) {
            operation.run();
        }
        long[] samples = new long[60];
        for (int i = 0; i < samples.length; i++) {
            long start = System.nanoTime();
            operation.run();
            samples[i] = System.nanoTime() - start;
        }
        Arrays.sort(samples);
        System.out.printf(Locale.ROOT, "PERF scenario=%s entries=%d n=60 p50_ms=%.2f p95_ms=%.2f%n",
                scenario, count, samples[29] / 1e6, samples[56] / 1e6);
    }
}
