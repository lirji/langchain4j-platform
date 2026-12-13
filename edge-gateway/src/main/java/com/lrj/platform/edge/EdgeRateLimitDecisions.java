package com.lrj.platform.edge;

import com.lrj.platform.security.ratelimit.RateLimiterRegistry;
import com.lrj.platform.security.ratelimit.RateLimiterRegistry.Decision;
import com.lrj.platform.security.ratelimit.RedisRateLimiterRegistry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;

/** 网关专用限流适配器。保留本地桶，Redis 等待不占用请求事件循环。 */
@Component
final class EdgeRateLimitDecisions {
    private final RateLimiterRegistry registry;
    private final ReactiveStringRedisTemplate redis;
    private final Duration timeout;
    private final Counter fallback;

    EdgeRateLimitDecisions(RateLimiterRegistry registry, @Nullable ReactiveStringRedisTemplate redis,
                           @Value("${app.rate-limit.redis-decision-timeout:1s}") Duration timeout,
                           MeterRegistry meters) {
        if (registry instanceof RedisRateLimiterRegistry && redis == null) {
            throw new IllegalStateException("Redis 限流需要响应式 Redis 客户端");
        }
        if (!timeout.isPositive()) throw new IllegalArgumentException("限流超时必须为正数");
        this.registry = registry;
        this.redis = redis;
        this.timeout = timeout;
        this.fallback = meters.counter("edge.rate.limit.redis.fallback");
    }

    /** 订阅后再生成时间戳。超时无法判断服务端是否已经扣减，禁止重试。 */
    Mono<Decision> consume(String subject, String family) {
        if (!(registry instanceof RedisRateLimiterRegistry remote)) {
            return Mono.fromSupplier(() -> registry.tryConsume(subject, family));
        }
        return Mono.defer(() -> {
            var bucket = remote.bucket(subject, family);
            return Mono.defer(() -> redis.execute(bucket.script(), List.of(bucket.key()), bucket.arguments()).single())
                    .map(bucket::decode)
                    .timeout(timeout)
                    .onErrorResume(error -> {
                        fallback.increment();
                        return Mono.just(bucket.failOpen());
                    });
        });
    }
}
