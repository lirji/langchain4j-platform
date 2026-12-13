package com.lrj.platform.conversation;

import com.lrj.platform.protocol.knowledge.KnowledgeQueryReply;
import com.lrj.platform.protocol.knowledge.KnowledgeQueryRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

/**
 * {@link KnowledgeClient} 的 HTTP 实现（仅 {@code app.conversation.rag.enabled=true} 时装配）：通过
 * {@code knowledgeRestTemplate} POST 到 knowledge-service 的 {@code /rag/query} 拉取检索结果。由上层策略区分请求失败、空响应与正常无命中。
 */
@Component
@ConditionalOnProperty(name = "app.conversation.rag.enabled", havingValue = "true")
public class HttpKnowledgeClient implements KnowledgeClient {

    private final RestTemplate knowledgeRestTemplate;

    public HttpKnowledgeClient(RestTemplate knowledgeRestTemplate) {
        this.knowledgeRestTemplate = knowledgeRestTemplate;
    }

    @Override
    public KnowledgeQueryReply query(KnowledgeQueryRequest request) {
        return knowledgeRestTemplate.postForObject("/rag/query", request, KnowledgeQueryReply.class);
    }
}
