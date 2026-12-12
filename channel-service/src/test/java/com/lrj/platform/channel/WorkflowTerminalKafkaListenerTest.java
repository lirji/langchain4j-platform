package com.lrj.platform.channel;

import tools.jackson.databind.ObjectMapper;
import com.lrj.platform.eventbus.InMemoryProcessedEventStore;
import com.lrj.platform.protocol.channel.ChannelCallbackRequest;
import com.lrj.platform.protocol.event.WorkflowTerminalMessage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 纯 POJO：工作流终态监听器把消息映射为回调请求并调 {@link ChannelCallbackService}，
 * 且经 {@link InMemoryProcessedEventStore} 对同一 eventId 去重（二次投递 no-op）。
 */
class WorkflowTerminalKafkaListenerTest {

    // 用旧版生产者生成载荷，验证升级后仍可回放历史事件。
    private final com.fasterxml.jackson.databind.ObjectMapper legacy =
            new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
    private final ObjectMapper mapper = new ObjectMapper();

    private static WorkflowTerminalMessage message() {
        return new WorkflowTerminalMessage("workflow:inst-9", 1, "acme", "inst-9",
                "feishu:u1", "granted", "COMPLETED", "refund approved", Instant.now(), "trace-1");
    }

    @Test
    void mapsMessageToCallbackAndDispatches() {
        ChannelCallbackService callbackService = mock(ChannelCallbackService.class);
        WorkflowTerminalKafkaListener listener =
                new WorkflowTerminalKafkaListener(callbackService, new InMemoryProcessedEventStore(), mapper);

        listener.handle(message());

        ArgumentCaptor<ChannelCallbackRequest> req = ArgumentCaptor.forClass(ChannelCallbackRequest.class);
        verify(callbackService).deliverEvent(req.capture(), eq("acme"), eq("workflow:inst-9"));
        assertThat(req.getValue().channel()).isEqualTo("feishu");
        assertThat(req.getValue().target()).isEqualTo("u1");
        assertThat(req.getValue().message()).isEqualTo("refund approved");
        assertThat(req.getValue().status()).isEqualTo("COMPLETED");
        assertThat(req.getValue().sourceId()).isEqualTo("inst-9");
    }

    @Test
    void deduplicatesSameEventId() {
        ChannelCallbackService callbackService = mock(ChannelCallbackService.class);
        InMemoryProcessedEventStore store = new InMemoryProcessedEventStore();
        WorkflowTerminalKafkaListener listener =
                new WorkflowTerminalKafkaListener(callbackService, store, mapper);

        listener.handle(message());
        listener.handle(message());

        verify(callbackService, times(1)).deliverEvent(org.mockito.ArgumentMatchers.any(), eq("acme"), eq("workflow:inst-9"));
    }

    @Test
    void callbackFailure_isNotMarked_soRedeliveryRetriesAndDoesNotLose() {
        ChannelCallbackService callbackService = mock(ChannelCallbackService.class);
        InMemoryProcessedEventStore store = new InMemoryProcessedEventStore();
        WorkflowTerminalKafkaListener listener =
                new WorkflowTerminalKafkaListener(callbackService, store, mapper);
        org.mockito.Mockito.doThrow(new RuntimeException("push failed")).doNothing()
                .when(callbackService).deliverEvent(org.mockito.ArgumentMatchers.any(), eq("acme"), eq("workflow:inst-9"));

        // 首次：回推抛异常 → 不标记（对应 Kafka 重投而非跳过）
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> listener.handle(message()))
                .isInstanceOf(RuntimeException.class);
        assertThat(store.isProcessed("workflow:inst-9")).isFalse();
        // 重投：因未标记，再次处理（这次成功，标记）——不丢
        listener.handle(message());
        assertThat(store.isProcessed("workflow:inst-9")).isTrue();
        // 再重投：已完成 → 去重跳过
        listener.handle(message());

        verify(callbackService, times(2)).deliverEvent(org.mockito.ArgumentMatchers.any(), eq("acme"), eq("workflow:inst-9"));
    }

    @Test
    void deserializesJsonPayload() throws Exception {
        ChannelCallbackService callbackService = mock(ChannelCallbackService.class);
        WorkflowTerminalKafkaListener listener =
                new WorkflowTerminalKafkaListener(callbackService, new InMemoryProcessedEventStore(), mapper);

        listener.onMessage(legacy.writeValueAsString(message()));

        verify(callbackService).deliverEvent(org.mockito.ArgumentMatchers.any(), eq("acme"), eq("workflow:inst-9"));
    }
}
