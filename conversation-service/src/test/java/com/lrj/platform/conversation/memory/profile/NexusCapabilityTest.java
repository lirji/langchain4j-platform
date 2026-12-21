package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.gateway.GatewayChatModelFactory;
import com.lrj.platform.gateway.GatewayClientProperties;
import com.lrj.platform.security.TenantContext;
import com.lrj.platform.security.WorkspaceLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 按真实 HTTP 回执验证业务账本，Redis 写端使用捕获器，不连接工作区实例。 */
@EnabledIfEnvironmentVariable(named="NEXUS_SANDBOX_PORT", matches="[0-9]+")
class NexusCapabilityTest {
    @Test void recordsBusinessAndInferenceIdentity(@TempDir Path dir) throws Exception {
        var props = new GatewayClientProperties();
        props.setNexusBaseUrl("http://127.0.0.1:" + System.getenv("NEXUS_SANDBOX_PORT") + "/v1");
        props.setNexusBindings(Files.writeString(dir.resolve("binding"), "demo\t1\ttest").toString());
        var redis = mock(StringRedisTemplate.class);
        var mapper = new ObjectMapper();
        var journal = new UsageJournal(redis, mapper, Optional.empty());
        var factory = new GatewayChatModelFactory(props, List.of(journal),
                () -> TenantContext.current().tenantId(), Map::of);
        var trace = UUID.randomUUID().toString();
        TenantContext.set(new TenantContext.Tenant("demo", "user", Set.of("chat")));
        try (var ignored = MDC.putCloseable("workspaceTrace", trace)) {
            factory.build().chat("private-test-prompt");
        } finally {
            TenantContext.clear();
        }
        var body = ArgumentCaptor.forClass(String.class);
        verify(redis).execute(eq(WorkspaceLedger.APPEND),
                eq(List.of(WorkspaceLedger.prefix("demo") + "events")), body.capture());
        assertThat(body.getValue()).doesNotContain("private-test-prompt", "Bearer", "模拟引擎");
        var row = mapper.readValue(body.getValue(), WorkspaceLedger.Event.class);
        assertThat(row.trace()).isEqualTo(trace);
        assertThat(row.nexusProject()).isEqualTo(1);
        assertThat(row.deployment()).isEqualTo("mock-chat");
        assertThat(row.revision()).isEqualTo(1L);
        assertThat(row.tokens()).isPositive();
        assertThat(UUID.fromString(row.inferenceRequest()).toString()).isNotEqualTo(trace);
    }
}
