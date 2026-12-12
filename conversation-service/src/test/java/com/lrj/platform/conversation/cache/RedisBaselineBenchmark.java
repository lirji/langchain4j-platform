package com.lrj.platform.conversation.cache;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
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
            connection.destroy();
        }
    }

    private void run(StringRedisTemplate redis, JsonMapper mapper) {
        var model = new HashSemanticCacheEmbedder();
        var store = new RedisSemanticCacheStore(redis, mapper, Duration.ZERO, 1000);
        for (int count : new int[]{10, 100, 1000}) {
            String tenant = UUID.randomUUID().toString();
            for (int i = 0; i < count; i++) {
                String question = "问题" + i;
                store.put(tenant, new SemanticCacheEntry(question, model.embed(question), "示例".repeat(160)));
            }
            float[] vector = model.embed("问题1");
            measure("semantic-scan", count, () -> store.findNearest(tenant, vector).orElseThrow());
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
