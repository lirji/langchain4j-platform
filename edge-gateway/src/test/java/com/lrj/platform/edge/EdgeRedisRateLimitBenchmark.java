package com.lrj.platform.edge;

import com.lrj.platform.security.InternalSecurityProperties;
import com.lrj.platform.security.InternalToken;
import com.lrj.platform.security.ratelimit.RateLimitProperties;
import com.lrj.platform.security.ratelimit.RedisRateLimiterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** 独立 Redis 上比较单事件循环过滤器吞吐和同步占用，不包含 HTTP 或下游服务。 */
@EnabledIfEnvironmentVariable(named = "PERF_REDIS_PORT", matches = "[0-9]+")
class EdgeRedisRateLimitBenchmark {
    @Test
    void compare() throws InterruptedException {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("PERF_REDIS_PORT")));
        factory.afterPropertiesSet();
        try {
            var props = new RateLimitProperties();
            var security = new InternalSecurityProperties();
            var tokens = new InternalToken(security.getJwtSecret(), Duration.ofMinutes(5));
            var registry = new RedisRateLimiterRegistry(new StringRedisTemplate(factory), props, UUID.randomUUID() + ":");
            var metrics = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
            var decisions = new EdgeRateLimitDecisions(registry, new ReactiveStringRedisTemplate(factory),
                    Duration.ofSeconds(1), metrics);
            var filter = new EdgeRateLimitFilter(props, decisions, security, tokens);
            props.getDefaults().put(EdgeOpenPaths.FAMILY_AUTH, 100000);
            // 对照组在同一事件循环订阅同步客户端，使用同一 Lua、连接工厂和响应处理。
            var sync = new EdgeRateLimitFilter(props,
                    new EdgeRateLimitDecisions(registry::tryConsume, null, Duration.ofSeconds(1), metrics),
                    security, tokens);
            run("sync", sync, 64, 64);
            run("reactive", filter, 64, 64);
            run("sync", sync, 512, 512);
            run("reactive", filter, 512, 512);
            props.getDefaults().put(EdgeOpenPaths.FAMILY_AUTH, 5);
            run("reactive", filter, 64, 5);
            // 同步读取同一桶也必须拒绝，证明新旧实例共享扣减。
            assertThat(registry.tryConsume("ip:" + EdgeRateLimitFilter.UNKNOWN_CLIENT, EdgeOpenPaths.FAMILY_AUTH).allowed()).isFalse();
            assertThat(metrics.get("edge.rate.limit.redis.fallback").counter().count()).isZero();
        } finally {
            factory.destroy();
        }
    }

    private void run(String mode, EdgeRateLimitFilter filter, int count, int expected) throws InterruptedException {
        var loop = Schedulers.newSingle("gateway-benchmark");
        try {
            var passed = new AtomicInteger();
            var rejected = new AtomicInteger();
            long[] delay = new long[count];
            var probes = new CountDownLatch(count);
            var requests = Flux.range(0, count).map(i ->
                    MockServerWebExchange.from(MockServerHttpRequest.post("/auth/login").build())).collectList().block();
            long start = System.nanoTime();
            Flux.range(0, count).flatMap(i -> Mono.defer(() -> {
                var exchange = requests.get(i);
                long enter = System.nanoTime();
                loop.schedule(() -> {
                    delay[i] = System.nanoTime() - enter;
                    probes.countDown();
                });
                var result = filter.filter(exchange, ignored -> {
                    passed.incrementAndGet();
                    return Mono.empty();
                });
                return result.doOnSuccess(ignored -> {
                    if (exchange.getResponse().getStatusCode() == HttpStatus.TOO_MANY_REQUESTS) {
                        assertThat(exchange.getResponse().getHeaders().getFirst("Retry-After")).isNotBlank();
                        rejected.incrementAndGet();
                    }
                });
            }).subscribeOn(loop), 32).then().block(Duration.ofSeconds(60));
            long elapsed = System.nanoTime() - start;
            assertThat(probes.await(5, TimeUnit.SECONDS)).isTrue();
            Arrays.sort(delay);
            assertThat(passed.get()).isEqualTo(expected);
            assertThat(rejected.get()).isEqualTo(count - expected);
            System.out.printf(Locale.ROOT, "GATEWAY mode=%s n=%d passed=%d ops_s=%.1f loop_probe_p95_us=%.1f%n",
                    mode, count, expected, count * 1e9 / elapsed, delay[(int) Math.ceil(count * 0.95) - 1] / 1e3);
        } finally {
            loop.dispose();
        }
    }
}
