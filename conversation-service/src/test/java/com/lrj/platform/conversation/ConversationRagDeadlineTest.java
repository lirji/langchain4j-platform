package com.lrj.platform.conversation;

import com.lrj.platform.observability.OutboundTraceForwarder;
import com.lrj.platform.security.InternalSecurityProperties;
import com.lrj.platform.security.InternalToken;
import com.lrj.platform.security.OutboundHttpResilienceInterceptor;
import com.lrj.platform.security.OutboundTenantForwarder;
import com.lrj.platform.security.RequestDeadlineContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.ResourceAccessException;

import java.io.IOException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class ConversationRagDeadlineTest {
    @AfterEach
    void clear() {
        RequestDeadlineContext.clear();
    }

    @Test
    void outgoingHeaderUsesShorterBudgetAndRestoresParentEvenOnIoFailure() {
        var props = new InternalSecurityProperties();
        var tokens = new InternalToken(props.getJwtSecret(), Duration.ofMinutes(1));
        var builder = new RestTemplateBuilder().additionalInterceptors(
                new OutboundHttpResilienceInterceptor(props.getHttpResilience()));
        var template = new ConversationRagConfig().knowledgeRestTemplate(builder,
                new OutboundTenantForwarder(tokens, props.getInternalHeader()), new OutboundTraceForwarder(),
                "http://knowledge", Duration.ofSeconds(1), Duration.ofSeconds(3));
        var server = MockRestServiceServer.bindTo(template).build();
        String header = props.getHttpResilience().getDeadlineHeader();
        long start = System.currentTimeMillis();
        server.expect(request -> assertThat(Long.parseLong(request.getHeaders().getFirst(header)))
                .isBetween(start + 3000, System.currentTimeMillis() + 3000))
                .andRespond(request -> { throw new IOException("unavailable"); });
        long shorter = start + 2000;
        server.expect(request -> assertThat(request.getHeaders().getFirst(header)).isEqualTo(Long.toString(shorter)))
                .andRespond(withSuccess());
        RequestDeadlineContext.set(start + 20000);
        assertThatThrownBy(() -> template.postForObject("/rag/query", null, String.class))
                .isInstanceOf(ResourceAccessException.class);
        assertThat(RequestDeadlineContext.captureRaw()).isEqualTo(start + 20000);
        RequestDeadlineContext.set(shorter);
        template.postForObject("/rag/query", null, String.class);
        assertThat(RequestDeadlineContext.captureRaw()).isEqualTo(shorter);
        server.verify();
    }
}
