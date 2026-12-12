package com.lrj.platform.voice;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** 仅在回环地址验证语音协议，使用固定字节和虚构文本。 */
class OpenAiSpeechServiceTest {

    @Test
    void readsTranscriptionAndSendsEscapedTextForSpeech() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var transcription = new AtomicReference<>("{\"text\":\"早安🙂\"}");
        var request = new AtomicReference<String>();
        byte[] audio = {1, 2, 3};
        server.createContext("/audio/transcriptions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] body = transcription.get().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.createContext("/audio/speech", exchange -> {
            try (exchange) {
                request.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(200, audio.length);
                exchange.getResponseBody().write(audio);
            }
        });
        server.start();
        try {
            var props = new VoiceProperties();
            props.setApiKey("fixture");
            props.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var service = new OpenAiSpeechService(props, JsonMapper.builder().build());
            assertThat(service.transcribe(audio, "fixture.wav")).isEqualTo("早安🙂");
            transcription.set("{\"text\":null}");
            assertThat(service.transcribe(audio, "fixture.wav")).isEmpty();
            String text = "早安🙂\n\"第二行\"";
            assertThat(service.synthesize(text).audio()).isEqualTo(audio);
            var payload = new com.fasterxml.jackson.databind.ObjectMapper().readTree(request.get());
            assertThat(payload.path("input").asText()).isEqualTo(text);
            assertThat(payload.path("response_format").asText()).isEqualTo(props.getTtsFormat());
        } finally {
            server.stop(0);
        }
    }
}
