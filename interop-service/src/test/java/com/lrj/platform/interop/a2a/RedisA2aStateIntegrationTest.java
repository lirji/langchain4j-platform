package com.lrj.platform.interop.a2a;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** 仅在显式启用时向本机 Redis 的随机测试键写入虚构上下文，验证跨副本版本竞争。 */
@EnabledIfEnvironmentVariable(named = "A2A_REDIS_TEST", matches = "true")
class RedisA2aStateIntegrationTest {
    @Test
    void competingReplicasUpdateLegacyRecordOnlyOnce() throws Exception {
        var config = new RedisStandaloneConfiguration("127.0.0.1", Integer.getInteger("test.redis.port", 46379));
        config.setUsername("lc4j");
        config.setPassword(System.getenv("LC4J_REDIS_PASSWORD"));
        var factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        factory.start();
        var redis = new StringRedisTemplate(factory);
        String namespace = "lc4j:a2a-it:" + UUID.randomUUID();
        String key = namespace + ":tenant:task";
        try {
            var legacy = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
            var initial = context(1, "initial");
            redis.opsForValue().set(key, legacy.writeValueAsString(initial), Duration.ofMinutes(5));
            var first = new RedisA2aStateRepository(redis, JsonMapper.builder().build(), namespace);
            var second = new RedisA2aStateRepository(redis, JsonMapper.builder().build(), namespace);
            assertThat(first.get("tenant", "task")).contains(initial);
            assertThat(second.get("other", "task")).isEmpty();
            var left = context(2, "left");
            var right = context(2, "right");
            var barrier = new CyclicBarrier(2);
            try (var pool = Executors.newFixedThreadPool(2)) {
                var a = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return first.compareAndSet(left, 1L);
                });
                var b = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return second.compareAndSet(right, 1L);
                });
                boolean won = a.get(10, TimeUnit.SECONDS);
                assertThat(b.get(10, TimeUnit.SECONDS)).isNotEqualTo(won);
                assertThat(first.compareAndSet(initial, 1L)).isFalse();
                var stored = legacy.readValue(redis.opsForValue().get(key), A2aTaskContextRecord.class);
                assertThat(stored).isEqualTo(won ? left : right);
                assertThat(redis.getExpire(key)).isBetween(1L, 120L);
            }
        } finally {
            try { redis.delete(key); } finally { factory.destroy(); }
        }
    }

    private static A2aTaskContextRecord context(long revision, String messageId) {
        Instant now = Instant.now();
        return new A2aTaskContextRecord("v1", revision, "tenant", "reader", "task",
                "context", "chat", messageId, null, "fixture-ciphertext", "push", now, now, now.plusSeconds(120));
    }
}
