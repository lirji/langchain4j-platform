package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.security.InternalToken;
import com.lrj.platform.security.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** 单线程消费所有者队列。每轮只处理一个快照，租约过期后其他实例可以接管。 */
final class ProfileIndexWorker implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ProfileIndexWorker.class);
    private final JdbcUserProfileStore store;
    private final InternalToken tokens;
    private final String header;
    private final URI endpoint;
    private final ObjectMapper mapper;
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2)).build();
    private final java.util.concurrent.ScheduledExecutorService executor =
            Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("memory-index").daemon().factory());

    ProfileIndexWorker(JdbcUserProfileStore store, InternalToken tokens, String header, String baseUrl, ObjectMapper mapper) {
        this.store = store;
        this.tokens = tokens;
        this.header = header;
        this.endpoint = URI.create(baseUrl.replaceAll("/$", "") + "/internal/memory-index");
        if (endpoint.getHost() == null || !Set.of("http", "https").contains(endpoint.getScheme())
                || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null) {
            throw new IllegalArgumentException("invalid memory index service URL");
        }
        this.mapper = mapper;
        credential("index-preflight", "index-preflight");
    }

    private String credential(String tenant, String user) {
        return tokens.mint(new TenantContext.Tenant(tenant, user, Set.of("memory:index")));
    }

    void start() {
        executor.scheduleWithFixedDelay(this::poll, 0, 500, TimeUnit.MILLISECONDS);
    }

    private record Batch(List<Long> recordIds, List<String> facts) {}

    void poll() {
        try {
            var job = store.claimIndex(System.currentTimeMillis());
            if (job == null) return;
            int status = send(job);
            long now = System.currentTimeMillis();
            long due;
            int failures = 0;
            if (status == 204) {
                // 过期时主动清理，每日再核对存量，处理索引卷丢失等外部变化。
                due = job.rows().stream().map(GovernedProfileStore.Entry::expiresAtEpochMs)
                        .filter(java.util.Objects::nonNull).mapToLong(Long::longValue)
                        .reduce(now + Duration.ofDays(1).toMillis(), Math::min);
            } else if (status == 202) {
                due = now + 1000;
            } else {
                failures = Math.min(10, job.failures() + 1);
                due = now + (1000L << failures);
                LOG.warn("Memory index sync deferred, status={}, failures={}", status, failures);
            }
            if (!store.finishIndex(job, due, failures)) LOG.debug("Memory index snapshot superseded");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException failure) {
            // 数据库故障不能终止整个消费循环。禁止打印包含正文的请求或异常内容。
            LOG.warn("Memory index poll failed: {}", failure.getClass().getSimpleName());
        }
    }

    private int send(JdbcUserProfileStore.IndexJob job) throws InterruptedException {
        var body = new Batch(job.rows().stream().map(GovernedProfileStore.Entry::recordId).toList(),
                job.rows().stream().map(GovernedProfileStore.Entry::text).toList());
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(12))
                .header(header, credential(job.tenant(), job.user())).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body))).build();
        try {
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (java.io.IOException unavailable) {
            return 503;
        }
    }

    /** 停止领取，未确认的任务通过租约恢复。 */
    @Override
    public void close() {
        executor.shutdownNow();
        client.shutdownNow();
    }
}
