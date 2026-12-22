package com.lrj.platform.gateway;

import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** 校验整轮裁剪、输出预留和工具契约保留。 */
class NexusContextTest {
    @Test void keepsCurrentTurnAndToolDefinitions() {
        var request = HttpRequest.builder().url("http://127.0.0.1/v1/chat/completions").method(HttpMethod.POST)
                .body("""
                {"messages":[{"role":"system","content":"rule"},{"role":"user","content":"%s"},
                {"role":"assistant","tool_calls":[{"id":"old"}]},{"role":"tool","tool_call_id":"old"},
                {"role":"user","content":"now"}],"tools":[{"name":"lookup"}],"max_tokens":128}
                """.formatted("旧".repeat(300))).build();
        assertThat(NexusContext.fit(request, 0, 128)).isSameAs(request);
        assertThat(NexusContext.fit(request, 450, 128).body()).contains("rule", "now", "lookup")
                .doesNotContain("old", "旧");
        assertThatThrownBy(() -> NexusContext.fit(request, 450, 410)).isInstanceOf(IllegalArgumentException.class);
    }
}
