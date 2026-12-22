package com.lrj.platform.gateway;

import com.lrj.platform.gateway.tenant.TenantIdentityProvider;
import com.lrj.platform.security.NexusProjects;
import java.util.Map;
import java.util.function.Supplier;

/** 每个应用独立挂载 Secret。保留租户大小写和标点，避免环境变量宽松绑定合并两个租户。 */
final class NexusBindings implements Supplier<Map<String, String>> {
    private final NexusProjects projects;
    private final TenantIdentityProvider identity;
    private final Supplier<Map<String, String>> tracing;

    NexusBindings(String file, TenantIdentityProvider identity, Supplier<Map<String, String>> tracing) {
        this.identity = identity;
        this.tracing = tracing;
        this.projects = new NexusProjects(file);
    }

    /** 仅透传追踪头。每次发送使用当前可信身份，不接受调用方覆盖项目与凭证。 */
    @Override public Map<String, String> get() {
        return forModel("*");
    }

    /** 仅按当前可信身份返回项目编号，不允许传入任意租户。 */
    int project(String model) {
        return projects.project(identity.currentTenantId(), model);
    }

    /** 优先使用该租户专用的逻辑模型映射，通配只在本租户内生效。 */
    Map<String, String> forModel(String model) {
        var headers = projects.headers(identity.currentTenantId(), model);
        tracing.get().forEach((key, value) -> {
            if (key.equalsIgnoreCase("traceparent") || key.equalsIgnoreCase("tracestate")) headers.put(key, value);
        });
        return headers;
    }
}
