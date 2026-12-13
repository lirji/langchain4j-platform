package com.lrj.platform.interop;

import com.lrj.platform.observability.OutboundTraceForwarder;
import com.lrj.platform.security.InternalSecurityProperties;
import com.lrj.platform.security.InternalToken;
import com.lrj.platform.security.OutboundHttpResilienceInterceptor;
import com.lrj.platform.security.OutboundTenantForwarder;
import com.lrj.platform.security.RequestDeadlineContext;
import com.lrj.platform.security.TenantContext;
import com.sun.net.httpserver.HttpServer;
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentHttpPoolTest {
    private final InternalToken tokens = new InternalToken("x".repeat(48), Duration.ofMinutes(1));
    private final InteropProperties props = new InteropProperties();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger hits = new AtomicInteger();
    private final Set<Integer> ports = ConcurrentHashMap.newKeySet();
    private HttpServer server;
    private HttpComponentsClientHttpRequestFactory factory;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", exchange -> {
            try (exchange) {
                hits.incrementAndGet();
                ports.add(exchange.getRemoteAddress().getPort());
                if (exchange.getRequestURI().getPath().equals("/hold")) {
                    entered.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                var headers = exchange.getRequestHeaders();
                String jwt = headers.getFirst("X-Test");
                String tenant = jwt == null ? "anonymous" : tokens.verify(jwt).tenantId();
                byte[] body = (tenant + "/" + headers.getFirst("X-Trace-Id") + "/" + headers.getFirst("Cookie"))
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Set-Cookie", "session=private; Path=/");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        props.setAgentBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        props.setAgentPoolSize(1);
    }

    private RestTemplate client() {
        var config = new InteropConfig();
        var builder = new RestTemplateBuilder().additionalInterceptors(
                new OutboundHttpResilienceInterceptor(new InternalSecurityProperties.HttpResilience()));
        factory = config.agentRequestFactory(builder, props);
        return config.interopAgentRestTemplate(builder, new OutboundTenantForwarder(tokens, "X-Test"),
                new OutboundTraceForwarder(), props, factory);
    }

    @AfterEach
    void stop() throws Exception {
        release.countDown();
        TenantContext.clear();
        RequestDeadlineContext.clear();
        MDC.remove("traceId");
        server.stop(0);
        if (factory != null) factory.destroy();
    }

    @Test
    void oneSocketCarriesIndependentIdentities() {
        var client = client();
        for (String name : new String[]{"alpha", "beta"}) {
            TenantContext.set(new TenantContext.Tenant(name, "user", Set.of()));
            MDC.put("traceId", name);
            assertThat(client.getForObject("/", String.class)).isEqualTo(name + "/" + name + "/null");
        }
        TenantContext.clear();
        MDC.remove("traceId");
        assertThat(client.getForObject("/", String.class)).isEqualTo("anonymous/null/null");
        assertThat(ports).hasSize(1);
    }

    @Test
    void localLeaseLimitBoundsQueue() throws Exception {
        props.setAgentPoolAcquireTimeout(Duration.ofMillis(150));
        checkSaturation(false);
    }

    @Test
    void parentDeadlineShortensLeaseLimit() throws Exception {
        props.setAgentPoolAcquireTimeout(Duration.ofSeconds(20));
        checkSaturation(true);
    }

    private void checkSaturation(boolean deadline) throws Exception {
        var client = client();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> client.getForObject("/hold", String.class));
            try {
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                if (deadline) RequestDeadlineContext.set(System.currentTimeMillis() + 200);
                assertThatThrownBy(() -> client.getForObject("/", String.class))
                        .isInstanceOf(ResourceAccessException.class)
                        .hasRootCauseInstanceOf(ConnectionRequestTimeoutException.class);
                assertThat(hits.get()).isOne();
            } finally {
                RequestDeadlineContext.clear();
                release.countDown();
            }
            assertThat(first.get(3, TimeUnit.SECONDS)).isNotNull();
            assertThat(client.getForObject("/", String.class)).isNotNull();
            assertThat(hits.get()).isEqualTo(2);
        }
    }

    @Test
    void shorterLeaseBudgetKeepsReadTimeout() {
        props.setReadTimeout(Duration.ofMillis(200));
        props.setAgentPoolAcquireTimeout(Duration.ofSeconds(30));
        var client = client();
        RequestDeadlineContext.set(System.currentTimeMillis() + 5000);
        assertThatThrownBy(() -> client.getForObject("/hold", String.class))
                .isInstanceOf(ResourceAccessException.class)
                .hasRootCauseInstanceOf(java.net.SocketTimeoutException.class);
        assertThat(hits.get()).isOne();
    }

    @Test
    void rejectsUnboundedSettings() {
        props.setAgentPoolSize(0);
        assertThatThrownBy(this::client).isInstanceOf(IllegalArgumentException.class);
        props.setAgentPoolSize(1);
        props.setAgentPoolAcquireTimeout(Duration.ZERO);
        assertThatThrownBy(this::client).isInstanceOf(IllegalArgumentException.class);
    }
}
