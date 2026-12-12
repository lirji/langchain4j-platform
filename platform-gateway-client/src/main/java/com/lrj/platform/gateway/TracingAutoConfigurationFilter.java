package com.lrj.platform.gateway;

import org.springframework.boot.autoconfigure.AutoConfigurationImportFilter;
import org.springframework.boot.autoconfigure.AutoConfigurationMetadata;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;

/** Boot 4 的 export.enabled 仅控制导出。平台关闭追踪时还需禁用自动创建的 Tracer 和传播器。 */
public class TracingAutoConfigurationFilter implements AutoConfigurationImportFilter, EnvironmentAware {

    private boolean enabled;

    /** 沿用已有服务和 Compose 的总开关。 */
    @Override
    public void setEnvironment(Environment environment) {
        enabled = environment.getProperty("management.tracing.enabled", Boolean.class, false);
    }

    /** 保留指标和普通观察能力，避免覆盖服务自身的 spring.autoconfigure.exclude。 */
    @Override
    public boolean[] match(String[] candidates, AutoConfigurationMetadata metadata) {
        boolean[] matches = new boolean[candidates.length];
        for (int i = 0; i < candidates.length; i++) {
            matches[i] = enabled || candidates[i] == null
                    || !candidates[i].startsWith("org.springframework.boot.micrometer.tracing.");
        }
        return matches;
    }
}
