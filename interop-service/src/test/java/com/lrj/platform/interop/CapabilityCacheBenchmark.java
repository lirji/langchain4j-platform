package com.lrj.platform.interop;

import com.lrj.platform.protocol.interop.AgentCapabilityRegistry;
import com.lrj.platform.protocol.interop.McpToolDescriptor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** 用隔离 Redis 和固定延迟的发现桩测量请求放大，不调用真实 Agent。 */
@EnabledIfEnvironmentVariable(named = "PERF_REDIS_PORT", matches = "[0-9]+")
class CapabilityCacheBenchmark {
    private static final String TOOL = "platform.agent.run";

    static AgentCapabilityRegistry directory(String name, String revision) {
        return new AgentCapabilityRegistry("agent-capability-registry.v1", revision.repeat(64),
                List.of(new McpToolDescriptor(name, name, Map.of("type", "object"))));
    }

    @Test
    void concurrentColdStart() throws Exception {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("PERF_REDIS_PORT")));
        factory.afterPropertiesSet();
        try (var workers = Executors.newFixedThreadPool(32)) {
            var store = new RedisCapabilityRegistryStore(new StringRedisTemplate(factory),
                    JsonMapper.builder().build(), "bench:" + UUID.randomUUID());
            assertThat(store.load()).isEmpty();
            var meters = new SimpleMeterRegistry();
            var attempts = new AtomicInteger();
            var fresh = directory(TOOL, "a");
            var registry = new InteropToolRegistry(() -> {
                attempts.incrementAndGet();
                try {
                    Thread.sleep(150);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return fresh;
            }, Duration.ofSeconds(60), store, meters);
            var ready = new CountDownLatch(32);
            var start = new CountDownLatch(1);
            var results = new ArrayList<Future<List<String>>>();
            for (int i = 0; i < 32; i++) {
                results.add(workers.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("barrier timeout");
                    return registry.capabilityNames();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (var result : results) {
                assertThat(result.get(10, TimeUnit.SECONDS)).containsExactly(InteropToolRegistry.PING_TOOL, TOOL);
            }
            int cold = attempts.get();
            for (int i = 0; i < 1000; i++) assertThat(registry.find(TOOL)).isPresent();
            System.out.printf("CAPABILITY cold=32 discovery=%d hot=1000 additional=%d%n", cold, attempts.get() - cold);
            assertThat(cold).isOne();
            assertThat(attempts.get()).isOne();
            assertThat(store.load()).contains(fresh);
            assertThat(meters.get("interop.capability.lookups").tag("source", "local").counter().count()).isEqualTo(1031);
            assertThat(meters.get("interop.capability.lookups").tag("source", "live").counter().count()).isOne();
            var restarted = new InteropToolRegistry(() -> {
                throw new AssertionError("shared hit must not call discovery");
            }, Duration.ofSeconds(60), store, meters);
            assertThat(restarted.find(TOOL)).isPresent();
            assertThat(meters.get("interop.capability.lookups").tag("source", "shared").counter().count()).isOne();
        } finally {
            factory.destroy();
        }
    }

    @Test
    void laterResponseCannotOverwriteWinnerOrExtendItsTtl() throws Exception {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("PERF_REDIS_PORT")));
        factory.afterPropertiesSet();
        try {
            var redis = new StringRedisTemplate(factory);
            var mapper = JsonMapper.builder().build();
            String key = "bench:" + UUID.randomUUID();
            var first = new RedisCapabilityRegistryStore(redis, mapper, key);
            var second = new RedisCapabilityRegistryStore(redis, mapper, key);
            var newer = directory("new", "b");
            var older = directory("old", "a");
            // 在第一个实例发现期间，第二个实例已发布。先返回的有效结果获胜。
            var winner = new InteropToolRegistry(() -> newer, Duration.ofSeconds(60), second);
            var slow = new InteropToolRegistry(() -> {
                assertThat(winner.find("new")).isPresent();
                return older;
            }, Duration.ofSeconds(60), first);
            assertThat(slow.capabilityNames()).containsExactly(InteropToolRegistry.PING_TOOL, "new");
            assertThat(first.load()).contains(newer);
            assertThat(first.snapshot().remainingMillis()).isPositive();

            // 模拟旧实例只更新无期限的 v1 JSON，旁键必须失效。
            first.save(older);
            assertThat(second.snapshot().remainingMillis()).isZero();
            assertThat(second.publish(second.snapshot(), newer, 500)).isTrue();
            var refreshed = new AtomicInteger();
            var reader = new InteropToolRegistry(() -> {
                refreshed.incrementAndGet();
                return directory("next", "c");
            }, Duration.ofMinutes(1), first);
            assertThat(reader.find("new")).isPresent();
            assertThat(refreshed.get()).isZero();
            Thread.sleep(550);
            assertThat(second.load()).contains(newer);
            assertThat(reader.find("next")).isPresent();
            assertThat(refreshed.get()).isOne();
            assertThat(second.load().orElseThrow().revision()).isEqualTo("c".repeat(64));

            redis.opsForValue().set(key, "not-json");
            var repair = new InteropToolRegistry(() -> newer, Duration.ofSeconds(60), second);
            assertThat(repair.find("new")).isPresent();
            assertThat(first.load()).contains(newer);
        } finally {
            factory.destroy();
        }
    }
}
