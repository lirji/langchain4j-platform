package com.lrj.platform.voice;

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
        var props = new VoiceProperties();
        props.setNexusBaseUrl(url);
        props.setNexusBindings(file);
        props.setAsrModel("asr-default");
        props.setTtsModel("tts-default");
        props.setTtsFormat("wav");
        var speech = new OpenAiSpeechService(props, new tools.jackson.databind.ObjectMapper());
        var audio = speech.synthesize("test").audio();
        assertThat(audio).startsWith((byte)'R', (byte)'I', (byte)'F', (byte)'F');
        assertThat(speech.transcribe(audio, "demo.wav")).isEqualTo("模拟转写");
        TenantContext.clear();
        assertThatThrownBy(() -> speech.synthesize("test")).hasStackTraceContaining("未绑定 Nexus");
    }
}
