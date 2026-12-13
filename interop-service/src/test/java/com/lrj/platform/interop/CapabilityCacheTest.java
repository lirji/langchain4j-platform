package com.lrj.platform.interop;

import com.lrj.platform.protocol.interop.AgentCapabilityRegistry;
import com.lrj.platform.protocol.interop.McpToolDescriptor;
import com.lrj.platform.security.RequestDeadlineContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class CapabilityCacheTest {
    private static final Duration TTL = Duration.ofSeconds(60);
    private static final AgentCapabilityRegistry VALID = new AgentCapabilityRegistry(
            "agent-capability-registry.v1", "a".repeat(64),
            List.of(new McpToolDescriptor("example", "demo", Map.of())));

    @Test
    void redisFailureDoesNotPreventLiveDiscoveryOrCauseBlindWrites() {
        var store = mock(CapabilityRegistryStore.class);
        when(store.snapshot()).thenThrow(new IllegalStateException("offline"));
        var calls = new AtomicInteger();
        var registry = new InteropToolRegistry(() -> {
            calls.incrementAndGet();
            return VALID;
        }, TTL, store);
        assertThat(registry.find("example")).isPresent();
        assertThat(registry.find("example")).isPresent();
        assertThat(calls.get()).isOne();
        verify(store).snapshot();
        verifyNoMoreInteractions(store);
    }

    @Test
    void failedPublicationKeepsValidatedLocalValue() {
        var store = mock(CapabilityRegistryStore.class);
        var empty = new CapabilityRegistryStore.Snapshot(Optional.empty(), 0, "");
        when(store.snapshot()).thenReturn(empty);
        when(store.publish(empty, VALID, TTL.toMillis())).thenThrow(new IllegalStateException("offline"));
        var registry = new InteropToolRegistry(() -> VALID, TTL, store);
        assertThat(registry.find("example")).isPresent();
        assertThat(registry.find("example")).isPresent();
        verify(store).snapshot();
    }

    @Test
    void conflictAndFailedReloadCannotReinstallLosingResponse() {
        var store = mock(CapabilityRegistryStore.class);
        when(store.snapshot()).thenReturn(new CapabilityRegistryStore.Snapshot(Optional.empty(), 0, ""))
                .thenThrow(new IllegalStateException("offline"));
        var registry = new InteropToolRegistry(() -> VALID, TTL, store);
        assertThat(registry.capabilityNames()).containsExactly(InteropToolRegistry.PING_TOOL);
        verify(store, times(2)).snapshot();
    }

    @Test
    void invalidDiscoveryBacksOffWithoutReplacingOrCountingStaleAsFresh() {
        var meters = new SimpleMeterRegistry();
        var store = new InMemoryCapabilityRegistryStore();
        store.save(VALID);
        var calls = new AtomicInteger();
        var registry = new InteropToolRegistry(() -> {
            calls.incrementAndGet();
            return new AgentCapabilityRegistry("invalid", "bad", List.of());
        }, TTL, store, meters);
        assertThat(registry.find("example")).isPresent();
        assertThat(registry.find("example")).isPresent();
        assertThat(calls.get()).isOne();
        assertThat(store.load()).contains(VALID);
        assertThat(meters.get("interop.capability.lookups").tag("source", "fallback").counter().count()).isEqualTo(2);
        assertThat(meters.get("interop.capability.lookups").tag("source", "local").counter().count()).isZero();
    }

    @Test
    void waitingRequestCannotOutliveItsDeadlineOrCancelSharedRefresh() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var registry = new InteropToolRegistry(() -> {
            calls.incrementAndGet();
            started.countDown();
            try {
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException ex) {
                throw new AssertionError(ex);
            }
            return VALID;
        }, TTL);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(registry::tools);
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                RequestDeadlineContext.set(System.currentTimeMillis() + 100);
                assertThatThrownBy(registry::tools).isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode().value()).isEqualTo(504));
            } finally {
                RequestDeadlineContext.clear();
                release.countDown();
            }
            assertThat(first.get(5, TimeUnit.SECONDS)).containsAll(VALID.capabilities());
            assertThat(registry.find("example")).isPresent();
            assertThat(calls.get()).isOne();
        }
    }
}
