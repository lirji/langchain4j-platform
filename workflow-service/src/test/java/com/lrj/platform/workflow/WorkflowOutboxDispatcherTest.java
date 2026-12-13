package com.lrj.platform.workflow;

import tools.jackson.databind.ObjectMapper;
import com.lrj.platform.audit.AuditLogger;
import com.lrj.platform.security.InternalSecurityProperties;
import com.lrj.platform.security.OutboundCallbackPolicy;
import com.lrj.platform.security.OutboundWebhookSigner;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkflowOutboxDispatcherTest {

    private static final String SECRET =
            "test-workflow-webhook-signing-secret-with-at-least-32-bytes";

    @Test
    void payloadFailureUsesFailureTimeAndDoesNotSendPartialCallback() throws Exception {
        var now = new java.util.concurrent.atomic.AtomicLong(1000L);
        var outbox = mock(WorkflowOutbox.class);
        var replies = mock(WorkflowReplyStore.class);
        String url = "http://127.0.0.1:8090/hook";
        when(outbox.claimDue(anyLong(), eq(50), anyString(), anyLong()))
                .thenReturn(List.of(new WorkflowOutbox.Row("wf", "acme", url, 0, "owner")));
        when(replies.find("wf")).thenAnswer(call -> {
            now.addAndGet(2500);
            throw new IllegalStateException("read failed");
        });
        dispatcher(outbox, replies, url).dispatch(now::get);
        verify(outbox).markRetry("wf", "owner", 1, 8500L, "PAYLOAD_ERROR", 3500L);
        verify(outbox, never()).markDelivered(anyString(), anyString(), anyLong());
    }

    @Test
    void deliversExactBodyWithVersionedSignature() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        Map<String, String> headers = new ConcurrentHashMap<>();
        AtomicReference<String> body = new AtomicReference<>();
        server.createContext("/hook", exchange -> {
            try (InputStream input = exchange.getRequestBody()) {
                body.set(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            }
            exchange.getRequestHeaders().forEach((key, value) ->
                    headers.put(key.toLowerCase(Locale.ROOT), value.getFirst()));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            String target = localUrl(server, "/hook");
            WorkflowOutbox outbox = mock(WorkflowOutbox.class);
            WorkflowReplyStore replies = mock(WorkflowReplyStore.class);
            when(outbox.claimDue(anyLong(), eq(50), anyString(), anyLong()))
                    .thenReturn(List.of(new WorkflowOutbox.Row(
                            "wf-1", "acme", target, 0, "owner-1")));
            when(outbox.markDelivered(anyString(), anyString(), anyLong())).thenReturn(true);
            when(replies.find("wf-1")).thenReturn("approved");

            dispatcher(outbox, replies, target).dispatch();

            verify(outbox).markDelivered(eq("wf-1"), eq("owner-1"), anyLong());
            // 模拟升级期间仍在运行的旧版接收端，签名继续以原始请求体计算。
            var callback = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body.get());
            assertThat(callback.path("reply").asText()).isEqualTo("approved");
            assertThat(callback.path("instanceId").asText()).isEqualTo("wf-1");
            assertThat(callback.path("tenantId").asText()).isEqualTo("acme");
            assertThat(callback.path("status").asText()).isEqualTo(WorkflowService.STATUS_COMPLETED);
            assertThat(headers.get("x-webhook-event")).isEqualTo("workflow.completed");
            String delivery = headers.get("x-webhook-delivery");
            assertThat(delivery).isEqualTo("workflow:wf-1");
            long timestamp = Long.parseLong(headers.get("x-webhook-timestamp"));
            assertThat(OutboundWebhookSigner.verify(
                    SECRET,
                    new OutboundWebhookSigner.SignedHeaders(
                            timestamp, delivery, headers.get("x-webhook-event"),
                            headers.get("x-webhook-signature")),
                    body.get(), Instant.now(), Duration.ofSeconds(10)))
                    .isTrue();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void redirectBecomesPolicyDeadLetterWithoutFollowing() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger redirectHits = new AtomicInteger();
        AtomicInteger sinkHits = new AtomicInteger();
        server.createContext("/redirect", exchange -> {
            redirectHits.incrementAndGet();
            exchange.getResponseHeaders().add("Location", "/sink");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/sink", exchange -> {
            sinkHits.incrementAndGet();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            String target = localUrl(server, "/redirect");
            WorkflowOutbox outbox = mock(WorkflowOutbox.class);
            WorkflowReplyStore replies = mock(WorkflowReplyStore.class);
            when(outbox.claimDue(anyLong(), eq(50), anyString(), anyLong()))
                    .thenReturn(List.of(new WorkflowOutbox.Row(
                            "wf-2", "acme", target, 0, "owner-1")));
            when(outbox.markDead(anyString(), anyString(), eq(1), anyString(), anyLong()))
                    .thenReturn(true);

            dispatcher(outbox, replies, target).dispatch();

            assertThat(redirectHits).hasValue(1);
            assertThat(sinkHits).hasValue(0);
            verify(outbox).markDead(
                    eq("wf-2"), eq("owner-1"), eq(1), eq("callback_policy"), anyLong());
            verify(outbox, never()).markRetry(
                    eq("wf-2"), eq("owner-1"), eq(1), anyLong(), eq("POLICY_ERROR"), anyLong());
        } finally {
            server.stop(0);
        }
    }

    private static WorkflowOutboxDispatcher dispatcher(
            WorkflowOutbox outbox, WorkflowReplyStore replies, String trustedUrl) throws Exception {
        WorkflowProperties properties = new WorkflowProperties();
        properties.getOutbox().setHmacSecret(SECRET);
        properties.getOutbox().setTimeout(Duration.ofSeconds(2));
        InternalSecurityProperties.Callback callback = new InternalSecurityProperties.Callback();
        callback.setRequireAllowedOrigin(true);
        callback.setTrustedInternalUrls(List.of(trustedUrl));
        OutboundCallbackPolicy policy = new OutboundCallbackPolicy(
                callback, host -> new InetAddress[]{InetAddress.getByName("127.0.0.1")});
        return new WorkflowOutboxDispatcher(
                outbox,
                replies,
                properties,
                mock(AuditLogger.class),
                new ObjectMapper(),
                policy);
    }

    private static String localUrl(HttpServer server, String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }
}
