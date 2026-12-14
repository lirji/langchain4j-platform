package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.migrations.SchemaMigrationRunner;
import com.lrj.platform.migrations.SchemaName;
import com.lrj.platform.security.InternalToken;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** 队列是全局消费入口，必须使用空的独立测试库。 */
class ProfileIndexWorkerTest {
    private final String tenant = UUID.randomUUID().toString();
    private DriverManagerDataSource source;

    @BeforeEach
    void prepare() {
        source = new DriverManagerDataSource(System.getenv().getOrDefault("INDEX_TEST_DB_URL",
                "jdbc:h2:mem:index_" + tenant + ";MODE=MySQL;DB_CLOSE_DELAY=-1"),
                System.getenv().getOrDefault("INDEX_TEST_DB_USER", "sa"),
                System.getenv().getOrDefault("INDEX_TEST_DB_PASSWORD", ""));
        SchemaMigrationRunner.migrate(source, SchemaName.CONVERSATION);
    }

    private static MemoryItem item(String id, String text, long time) {
        return new MemoryItem(id, text, "preference", time, "chat-1");
    }

    @Test
    void sendOnlyApprovedFactsThenReconcileEmptySnapshot() throws Exception {
        var store = new JdbcUserProfileStore(source, 50);
        var tokens = new InternalToken(UUID.randomUUID().toString(), Duration.ofSeconds(60));
        var mapper = new ObjectMapper();
        var body = new AtomicReference<String>();
        var jwt = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 1);
        server.createContext("/internal/memory-index", exchange -> {
            try (exchange) {
                jwt.set(exchange.getRequestHeaders().getFirst("X-Internal-Token"));
                body.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try (var worker = new ProfileIndexWorker(store, tokens, "X-Internal-Token",
                "http://127.0.0.1:" + server.getAddress().getPort(), mapper)) {
            store.offer(tenant, "alice", item("x", "确认前不可见", 1), 0);
            worker.poll();
            assertThat(jwt.get()).isNull();
            long id = store.snapshot(tenant, "alice").items().getFirst().recordId();
            store.decide(tenant, "alice", id, new GovernedProfileStore.Decision(
                    0L, GovernedProfileStore.Action.APPROVE, null, null, null));
            worker.poll();
            var identity = tokens.verify(jwt.get());
            assertThat(identity.tenantId()).isEqualTo(tenant);
            assertThat(identity.userId()).isEqualTo("alice");
            assertThat(identity.scopes()).containsExactly("memory:index");
            assertThat(mapper.readTree(body.get()).get("recordIds").get(0).asLong()).isEqualTo(id);
            assertThat(body.get()).contains("确认前不可见");
            store.clear(tenant, "alice");
            worker.poll();
            assertThat(mapper.readTree(body.get()).get("facts").size()).isZero();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void expiredLeaseIsReclaimedAndLateCompletionCannotWin() {
        var store = new JdbcUserProfileStore(source, 50);
        store.add(tenant, "alice", item("a", "偏好", 1));
        long now = System.currentTimeMillis();
        var first = store.claimIndex(now);
        var second = store.claimIndex(now + 31000);
        assertThat(second.revision()).isGreaterThan(first.revision());
        assertThat(store.finishIndex(first, now, 0)).isFalse();
        assertThat(store.finishIndex(second, now + 120000, 1)).isTrue();
        assertThat(store.claimIndex(now + 32000)).isNull();
    }

    @Test
    void staleLeaseCannotAcknowledgeConcurrentForget() {
        var store = new JdbcUserProfileStore(source, 50);
        store.add(tenant, "alice", item("a", "偏好", 1));
        long now = System.currentTimeMillis();
        var job = store.claimIndex(now);
        assertThat(job).isNotNull();
        assertThat(store.claimIndex(now)).isNull();
        store.clear(tenant, "alice");
        assertThat(store.finishIndex(job, now + 60000, 0)).isFalse();
        var next = store.claimIndex(now + 31000);
        assertThat(next).isNotNull();
        assertThat(next.rows()).isEmpty();
        assertThat(store.finishIndex(next, now + 60000, 0)).isTrue();
        assertThat(store.claimIndex(now + 32000)).isNull();
    }
}
