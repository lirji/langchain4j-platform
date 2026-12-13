package com.lrj.platform.interop;

import com.lrj.platform.protocol.interop.AgentCapabilityRegistry;
import com.lrj.platform.protocol.interop.McpToolDescriptor;
import com.lrj.platform.security.RequestDeadlineContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * interop 暴露的 MCP 工具目录。
 *
 * <p>ping 是 interop 本地内建工具（恒在）；agent 工具只来自 AgentScope live capability discovery。
 * TTL 内使用缓存，刷新失败使用 last-known-good；冷启动且 AgentScope 不可达时只暴露 ping，不再在
 * Java 侧复制 AgentScope 的工具描述符。
 */
public class InteropToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(InteropToolRegistry.class);
    private static final Pattern REVISION = Pattern.compile("[0-9a-f]{64}");

    public static final String PING_TOOL = "platform.ping";
    public static final String AGENT_RUN_TOOL = "platform.agent.run";
    public static final String AGENT_RUN_ASYNC_TOOL = "platform.agent.run_async";
    public static final String AGENT_DAG_PLAN_RUN_TOOL = "platform.agent.dag.plan_run";
    public static final String AGENT_DAG_PLAN_RUN_ASYNC_TOOL = "platform.agent.dag.plan_run_async";

    private static final McpToolDescriptor PING = new McpToolDescriptor(
            PING_TOOL, "Returns a deterministic pong response.", Map.of(
            "type", "object",
            "properties", Map.of(
                    "message", Map.of("type", "string"))));

    private final AgentCapabilityClient discoveryClient;
    private final Duration ttl;
    private final CapabilityRegistryStore store;
    private final ReentrantLock refreshLock = new ReentrantLock();
    private volatile Cached cache;
    private final Map<Source, Counter> counters;

    private enum Source {
        LOCAL, SHARED, LIVE, FALLBACK
    }

    /** 无 discovery client 时只暴露 interop 本地工具。 */
    public InteropToolRegistry() {
        this(null, Duration.ofSeconds(60), new InMemoryCapabilityRegistryStore());
    }

    public InteropToolRegistry(AgentCapabilityClient discoveryClient, Duration ttl) {
        this(discoveryClient, ttl, new InMemoryCapabilityRegistryStore());
    }

    public InteropToolRegistry(AgentCapabilityClient discoveryClient,
                               Duration ttl,
                               CapabilityRegistryStore store) {
        this(discoveryClient, ttl, store, null);
    }

    InteropToolRegistry(AgentCapabilityClient discoveryClient, Duration ttl,
                        CapabilityRegistryStore store, MeterRegistry meters) {
        counters = new java.util.EnumMap<>(Source.class);
        if (meters != null) {
            for (Source source : Source.values()) {
                counters.put(source, meters.counter("interop.capability.lookups",
                        "source", source.name().toLowerCase(java.util.Locale.ROOT)));
            }
        }
        this.discoveryClient = discoveryClient;
        this.ttl = (ttl == null || ttl.isNegative() || ttl.isZero()) ? Duration.ofSeconds(60) : ttl;
        this.store = store == null ? new InMemoryCapabilityRegistryStore() : store;
    }

    public List<McpToolDescriptor> tools() {
        List<McpToolDescriptor> all = new ArrayList<>();
        all.add(PING);
        all.addAll(agentTools());
        return List.copyOf(all);
    }

    public Optional<McpToolDescriptor> find(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return tools().stream()
                .filter(tool -> tool.name().equals(name))
                .findFirst();
    }

    public List<String> capabilityNames() {
        return tools().stream()
                .map(McpToolDescriptor::name)
                .toList();
    }

    /** 热路径只读不可变快照，冷启动和过期由单个请求刷新，等待者复查结果。 */
    private List<McpToolDescriptor> agentTools() {
        if (discoveryClient == null) return List.of();
        Cached current = cache;
        if (current != null && current.fresh()) return localHit(current);
        try {
            if (!refreshLock.tryLock(RequestDeadlineContext.remainingMillis(30_000), TimeUnit.MILLISECONDS)) {
                RequestDeadlineContext.requireActive();
                return record(Source.FALLBACK, fallback(cache));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return record(Source.FALLBACK, fallback(cache));
        }
        try {
            RequestDeadlineContext.requireActive();
            current = cache;
            if (current != null && current.fresh()) return localHit(current);
            Cached updated = refresh(current);
            cache = updated;
            return record(updated.source(), updated.tools());
        } finally {
            refreshLock.unlock();
        }
    }

    private List<McpToolDescriptor> localHit(Cached current) {
        // 退避窗口内的旧目录或空目录不计入有效命中率。
        return record(current.source() == Source.FALLBACK ? Source.FALLBACK : Source.LOCAL, current.tools());
    }

    private List<McpToolDescriptor> record(Source source, List<McpToolDescriptor> tools) {
        Counter counter = counters.get(source);
        if (counter != null) counter.increment();
        return tools;
    }

    /** L2 只继承剩余时间，读取和传输耗时也计入预算，避免多次重启延长陈旧数据寿命。 */
    private Cached refresh(Cached current) {
        long start = System.nanoTime();
        CapabilityRegistryStore.Snapshot observed = null;
        List<McpToolDescriptor> previous = fallback(current);
        try {
            observed = store.snapshot();
            var persisted = observed.registry().filter(InteropToolRegistry::validRegistry);
            if (persisted.isPresent()) {
                var shared = shared(start, observed, persisted.get());
                if (shared.fresh()) return shared;
                if (previous.isEmpty()) previous = shared.tools();
            }
        } catch (RuntimeException unavailable) {
            log.warn("capability snapshot unavailable; using live discovery");
        }

        RequestDeadlineContext.requireActive();
        AgentCapabilityRegistry fresh;
        try {
            fresh = discoveryClient.discoverRegistry();
        } catch (RuntimeException unavailable) {
            log.debug("agent capability discovery unavailable");
            return retryLater(previous);
        }
        if (!validRegistry(fresh)) return retryLater(previous);
        Cached local = new Cached(System.nanoTime() + ttl.toNanos(), fresh.capabilities(), Source.LIVE);
        // Redis 读失败时没有比较依据，只更新本地。写失败也不丢弃已校验的在线结果。
        if (observed == null) return local;
        try {
            if (store.publish(observed, fresh, ttl.toMillis())) return local;
        } catch (RuntimeException unavailable) {
            log.warn("capability publication unavailable; serving local discovery");
            return local;
        }
        // 已知发布冲突时不能把迟到的发现结果放入 L1，即使重新读取胜出版本失败。
        long reload = System.nanoTime();
        try {
            var winner = store.snapshot();
            var valid = winner.registry().filter(InteropToolRegistry::validRegistry);
            if (valid.isPresent()) {
                var updated = shared(reload, winner, valid.get());
                return updated.fresh() ? updated : retryLater(updated.tools());
            }
        } catch (RuntimeException unavailable) {
            log.warn("capability publication conflict; shared snapshot unavailable");
        }
        return retryLater(List.of());
    }

    private Cached shared(long start, CapabilityRegistryStore.Snapshot snapshot, AgentCapabilityRegistry registry) {
        long remaining = TimeUnit.MILLISECONDS.toNanos(snapshot.remainingMillis());
        return new Cached(start + Math.min(ttl.toNanos(), remaining), registry.capabilities(), Source.SHARED);
    }

    /** 故障期间最多一秒后重试，不把失败或空目录写回 Redis。 */
    private Cached retryLater(List<McpToolDescriptor> previous) {
        return new Cached(System.nanoTime() + Math.min(ttl.toNanos(), TimeUnit.SECONDS.toNanos(1)), previous, Source.FALLBACK);
    }

    private static List<McpToolDescriptor> fallback(Cached current) {
        return current == null ? List.of() : current.tools();
    }

    private static boolean validRegistry(AgentCapabilityRegistry registry) {
        if (registry == null
                || !"agent-capability-registry.v1".equals(registry.schemaVersion())
                || registry.revision() == null
                || !REVISION.matcher(registry.revision()).matches()
                || registry.capabilities() == null
                || registry.capabilities().isEmpty()) {
            return false;
        }
        Set<String> names = new HashSet<>();
        for (McpToolDescriptor descriptor : registry.capabilities()) {
            if (descriptor == null || descriptor.name() == null || descriptor.name().isBlank()
                    || !names.add(descriptor.name())) {
                return false;
            }
        }
        return true;
    }

    private record Cached(long expiresAt, List<McpToolDescriptor> tools, Source source) {
        boolean fresh() {
            return expiresAt - System.nanoTime() > 0;
        }
    }
}
