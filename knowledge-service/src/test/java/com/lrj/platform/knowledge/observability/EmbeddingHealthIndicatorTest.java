package com.lrj.platform.knowledge.observability;

import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Status;

import java.net.ServerSocket;

import static org.assertj.core.api.Assertions.assertThat;

class EmbeddingHealthIndicatorTest {
    @Test
    void boundProbeUsesTheActualNexusEndpoint() throws Exception {
        try (var listener = new ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1"))) {
            String url = "http://127.0.0.1:" + listener.getLocalPort() + "/v1";
            var bound = new EmbeddingHealthIndicator("openai", "", "", "/binding.tsv", url);
            var unbound = new EmbeddingHealthIndicator("openai", "", "", "", url);
            assertThat(bound.health().getStatus()).isEqualTo(Status.UP);
            assertThat(unbound.health().getStatus()).isEqualTo(Status.UNKNOWN);
        }
    }
}
