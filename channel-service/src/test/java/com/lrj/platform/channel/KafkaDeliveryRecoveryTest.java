package com.lrj.platform.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lrj.platform.audit.AuditLogger;
import com.lrj.platform.eventbus.JdbcProcessedEventStore;
import com.lrj.platform.protocol.event.WorkflowTerminalMessage;
import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.web.client.RestTemplate;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 仅由隔离脚本启用。真实 HTTP 成功后模拟消费者退出，原偏移量未提交。 */
@EnabledIfEnvironmentVariable(named = "CHANNEL_DELIVERY_TEST_BROKER", matches = "127\\.0\\.0\\.1:[0-9]+")
class KafkaDeliveryRecoveryTest {
    @ParameterizedTest
    @ValueSource(strings = {"none", "lz4"})
    void uncommittedOffsetAfterSuccessfulWebhookDoesNotResend(String compression) throws Exception {
        assertThat(System.getenv("CHANNEL_DELIVERY_TEST_DB_URL")).isNotBlank();
        var ds = OutboundDeliveryJournalTest.database();
        var json = new ObjectMapper().findAndRegisterModules();
        String tenant = "t-" + compression;
        String topic = "recovery-" + UUID.randomUUID();
        String broker = System.getenv("CHANNEL_DELIVERY_TEST_BROKER");
        var partition = new TopicPartition(topic, 0);
        var seen = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                seen.add(json.readTree(exchange.getRequestBody()).get("messageId").asText());
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try {
            var message = new WorkflowTerminalMessage("workflow:" + compression, 1, tenant, "1",
                    "webhook:http://127.0.0.1:" + server.getAddress().getPort() + "/",
                    "ok", "COMPLETED", "done", Instant.now(), "trace-it");
            try (var producer = new KafkaProducer<String, String>(Map.of("bootstrap.servers", broker,
                    "compression.type", compression),
                    new StringSerializer(), new StringSerializer())) {
                producer.send(new ProducerRecord<>(topic, 0, tenant, json.writeValueAsString(message)))
                        .get(30, TimeUnit.SECONDS);
            }
            var properties = new ChannelProperties();
            properties.setOutboundEnabled(true);
            var http = new HttpChannelMessageDispatcher(new RestTemplate(), properties, null);
            for (int phase = 0; phase < 3; phase++) {
                boolean crash = phase == 0;
                var callbacks = new ChannelCallbackService(mock(AuditLogger.class), (id, req) -> {
                    var result = http.dispatch(id, req);
                    if (crash) throw new AssertionError("crash after HTTP");
                    return result;
                }, mock(ChannelEventPublisher.class));
                var journal = new OutboundDeliveryJournal(ds, callbacks);
                var listener = new WorkflowTerminalKafkaListener(callbacks, new JdbcProcessedEventStore(ds), json, journal);
                try (var consumer = new KafkaConsumer<String, String>(Map.of("bootstrap.servers", broker,
                        "group.id", topic, "enable.auto.commit", false, "auto.offset.reset", "earliest"),
                        new StringDeserializer(), new StringDeserializer())) {
                    consumer.assign(List.of(partition));
                    var record = consumer.poll(Duration.ofSeconds(20)).iterator().next();
                    assertThat(record.offset()).isZero();
                    if (crash) {
                        assertThatThrownBy(() -> listener.onMessage(record.value())).hasMessage("crash after HTTP");
                    } else if (phase == 1) {
                        assertThatThrownBy(() -> listener.onMessage(record.value())).hasMessage("CHANNEL_DELIVERY_UNCONFIRMED");
                        var row = journal.list(tenant, "SENDING", 1).getFirst();
                        assertThat(seen).containsExactly(row.messageId());
                        assertThat(journal.review(tenant, row.deliveryKey(), 1, true, "ops", "IT-1")).isTrue();
                    } else {
                        listener.onMessage(record.value());
                        consumer.commitSync();
                        assertThat(journal.list(tenant, "SENT", 1).getFirst().traceId()).isEqualTo("trace-it");
                    }
                }
            }
            assertThat(seen).hasSize(1);
        } finally {
            server.stop(0);
        }
    }
}
