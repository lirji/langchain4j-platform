package com.lrj.platform.edge;

import com.lrj.platform.security.InternalSecurityProperties;
import com.lrj.platform.security.InternalToken;
import com.lrj.platform.security.ratelimit.RateLimitProperties;
import com.lrj.platform.security.ratelimit.RateLimiterRegistry.Decision;
import com.lrj.platform.security.ratelimit.RedisRateLimiterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EdgeRateLimitDecisionsTest {
    private final RateLimitProperties props = new RateLimitProperties();
    private final StringRedisTemplate blocking = mock(StringRedisTemplate.class);
    private final ReactiveStringRedisTemplate reactive = mock(ReactiveStringRedisTemplate.class);
    private final RedisRateLimiterRegistry registry = new RedisRateLimiterRegistry(blocking, props, "test:");
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private EdgeRateLimitDecisions decisions(Duration timeout) {
        return new EdgeRateLimitDecisions(registry, reactive, timeout, meters);
    }

    private double fallbacks() {
        return meters.get("edge.rate.limit.redis.fallback").counter().count();
    }

    @Test
    void subscriptionConsumesOnceAndTimeoutCancelsWithoutRetry() {
        var cancelled = new AtomicBoolean();
        var calls = new AtomicInteger();
        when(reactive.execute(any(RedisScript.class), anyList(), anyList())).thenReturn(Flux.defer(() -> {
            calls.incrementAndGet();
            return Flux.never().doOnCancel(() -> cancelled.set(true));
        }));
        var pending = decisions(Duration.ofMillis(50)).consume("acme", "chat");
        assertThat(calls.get()).isZero();
        assertThat(pending.block(Duration.ofSeconds(3))).isEqualTo(new Decision(true, 60, 0, 60));
        assertThat(calls.get()).isOne();
        assertThat(cancelled).isTrue();
        assertThat(fallbacks()).isOne();
        verifyNoInteractions(blocking);
    }

    @Test
    void unavailableAndEmptyRepliesUseTenantQuotaForFallback() {
        props.getOverrides().put("acme", java.util.Map.of("chat", 17));
        when(reactive.execute(any(RedisScript.class), anyList(), anyList()))
                .thenReturn(Flux.error(new IllegalStateException()), Flux.empty(), Flux.just(List.of(1L)));
        var decisions = decisions(Duration.ofSeconds(1));
        for (int i = 0; i < 3; i++) {
            assertThat(decisions.consume("acme", "chat").block()).isEqualTo(new Decision(true, 17, 0, 17));
        }
        assertThat(fallbacks()).isEqualTo(3);
    }

    @Test
    void cancellationDoesNotForwardOrCountAsFailure() {
        when(reactive.execute(any(RedisScript.class), anyList(), anyList())).thenReturn(Flux.never());
        var pending = decisions(Duration.ofSeconds(10)).consume("a", "chat")
                .subscribe(ignored -> org.junit.jupiter.api.Assertions.fail());
        pending.dispose();
        assertThat(fallbacks()).isZero();
    }

    @Test
    void downstreamErrorNeverRetriesOrTriggersRedisFallback() {
        when(reactive.execute(any(RedisScript.class), anyList(), anyList())).thenReturn(Flux.just(List.of(1L, 29L, 0L)));
        var security = new InternalSecurityProperties();
        var filter = new EdgeRateLimitFilter(props, decisions(Duration.ofSeconds(1)), security,
                new InternalToken(security.getJwtSecret(), Duration.ofMinutes(1)));
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/auth/login").build());
        var count = new AtomicInteger();
        var failure = new IllegalStateException("downstream");
        assertThatThrownBy(() -> filter.filter(exchange, request -> {
            count.incrementAndGet();
            return Mono.error(failure);
        }).block()).isSameAs(failure);
        assertThat(count.get()).isOne();
        assertThat(exchange.getResponse().getHeaders().getFirst("X-RateLimit-Remaining")).isEqualTo("29");
        assertThat(fallbacks()).isZero();
    }
}
