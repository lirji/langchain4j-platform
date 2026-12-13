package com.lrj.platform.conversation;

import com.lrj.platform.security.RequestDeadlineContext;
import com.lrj.platform.observability.OutboundTraceForwarder;
import com.lrj.platform.security.OutboundTenantForwarder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;

/**
 * 对话服务访问 knowledge-service 的 RAG 客户端配置：仅当 {@code app.conversation.rag.enabled=true} 时激活，
 * 构建指向知识库（默认 {@code :8084}）的 {@code knowledgeRestTemplate}，并装上 {@link OutboundTenantForwarder} +
 * {@link OutboundTraceForwarder} 拦截器以跨服务透传租户身份与 traceId，同时按配置设置连接/读取超时。
 * 供 {@link HttpKnowledgeClient} 注入使用。
 */
@Configuration
@ConditionalOnProperty(name = "app.conversation.rag.enabled", havingValue = "true")
public class ConversationRagConfig {

    @Bean
    RestTemplate knowledgeRestTemplate(RestTemplateBuilder builder,
                                       OutboundTenantForwarder tenantForwarder,
                                       OutboundTraceForwarder traceForwarder,
                                       @Value("${app.conversation.rag.knowledge-base-url:http://localhost:8084}") String baseUrl,
                                       @Value("${app.conversation.rag.connect-timeout:1s}") Duration connectTimeout,
                                       @Value("${app.conversation.rag.read-timeout:3s}") Duration readTimeout) {
        RestTemplate template = builder
                .rootUri(baseUrl)
                .additionalInterceptors(tenantForwarder, traceForwarder)
                .connectTimeout(connectTimeout)
                .readTimeout(readTimeout)
                .build();
        // 先缩短出站预算，再让平台拦截器写入统一的 deadline 头。不能缩短后续主模型的预算。
        if (readTimeout.isPositive()) {
            template.getInterceptors().add(0, (request, body, execution) -> {
                Long parent = RequestDeadlineContext.captureRaw();
                if (parent == null) return execution.execute(request, body);
                RequestDeadlineContext.requireActive();
                long now = System.currentTimeMillis();
                long cap = Math.max(1L, readTimeout.toMillis());
                try {
                    if (parent - now > cap) RequestDeadlineContext.set(now + cap);
                    return execution.execute(request, body);
                } finally {
                    RequestDeadlineContext.restore(parent);
                }
            });
        }
        return template;
    }
}
