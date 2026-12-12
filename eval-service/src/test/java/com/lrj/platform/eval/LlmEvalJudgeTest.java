package com.lrj.platform.eval;

import com.lrj.platform.gateway.GatewayChatModelFactory;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;

import java.net.SocketTimeoutException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LlmEvalJudgeTest {
    private final GatewayChatModelFactory factory = mock(GatewayChatModelFactory.class);
    private final ChatModel model = mock(ChatModel.class);

    @Test
    void routesIndependentlyAndRejectsAmbiguousScores() {
        when(factory.build("judge-openai", 0.0)).thenReturn(model);
        var judge = new LlmEvalJudge(factory, "judge-openai");
        when(model.chat(anyString())).thenReturn("{\"score\":85}", "{\"score\":0}");
        assertThat(judge.score("criteria", "response")).isEqualTo(0.85);
        assertThat(judge.score("criteria", "response")).isZero();
        for (String raw : new String[]{"", "100分制得0", "{\"score\":101}", "{\"score\":1.5}",
                "{\"score\":0,\"score\":100}", "{\"score\":100} true", "{\"score\":\"99\"}"}) {
            when(model.chat(anyString())).thenReturn(raw);
            assertThatThrownBy(() -> judge.score("criteria", "response"))
                    .hasMessage("JUDGE_INVALID_RESPONSE");
        }
    }

    @Test
    void distinguishesTimeoutAndUnavailability() {
        when(factory.buildDeterministic()).thenReturn(model);
        var judge = new LlmEvalJudge(factory);
        when(model.chat(anyString())).thenThrow(new RuntimeException(new SocketTimeoutException()))
                .thenThrow(new RuntimeException("private payload"));
        assertThatThrownBy(() -> judge.score("a", "b")).hasMessage("JUDGE_TIMEOUT");
        assertThatThrownBy(() -> judge.score("a", "b")).hasMessage("JUDGE_UNAVAILABLE");
    }
}
