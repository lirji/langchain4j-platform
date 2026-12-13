package com.lrj.platform.conversation;

import com.lrj.platform.protocol.knowledge.KnowledgeQueryReply;
import com.lrj.platform.protocol.knowledge.KnowledgeQueryRequest;
import com.lrj.platform.security.RequestDeadlineContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.util.concurrent.Semaphore;

/**
 * {@link KnowledgeClient} 的 HTTP 实现（仅 {@code app.conversation.rag.enabled=true} 时装配）：通过
 * {@code knowledgeRestTemplate} POST 到 knowledge-service 的 {@code /rag/query} 拉取检索结果。由上层策略区分请求失败、空响应与正常无命中。
 */
@Component
@ConditionalOnProperty(name = "app.conversation.rag.enabled", havingValue = "true")
public class HttpKnowledgeClient implements KnowledgeClient {

    private final RestTemplate knowledgeRestTemplate;
    private final Semaphore slots;
    private final Counter rejected;

    public HttpKnowledgeClient(RestTemplate knowledgeRestTemplate) {
        this(knowledgeRestTemplate, 32, null);
    }

    @Autowired
    HttpKnowledgeClient(RestTemplate knowledgeRestTemplate,
                        @Value("${app.conversation.rag.max-inflight:32}") int maxInflight,
                        @org.jspecify.annotations.Nullable MeterRegistry meters) {
        if (maxInflight < 1) throw new IllegalArgumentException("rag.max-inflight must be positive");
        this.knowledgeRestTemplate = knowledgeRestTemplate;
        this.slots = new Semaphore(maxInflight);
        this.rejected = meters == null ? null : meters.counter("rag.client.rejected");
        if (meters != null) meters.gauge("rag.client.inflight", slots, s -> maxInflight - s.availablePermits());
    }

    /** 不在对话线程中排队重试，满载时复用既有 OPTIONAL 降级和 REQUIRED 严格失败策略。 */
    @Override
    public KnowledgeQueryReply query(KnowledgeQueryRequest request) {
        RequestDeadlineContext.requireActive();
        if (!slots.tryAcquire()) {
            if (rejected != null) rejected.increment();
            throw new RestClientException("knowledge client at capacity");
        }
        try {
            return knowledgeRestTemplate.postForObject("/rag/query", request, KnowledgeQueryReply.class);
        } finally {
            slots.release();
        }
    }
}
