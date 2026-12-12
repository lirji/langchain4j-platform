package com.lrj.platform.gateway;

import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/** 通过真实 spring.factories 装配检查 Boot 4 迁移后的追踪开关与地址优先级。 */
class TracingCompatibilityTest {

    private static final String ENDPOINT = "management.opentelemetry.tracing.export.otlp.endpoint";

    @EnableAutoConfiguration
    static class TestApplication {
    }

    private SpringApplicationBuilder application() {
        return new SpringApplicationBuilder(TestApplication.class).web(WebApplicationType.NONE)
                .properties("platform.gateway.api-key=test", "management.tracing.export.enabled=false");
    }

    @Test
    void tracingIsOptInEvenWhenComposeSuppliesEndpoint() {
        try (var context = application().run("--management.otlp.tracing.endpoint=http://localhost:4318/v1/traces")) {
            assertThat(context.getBeansOfType(Tracer.class)).isEmpty();
            assertThat(context.getBeansOfType(Propagator.class)).isEmpty();
            assertThat(context.getEnvironment().getProperty(ENDPOINT)).isEqualTo("http://localhost:4318/v1/traces");
        }
    }

    @Test
    void enabledTracingUsesNativeEndpointFirst() {
        try (var context = application().run("--management.tracing.enabled=true",
                "--management.otlp.tracing.endpoint=http://localhost:4318/v1/traces",
                "--" + ENDPOINT + "=http://localhost:54318/v1/traces")) {
            assertThat(context.getBeansOfType(Tracer.class)).hasSize(1);
            assertThat(context.getBeansOfType(Propagator.class)).hasSize(1);
            assertThat(context.getEnvironment().getProperty(ENDPOINT)).isEqualTo("http://localhost:54318/v1/traces");
        }
    }
}
