package com.lrj.platform.eventbus;

import com.lrj.platform.protocol.event.EventTopics;
import com.lrj.platform.protocol.event.WorkflowTerminalMessage;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * KafkaEventPublisherTest：验证 {@link KafkaEventPublisher#publish} 将事件序列化为 JSON、以 tenantId 为 key
 * 发到约定主题，并同步等待 broker ack（{@code send().get()}）；broker 失败时向上抛异常，以便中继层重试。
 */
class KafkaEventPublisherTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private WorkflowTerminalMessage msg() {
        return new WorkflowTerminalMessage(
                "evt-1", WorkflowTerminalMessage.CURRENT_SCHEMA_VERSION, "acme", "inst-9", "chat-3",
                "APPROVED", "COMPLETED", "refund approved",
                Instant.parse("2026-07-07T10:00:00Z"), "trace-abc");
    }

    @Test
    void publishesJsonToTopicKeyedByTenantId_afterBrokerAck() throws Exception {
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        // 同步发布：send().get() 需返回已完成 future（模拟 broker 已 ack）
        when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.<SendResult<String, String>>completedFuture(null));
        KafkaEventPublisher publisher = new KafkaEventPublisher(kafkaTemplate, mapper, Duration.ofSeconds(5));

        WorkflowTerminalMessage msg = msg();
        publisher.publish(EventTopics.WORKFLOW_TERMINAL, msg.tenantId(), msg);

        // 下游仍有 Jackson 2 消费者，直接读取实际交给 broker 的消息而非重新序列化。
        var payload = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(kafkaTemplate).send(eq("platform.workflow.terminal"), eq("acme"), payload.capture());
        var legacy = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        assertThat(legacy.readValue(payload.getValue(), WorkflowTerminalMessage.class)).isEqualTo(msg);
        assertThat(payload.getValue()).contains("2026-07-07T10:00:00Z");
        verify(kafkaTemplate).send(eq("platform.workflow.terminal"), eq("acme"), contains("\"eventId\":\"evt-1\""));
        verify(kafkaTemplate).send(eq("platform.workflow.terminal"), eq("acme"), contains("\"outcome\":\"APPROVED\""));
    }

    @Test
    void prefixesPhysicalTopicWithoutChangingBusinessContract() {
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));
        new KafkaEventPublisher(kafkaTemplate, mapper, Duration.ofSeconds(5), "lc4j.")
                .publish(EventTopics.WORKFLOW_TERMINAL, "acme", msg());
        verify(kafkaTemplate).send(eq("lc4j.platform.workflow.terminal"), eq("acme"), anyString());
    }

    @Test
    void serializationFailureDoesNotReachBroker() {
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        var publisher = new KafkaEventPublisher(kafkaTemplate, mapper, Duration.ofSeconds(5));
        var broken = new Object() {
            public String getValue() {
                throw new IllegalStateException("private data");
            }
        };
        assertThatThrownBy(() -> publisher.publish("fixture", "tenant", broken))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("failed to serialize eventbus payload for topic fixture");
        verifyNoInteractions(kafkaTemplate);
    }

    @Test
    void publishFailure_isPropagatedSoRelayCanRetry() {
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        CompletableFuture<SendResult<String, String>> failed = new CompletableFuture<>();
        failed.completeExceptionally(new RuntimeException("broker down"));
        when(kafkaTemplate.send(anyString(), anyString(), anyString())).thenReturn(failed);
        KafkaEventPublisher publisher = new KafkaEventPublisher(kafkaTemplate, mapper, Duration.ofSeconds(5));

        assertThatThrownBy(() -> publisher.publish(EventTopics.WORKFLOW_TERMINAL, "acme", msg()))
                .isInstanceOf(IllegalStateException.class);
    }
}
