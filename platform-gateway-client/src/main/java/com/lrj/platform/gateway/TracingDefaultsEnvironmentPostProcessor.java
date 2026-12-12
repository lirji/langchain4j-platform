package com.lrj.platform.gateway;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.HashMap;

/** 保留平台既有追踪开关和 Compose 地址，显式配置的 Boot 4 地址优先。 */
public class TracingDefaultsEnvironmentPostProcessor implements EnvironmentPostProcessor {

    /** 仅提供低优先级默认值，未配置采集端时不构造空地址。 */
    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        var defaults = new HashMap<String, Object>();
        defaults.put("management.tracing.enabled", "false");
        String endpoint = environment.getProperty("management.otlp.tracing.endpoint");
        if (endpoint != null && !endpoint.isBlank()) {
            defaults.put("management.opentelemetry.tracing.export.otlp.endpoint", endpoint);
        }
        environment.getPropertySources().addLast(new MapPropertySource("platformGatewayTracingDefaults", defaults));
    }
}
