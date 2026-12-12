package com.lrj.platform.channel;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.security.MessageDigest;
import com.lrj.platform.channel.mapper.OutboundDeliveryMapper;
import com.lrj.platform.persistence.PlusMapperFactory;
import com.lrj.platform.audit.AuditLogger;
import com.lrj.platform.migrations.SchemaMigrationRunner;
import com.lrj.platform.migrations.SchemaName;
import com.lrj.platform.protocol.channel.ChannelCallbackRequest;
import com.lrj.platform.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class OutboundDeliveryJournalTest {
    private DataSource ds;
    private final String tenant = "Tenant-" + UUID.randomUUID();
    private final AtomicInteger sent = new AtomicInteger();
    private final ChannelCallbackRequest request = new ChannelCallbackRequest(
            "workflow", "1", "ok", "webhook", "private-target", "private-text", Map.of());

    static DataSource database() {
        String url = System.getenv("CHANNEL_DELIVERY_TEST_DB_URL");
        if (url != null && !url.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/lc4j_delivery_it_[a-z0-9_]+")) {
            throw new IllegalArgumentException("isolated local database required");
        }
        var source = url == null
                ? new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "")
                : new DriverManagerDataSource(url, "delivery_it", System.getenv("CHANNEL_DELIVERY_TEST_DB_PASSWORD"));
        SchemaMigrationRunner.migrate(source, SchemaName.CHANNEL);
        return source;
    }

    @BeforeEach
    void setup() {
        ds = database();
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    private OutboundDeliveryJournal journal(ChannelMessageDispatcher dispatcher) {
        return new OutboundDeliveryJournal(ds, new ChannelCallbackService(mock(AuditLogger.class),
                dispatcher, mock(ChannelEventPublisher.class)));
    }

    @Test
    void replayOfLegacySentPayloadDoesNotConflictOrSendAgain() throws Exception {
        var legacy = new com.fasterxml.jackson.databind.ObjectMapper()
                .enable(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        var payload = new ChannelCallbackRequest("workflow", "1", "ok", "webhook", "room/1",
                "已完成🙂", Map.of("z", 1, "a", Map.of("x", "a/b", "v", true)));
        var db = PlusMapperFactory.create(ds,
                OutboundDeliveryMapper.class);
        String owner = sha256(tenant);
        String key = sha256(owner + "legacy");
        var row = new OutboundDeliveryMapper.Entry(key,
                sha256(legacy.writeValueAsString(payload)), ChannelCallbackService.messageId(payload, tenant, "legacy"),
                null, "SENDING", 1, System.currentTimeMillis());
        assertThat(db.insert(owner, row)).isOne();
        assertThat(db.finish(owner, key, 1, "SENT", System.currentTimeMillis())).isOne();
        journal((id, req) -> { throw new AssertionError("历史投递不应再次发送"); })
                .deliver(payload, tenant, "legacy", "trace");
    }

    private static String sha256(String input) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(input.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void twoIndependentConsumersOnlySendOnceAndConflictingPayloadCannotPass() throws Exception {
        var barrier = new CyclicBarrier(2);
        ChannelMessageDispatcher dispatcher = (id, req) -> {
            sent.incrementAndGet();
            return ChannelDeliveryResult.sent("ok");
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var jobs = List.of(journal(dispatcher), journal(dispatcher)).stream().map(j -> pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                try {
                    j.deliver(request, tenant, "one", "trace");
                } catch (DeliveryReviewRequired e) {
                    assertThat(e).hasMessage("CHANNEL_DELIVERY_UNCONFIRMED");
                }
                return true;
            })).toList();
            for (var job : jobs) assertThat(job.get(15, TimeUnit.SECONDS)).isTrue();
        }
        var restored = journal(dispatcher);
        restored.deliver(request, tenant, "one", "other-trace");
        assertThat(sent).hasValue(1);
        var changed = new ChannelCallbackRequest("workflow", "1", "ok", "webhook", "other", "private-text", Map.of());
        assertThatThrownBy(() -> restored.deliver(changed, tenant, "one", null)).hasMessage("CHANNEL_DELIVERY_CONFLICT");
        restored.deliver(request, tenant.toLowerCase(), "one", "trace");
        assertThat(sent).hasValue(2);
        assertThat(restored.list(tenant, "SENT", 10)).hasSize(1);
    }

    @Test
    void onlyAdminWithMatchingTenantAndAttemptCanPermitOneReplay() {
        var ids = new CopyOnWriteArrayList<String>();
        var journal = journal((id, req) -> {
            ids.add(id);
            return ids.size() < 3 ? ChannelDeliveryResult.failed("private") : ChannelDeliveryResult.sent("ok");
        });
        assertThatThrownBy(() -> journal.deliver(request, tenant, "one", null)).hasMessage("CHANNEL_DELIVERY_FAILED");
        var row = journal.list(tenant, "UNKNOWN", 10).getFirst();
        var controller = new OutboundDeliveryController(journal);
        var input = new OutboundDeliveryController.Review(1, false, "OPS-1");
        String key = row.deliveryKey();
        assertThat(controller.review(key, input).getStatusCode().value()).isEqualTo(403);
        TenantContext.set(new TenantContext.Tenant("other", "ops", Set.of("channel.admin")));
        assertThat(controller.review(key, input).getStatusCode().value()).isEqualTo(409);
        TenantContext.set(new TenantContext.Tenant(tenant, "ops", Set.of("channel.admin")));
        assertThat(controller.list("UNKNOWN", 50).getBody().toString()).contains(key).doesNotContain("private", row.payloadHash());
        assertThat(controller.review(key, new OutboundDeliveryController.Review(1, null, "OPS-1"))
                .getStatusCode().value()).isEqualTo(400);
        assertThat(controller.review(key, input).getStatusCode().value()).isEqualTo(204);
        assertThat(ids).hasSize(1);
        assertThatThrownBy(() -> journal.deliver(request, tenant, "one", null)).hasMessage("CHANNEL_DELIVERY_FAILED");
        assertThat(controller.review(key, input).getStatusCode().value()).isEqualTo(409);
        assertThat(journal.review(tenant, key, 2, false, "ops", "OPS-2")).isTrue();
        journal.deliver(request, tenant, "one", null);
        journal.deliver(request, tenant, "one", null);
        assertThat(ids).containsExactly(row.messageId(), row.messageId(), row.messageId());
    }

    @Test
    void restartAfterSideEffectCannotReclaimSending() {
        var before = journal((id, req) -> {
            sent.incrementAndGet();
            throw new AssertionError("simulated process exit");
        });
        assertThatThrownBy(() -> before.deliver(request, tenant, "one", "trace")).isInstanceOf(AssertionError.class);
        var after = journal((id, req) -> { throw new AssertionError("second delivery"); });
        assertThatThrownBy(() -> after.deliver(request, tenant, "one", "trace")).hasMessage("CHANNEL_DELIVERY_UNCONFIRMED");
        var row = after.list(tenant, "SENDING", 1).getFirst();
        assertThat(after.review(tenant, row.deliveryKey(), 1, false, "ops", "OPS-3")).isFalse();
        assertThat(after.review(tenant, row.deliveryKey(), 1, true, "ops", "OPS-4")).isTrue();
        after.deliver(request, tenant, "one", "trace");
        assertThat(sent).hasValue(1);
    }
}
