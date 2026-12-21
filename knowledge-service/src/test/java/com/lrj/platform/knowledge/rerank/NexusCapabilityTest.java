package com.lrj.platform.knowledge.rerank;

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
        var model = new com.lrj.platform.knowledge.KnowledgeEmbeddingConfig()
                .openAiEmbeddingModel("", "", "embedding-default", 6, "10s", 0, 8, false, false, file, url);
        assertThat(model.embed("demo").content().dimension()).isEqualTo(6);
        var client = new HttpBailianRerankClient(new org.springframework.boot.restclient.RestTemplateBuilder(),
                url, "", "rerank-default", "", java.time.Duration.ofSeconds(6),
                new com.lrj.platform.security.NexusProjects(file));
        assertThat(client.rerank("q", List.of("q", "xyz"), 1).getFirst().index()).isZero();
        TenantContext.clear();
        assertThatThrownBy(() -> model.embed("demo")).hasStackTraceContaining("未绑定 Nexus");
    }
}
