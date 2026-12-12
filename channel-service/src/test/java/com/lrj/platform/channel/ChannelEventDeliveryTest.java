package com.lrj.platform.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lrj.platform.audit.AuditLogger;
import com.lrj.platform.eventbus.InMemoryProcessedEventStore;
import com.lrj.platform.eventbus.ProcessedEventStore;
import com.lrj.platform.protocol.event.AsyncTaskLifecycleMessage;
import com.lrj.platform.protocol.event.WorkflowTerminalMessage;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.util.backoff.FixedBackOff;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChannelEventDeliveryTest {
    private static WorkflowTerminalMessage event(String tenant, String target) {
        return new WorkflowTerminalMessage("workflow:1", 1, tenant, "1", target,
                "approved", "COMPLETED", "done", Instant.now(), "trace");
    }

    private static ChannelCallbackService service(ChannelMessageDispatcher dispatcher) {
        return new ChannelCallbackService(mock(AuditLogger.class), dispatcher, mock(ChannelEventPublisher.class));
    }

    @Test
    void failedDeliveryAndRejectedAddressNeverMarkProcessed() {
        var store = new InMemoryProcessedEventStore();
        var callback = service((id, req) -> ChannelDeliveryResult.failed("private detail"));
        var workflow = new WorkflowTerminalKafkaListener(callback, store, new ObjectMapper());
        var async = new AsyncTaskLifecycleKafkaListener(callback, store, new ObjectMapper());
        var task = new AsyncTaskLifecycleMessage("async:1", 1, "t", "1", "job", "SUCCEEDED",
                Map.of("channel", "feishu", "target", "u1"), null, null, Instant.now(), "trace");
        assertThatThrownBy(() -> workflow.handle(event("t", "feishu:u1"))).hasMessage("CHANNEL_DELIVERY_FAILED");
        assertThatThrownBy(() -> workflow.handle(event("t", "invalid"))).hasMessage("CHANNEL_DELIVERY_REJECTED");
        assertThatThrownBy(() -> async.handle(task)).hasMessage("CHANNEL_DELIVERY_FAILED");
        assertThat(store.isProcessed("workflow:1")).isFalse();
        assertThat(store.isProcessed("async:1")).isFalse();
    }

    @Test
    void confirmationFailureThenReplayKeepsMessageIdentity() {
        var ids = new ArrayList<String>();
        var callback = service((id, req) -> {
            ids.add(id);
            return ChannelDeliveryResult.sent("ok");
        });
        var store = mock(ProcessedEventStore.class);
        when(store.markProcessed("workflow:1")).thenThrow(new IllegalStateException("lost confirmation"))
                .thenReturn(true);
        var listener = new WorkflowTerminalKafkaListener(callback, store, new ObjectMapper());
        assertThatThrownBy(() -> listener.handle(event("a", "webhook:x"))).isInstanceOf(RuntimeException.class);
        listener.handle(event("a", "webhook:x"));
        listener.handle(event("b", "webhook:x"));
        listener.handle(event("a", "webhook:y"));
        assertThat(ids).hasSize(4);
        assertThat(ids.get(0)).isEqualTo(ids.get(1)).isNotEqualTo(ids.get(2)).isNotEqualTo(ids.get(3));
    }

    @Test
    void webhookFailureGoesToRecoveryOnFirstAttemptWithoutAutomaticResend() {
        var client = new RestTemplate();
        var server = MockRestServiceServer.bindTo(client).build();
        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo("http://callback.local"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withServerError());
        var properties = new ChannelProperties();
        properties.setOutboundEnabled(true);
        var store = new InMemoryProcessedEventStore();
        var callback = service(new HttpChannelMessageDispatcher(client, properties, null));
        var listener = new WorkflowTerminalKafkaListener(callback, store, new ObjectMapper());
        var failure = catchThrowableOfType(() -> listener.handle(event("a", "webhook:http://callback.local")),
                DeliveryReviewRequired.class);
        assertThat(failure).hasMessage("CHANNEL_DELIVERY_FAILED");
        var recovered = new ArrayList<Long>();
        var handler = new DefaultErrorHandler((record, ex) -> recovered.add(record.offset()), new FixedBackOff(0, 3));
        new ChannelDeliveryRecoveryConfig(handler);
        var record = new ConsumerRecord<>("workflow", 0, 42L, "a", "payload");
        handler.handleOne(new ListenerExecutionFailedException("listener", failure), record, null, null);
        assertThat(recovered).containsExactly(42L);
        assertThat(store.isProcessed("workflow:1")).isFalse();
        server.verify();
    }
}
