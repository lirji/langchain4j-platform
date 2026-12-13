package com.lrj.platform.conversation;

import com.lrj.platform.protocol.knowledge.KnowledgeQueryReply;
import com.lrj.platform.protocol.knowledge.KnowledgeQueryRequest;
import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 使用阻塞下游验证过载时的调用次数、降级语义和异常后的名额回收。 */
class HttpKnowledgeCapacityTest {
    @Test
    void saturatedClientRejectsWithoutSendingAndRecoversAfterFailure() throws Exception {
        var meters = new SimpleMeterRegistry();
        var observations = ObservationRegistry.create();
        observations.observationConfig().observationHandler(new DefaultMeterObservationHandler(meters));
        var http = mock(RestTemplate.class);
        var client = new HttpKnowledgeClient(http, 1, meters);
        var request = new KnowledgeQueryRequest("private query", 5, 0.0, null);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var reply = new KnowledgeQueryReply("private query", "acme", List.of());
        when(http.postForObject("/rag/query", request, KnowledgeQueryReply.class)).thenAnswer(call -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("blocked");
            throw new ResourceAccessException("failed");
        }).thenReturn(reply);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> client.query(request));
            try {
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(meters.get("rag.client.inflight").gauge().value()).isOne();
                for (var policy : RagPromptAugmenter.Policy.values()) {
                    var augmenter = new RagPromptAugmenter(client, true, 5, 0.0, "", 4000, policy);
                    augmenter.setObservations(observations);
                    if (policy == RagPromptAugmenter.Policy.OPTIONAL) {
                        assertThat(augmenter.contextWithHits("private query").status())
                                .isEqualTo(RagPromptAugmenter.Status.UNAVAILABLE);
                    } else {
                        assertThatThrownBy(() -> augmenter.contextWithHits("private query"))
                                .isInstanceOfSatisfying(ResponseStatusException.class,
                                        ex -> assertThat(ex.getStatusCode().value()).isEqualTo(503));
                    }
                    assertThat(meters.get("rag.context").tags("policy", policy.name(), "status", "UNAVAILABLE")
                            .timer().count()).isOne();
                }
                verify(http, times(1)).postForObject("/rag/query", request, KnowledgeQueryReply.class);
                assertThat(meters.get("rag.client.rejected").counter().count()).isEqualTo(3);
            } finally {
                release.countDown();
            }
            assertThatThrownBy(() -> first.get(3, TimeUnit.SECONDS)).hasCauseInstanceOf(ResourceAccessException.class);
            assertThat(client.query(request)).isEqualTo(reply);
            assertThat(meters.get("rag.client.inflight").gauge().value()).isZero();
        }
    }
}
