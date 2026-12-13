package com.lrj.platform.interop;

import tools.jackson.databind.ObjectMapper;
import com.lrj.platform.interop.a2a.A2aPushNotificationStore;
import com.lrj.platform.interop.a2a.A2aPushTokenCipher;
import com.lrj.platform.interop.a2a.A2aStateRepository;
import com.lrj.platform.interop.a2a.InMemoryA2aStateRepository;
import com.lrj.platform.interop.a2a.RedisA2aStateRepository;
import com.lrj.platform.observability.OutboundTraceForwarder;
import com.lrj.platform.security.OutboundTenantForwarder;
import com.lrj.platform.security.TenantContext;
import com.lrj.platform.security.RequestDeadlineContext;
import org.apache.hc.client5.http.config.Configurable;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.util.Timeout;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.client.RestTemplate;

import java.util.Map;
import java.util.concurrent.Executor;

/**
 * interop-service 的装配中心：注册指向 AgentScope / conversation-service 的 {@link RestTemplate}
 * （均挂 {@link OutboundTenantForwarder} + {@link OutboundTraceForwarder} 做租户与 trace 透传）、
 * A2A 流式/push 中继的后台执行器（{@code interopStreamExecutor}，用 TaskDecorator 把租户与 MDC 透传到工作线程），
 * 以及 MCP 工具目录 {@link InteropToolRegistry}（可选按 {@code app.interop.discovery-enabled} 挂 live 能力发现）。
 */
@Configuration
@EnableConfigurationProperties(InteropProperties.class)
public class InteropConfig {

    /** AgentScope 独占连接池，容器关闭时由 Spring 销毁工厂并关闭客户端。 */
    @Bean
    HttpComponentsClientHttpRequestFactory agentRequestFactory(RestTemplateBuilder builder, InteropProperties properties) {
        int size = properties.getAgentPoolSize();
        long waitMs = properties.getAgentPoolAcquireTimeout().toMillis();
        if (size < 1 || waitMs < 1) {
            throw new IllegalArgumentException("Agent 连接数至少为 1，等待时间至少为 1ms");
        }
        var apache = ClientHttpRequestFactoryBuilder.httpComponents()
                .withConnectionManagerCustomizer(pool -> pool.setMaxConnTotal(size).setMaxConnPerRoute(size))
                .withHttpClientCustomizer(client -> client.disableCookieManagement().disableAutomaticRetries())
                .withDefaultRequestConfigCustomizer(config -> config.setConnectionRequestTimeout(Timeout.ofMilliseconds(waitMs)));
        var factory = (HttpComponentsClientHttpRequestFactory) builder.requestFactoryBuilder(apache)
                .connectTimeout(properties.getConnectTimeout())
                .readTimeout(properties.getReadTimeout())
                .buildRequestFactory();
        var defaults = ((Configurable) factory.getHttpClient()).getConfig();
        // 只缩短本次租借等待，保留 Boot 配置的响应超时，不在共享连接上保存请求上下文。
        factory.setHttpContextFactory((method, uri) -> {
            var context = HttpClientContext.create();
            long remaining = RequestDeadlineContext.remainingMillis(waitMs);
            if (remaining < waitMs) {
                context.setRequestConfig(RequestConfig.copy(defaults)
                        .setConnectionRequestTimeout(Timeout.ofMilliseconds(remaining)).build());
            }
            return context;
        });
        return factory;
    }

    @Bean
    RestTemplate interopAgentRestTemplate(RestTemplateBuilder builder,
                                          OutboundTenantForwarder tenantForwarder,
                                          OutboundTraceForwarder traceForwarder,
                                          InteropProperties properties,
                                          HttpComponentsClientHttpRequestFactory agentRequestFactory) {
        return builder
                .rootUri(properties.getAgentBaseUrl())
                .additionalInterceptors(tenantForwarder, traceForwarder)
                .requestFactory(() -> agentRequestFactory)
                .build();
    }

    /** conversation /chat/stream 代理用 RestTemplate：挂租户/trace 转发器，读超时放宽给 SSE 流。 */
    @Bean
    RestTemplate interopConversationRestTemplate(RestTemplateBuilder builder,
                                                 OutboundTenantForwarder tenantForwarder,
                                                 OutboundTraceForwarder traceForwarder,
                                                 InteropProperties properties) {
        return builder
                .rootUri(properties.getConversationBaseUrl())
                .additionalInterceptors(tenantForwarder, traceForwarder)
                .connectTimeout(properties.getConnectTimeout())
                .readTimeout(properties.getStreamReadTimeout())
                .build();
    }

    /**
     * A2A 流式 / push 中继的后台执行器：SSE 消费与 push 投递是阻塞 I/O，须离开请求线程。
     * TaskDecorator 把提交线程的租户 + MDC 透传到工作线程，保证下游调用带上内部 JWT。
     */
    @Bean(name = "interopStreamExecutor")
    Executor interopStreamExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(16);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("interop-stream-");
        executor.setTaskDecorator(task -> {
            TenantContext.Tenant tenant = TenantContext.captureRaw();
            Map<String, String> mdc = MDC.getCopyOfContextMap();
            return () -> {
                TenantContext.Tenant previousTenant = TenantContext.captureRaw();
                Map<String, String> previousMdc = MDC.getCopyOfContextMap();
                try {
                    if (tenant != null) {
                        TenantContext.set(tenant);
                    } else {
                        TenantContext.clear();
                    }
                    if (mdc != null) {
                        MDC.setContextMap(mdc);
                    } else {
                        MDC.clear();
                    }
                    task.run();
                } finally {
                    if (previousTenant != null) {
                        TenantContext.set(previousTenant);
                    } else {
                        TenantContext.clear();
                    }
                    if (previousMdc != null) {
                        MDC.setContextMap(previousMdc);
                    } else {
                        MDC.clear();
                    }
                }
            };
        });
        executor.initialize();
        return executor;
    }

    /** live capability discovery client —— 仅在 {@code app.interop.discovery-enabled=true} 时装配。 */
    @Bean
    @ConditionalOnProperty(prefix = "app.interop", name = "discovery-enabled", havingValue = "true")
    AgentCapabilityClient agentCapabilityClient(RestTemplate interopAgentRestTemplate) {
        return new HttpAgentCapabilityClient(interopAgentRestTemplate);
    }

    /**
     * MCP 工具目录：注入 discovery client。拿不到 client 时 registry 只暴露本地 ping，
     * Agent capability 始终以 AgentScope 为唯一事实源。
     */
    @Bean
    InteropToolRegistry interopToolRegistry(ObjectProvider<AgentCapabilityClient> discoveryClient,
                                            InteropProperties properties,
                                            CapabilityRegistryStore capabilityRegistryStore,
                                            ObjectProvider<MeterRegistry> meters) {
        return new InteropToolRegistry(discoveryClient.getIfAvailable(),
                properties.getCapabilityTtl(), capabilityRegistryStore, meters.getIfAvailable());
    }

    @Bean
    A2aStateRepository a2aStateRepository(InteropProperties properties,
                                          ObjectProvider<StringRedisTemplate> redis,
                                          ObjectMapper json) {
        if (redisState(properties)) {
            StringRedisTemplate template = redis.getIfAvailable();
            if (template == null) {
                throw new IllegalStateException("Redis state store requires StringRedisTemplate");
            }
            return new RedisA2aStateRepository(template, json, properties.getStateNamespace());
        }
        return new InMemoryA2aStateRepository();
    }

    @Bean
    CapabilityRegistryStore capabilityRegistryStore(InteropProperties properties,
                                                      ObjectProvider<StringRedisTemplate> redis,
                                                      ObjectMapper json) {
        if (redisState(properties)) {
            StringRedisTemplate template = redis.getIfAvailable();
            if (template == null) {
                throw new IllegalStateException("Redis state store requires StringRedisTemplate");
            }
            return new RedisCapabilityRegistryStore(
                    template, json, properties.getCapabilityRegistryKey());
        }
        return new InMemoryCapabilityRegistryStore();
    }

    @Bean
    A2aPushNotificationStore a2aPushNotificationStore(A2aStateRepository repository,
                                                        InteropProperties properties) {
        String configuredKey = properties.getA2a().getPushEncryptionKey();
        if (configuredKey != null
                && !configuredKey.isBlank()
                && configuredKey.equals(properties.getA2a().getPushHmacSecret())) {
            throw new IllegalStateException(
                    "A2A push encryption key must not reuse the push HMAC secret");
        }
        A2aPushTokenCipher cipher;
        if (configuredKey == null || configuredKey.isBlank()) {
            if (redisState(properties)) {
                throw new IllegalStateException(
                        "INTEROP_A2A_PUSH_ENCRYPTION_KEY is required for Redis state");
            }
            cipher = A2aPushTokenCipher.ephemeral();
        } else {
            cipher = new A2aPushTokenCipher(configuredKey);
        }
        return new A2aPushNotificationStore(repository, cipher, properties.getStateTtl());
    }

    private static boolean redisState(InteropProperties properties) {
        String value = properties.getStateStore();
        if (value == null || value.isBlank() || "memory".equalsIgnoreCase(value)) {
            return false;
        }
        if (!"redis".equalsIgnoreCase(value)) {
            throw new IllegalStateException("app.interop.state-store must be memory or redis");
        }
        return true;
    }
}
