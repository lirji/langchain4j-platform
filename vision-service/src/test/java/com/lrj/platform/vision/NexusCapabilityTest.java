package com.lrj.platform.vision;

import com.lrj.platform.security.TenantContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

/** 只访问跨仓测试启动的随机沙箱，测试密钥与业务数据均为合成值。 */
@EnabledIfEnvironmentVariable(named="NEXUS_SANDBOX_PORT", matches="[0-9]+")
class NexusCapabilityTest {
    @AfterEach void clear() { TenantContext.clear(); }

    @Test void dedicatedProject(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        String url = "http://127.0.0.1:" + System.getenv("NEXUS_SANDBOX_PORT") + "/v1";
        var rows = new StringBuilder();
        int id = 2;
        for (var name : List.of("embedding-default", "rerank-default", "vision-default", "asr-default", "tts-default")) {
            rows.append("demo\t").append(id++).append("\ttest-").append(name).append("\t").append(name).append("\n");
        }
        var file = Files.writeString(dir.resolve("bindings"), rows).toString();
        TenantContext.set(new TenantContext.Tenant("demo", "user", Set.of("chat")));
        var props = new com.lrj.platform.gateway.GatewayClientProperties();
        props.setNexusBaseUrl(url);
        props.setNexusBindings(file);
        var factory = new com.lrj.platform.gateway.GatewayChatModelFactory(props, List.of(),
                () -> TenantContext.current().tenantId(), Map::of);
        var vision = new DefaultVisionModel(factory.build("vision-default", 0.0), "vision-default", "describe", 0);
        var png = Base64.getDecoder().decode("iVBORw0KGgo=");
        assertThat(vision.caption(png, "image/png", null)).contains("模拟引擎");
    }
}
