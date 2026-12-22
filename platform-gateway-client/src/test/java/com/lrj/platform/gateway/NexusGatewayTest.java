package com.lrj.platform.gateway;

import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;

class NexusGatewayTest {
    @TempDir Path dir;
    @Test void bindingIsExactAndNeverFallsBack() throws Exception {
        var file = Files.writeString(dir.resolve("bindings"), "team-a\t1\tfirst\nteam_a\t2\tsecond\nteam-a\t3\tjudge\tchat-judge\n");
        var current = new AtomicReference<>("team-a");
        var bindings = new NexusBindings(file.toString(), current::get, Map::of);
        var a = bindings.get();
        assertThat(bindings.forModel("chat-judge")).containsEntry("X-Expected-Project", "3");
        assertThat(a).containsEntry("Authorization", "Bearer first").containsEntry("X-Expected-Project", "1");
        current.set("team_a");
        assertThat(bindings.get()).containsEntry("Authorization", "Bearer second")
                .doesNotContainEntry("Idempotency-Key", a.get("Idempotency-Key"));
        current.set("TEAM-A");
        assertThatThrownBy(bindings::get).isInstanceOf(IllegalStateException.class);
        Files.writeString(file, "a\t1\tfirst\na\t2\tsecond");
        assertThatThrownBy(() -> new NexusBindings(file.toString(), current::get, Map::of))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("first");
    }

    /** 绑定须与实际推理一致，读发布目标不创建凭证或发出请求。 */
    @Test void targetRequiresPinnedModelAndUsesCurrentTenant() throws Exception {
        var props = new GatewayClientProperties();
        props.setNexusBindings(Files.writeString(dir.resolve("targets"),
                "team-a\t1\tfirst\nteam_a\t2\tsecond\nteam-a\t3\tjudge\tchat-judge\n").toString());
        var tenant = new AtomicReference<>("team-a");
        var factory = new GatewayChatModelFactory(props, List.of(), tenant::get, Map::of);
        assertThatThrownBy(() -> factory.releaseTarget("chat-default")).isInstanceOf(IllegalStateException.class);
        props.setNexusPinnedModel("gpt-4.1");
        assertThat(factory.releaseTarget("chat-default")).isEqualTo(new GatewayChatModelFactory.ReleaseTarget(1,"gpt-4.1"));
        assertThat(factory.releaseTarget("chat-judge").project()).isEqualTo(3);
        tenant.set("team_a");
        assertThat(factory.releaseTarget("chat-judge").project()).isEqualTo(2);
        tenant.set("TEAM-A");
        assertThatThrownBy(() -> factory.releaseTarget("chat-default")).isInstanceOf(IllegalStateException.class);
    }

    /** 保留阶段凭据，模拟项目无法执行显式 GPT 请求，也不能自动重试到其他模型。 */
    @Test @EnabledIfEnvironmentVariable(named="NEXUS_SANDBOX_PORT", matches="[0-9]+")
    void rejectWrongDeployment() throws Exception {
        var props = new GatewayClientProperties();
        props.setNexusBaseUrl("http://127.0.0.1:" + System.getenv("NEXUS_SANDBOX_PORT") + "/v1");
        props.setNexusBindings(Files.writeString(dir.resolve("gpt"), "demo\t1\ttest\tchat-judge").toString());
        props.setNexusPinnedModel("gpt-4.1");
        var factory = new GatewayChatModelFactory(props, List.of(), () -> "demo", Map::of);
        assertThatThrownBy(() -> factory.build("chat-judge", 0.0).chat("hello"))
                .hasMessageContaining("model_binding_mismatch");
    }

    /** 仅连接隔离沙箱的随机回环端口，绝不读取个人项目凭证。 */
    @Test @EnabledIfEnvironmentVariable(named="NEXUS_SANDBOX_PORT", matches="[0-9]+")
    void actualGateway() throws Exception {
        var p = new GatewayClientProperties();
        p.setNexusBaseUrl("http://127.0.0.1:" + System.getenv("NEXUS_SANDBOX_PORT") + "/v1");
        p.setNexusBindings(Files.writeString(dir.resolve("binding"), "demo\t1\ttest\nwrong\t2\ttest").toString());
        var tenant = new AtomicReference<>("demo");
        var factory = new GatewayChatModelFactory(p, List.of(), tenant::get, Map::of);
        var chat = factory.build();
        var result = chat.chat(dev.langchain4j.data.message.UserMessage.from("hello"));
        assertThat(result.aiMessage().text()).contains("模拟引擎");
        assertThat(NexusReceipt.from(result)).isNotNull();
        assertThat(factory.buildJsonMode().chat("JSON")).contains("OK");
        var done = new CompletableFuture<ChatResponse>();
        factory.buildStreaming().chat("hello", new StreamingChatResponseHandler() {
            public void onPartialResponse(String value) {}
            public void onCompleteResponse(ChatResponse value) { done.complete(value); }
            public void onError(Throwable t) { done.completeExceptionally(t); }
        });
        var stream = done.get(8, TimeUnit.SECONDS);
        assertThat(stream.tokenUsage().totalTokenCount()).isPositive();
        assertThat(NexusReceipt.from(stream)).isNotNull();
        tenant.set("wrong");
        assertThatThrownBy(() -> chat.chat("hello")).hasMessageContaining("scope_denied");
    }
}
