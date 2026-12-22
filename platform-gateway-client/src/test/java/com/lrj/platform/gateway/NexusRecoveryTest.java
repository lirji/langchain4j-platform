package com.lrj.platform.gateway;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

/** 真实 SDK 走回环端口，模拟上游执行成功但网关响应失败。 */
class NexusRecoveryTest {
    @TempDir Path dir;

    @Test void lostReplyIsLookedUpWithOriginalKeyOnly() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        var queries = new AtomicInteger();
        var key = new AtomicReference<String>();
        var receipt = UUID.randomUUID();
        server.createContext("/v1/chat/completions", http -> {
            try (http) {
                calls.incrementAndGet();
                http.getRequestBody().readAllBytes();
                key.set(http.getRequestHeaders().getFirst("Idempotency-Key"));
                http.sendResponseHeaders(503, -1);
            }
        });
        server.createContext("/v1/requests/by-key", http -> {
            try (http) {
                var headers = http.getRequestHeaders();
                if (!"GET".equals(http.getRequestMethod()) || !key.get().equals(headers.getFirst("Idempotency-Key"))
                        || !"Bearer test-secret".equals(headers.getFirst("Authorization"))
                        || !"7".equals(headers.getFirst("X-Expected-Project"))) return;
                int n = queries.incrementAndGet();
                var bytes = ("""
                    {"request":"%s","outcome":"%s","input_tokens":9,"output_tokens":5}
                    """.formatted(receipt, n == 1 ? "SUCCEEDED" : "UNCONFIRMED")).getBytes();
                http.sendResponseHeaders(200, bytes.length);
                http.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var props = new GatewayClientProperties();
            props.setNexusBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            props.setNexusBindings(Files.writeString(dir.resolve("keys"), "demo\t7\ttest-secret").toString());
            props.setNexusEventDir(dir.toString());
            var chat = new GatewayChatModelFactory(props, List.of(), () -> "demo", Map::of).build();
            Throwable error = catchThrowable(() -> chat.chat("private-question"));
            assertThat(queries.get()).isOne();
            assertThat(NexusRecovery.usage(error)).hasValue(14);
            assertThat(Files.readString(dir.resolve(key.get() + ".json"))).contains(receipt.toString(), "SUCCEEDED")
                    .doesNotContain("test-secret", "private-question");
            error = catchThrowable(() -> chat.chat("next"));
            assertThat(NexusRecovery.usage(error)).isEmpty();
            assertThat(queries.get()).isEqualTo(2);
            assertThat(calls.get()).isEqualTo(2);
        } finally { server.stop(0); }
    }
}
