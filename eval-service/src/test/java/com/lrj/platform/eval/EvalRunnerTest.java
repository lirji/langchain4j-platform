package com.lrj.platform.eval;

import com.lrj.platform.protocol.eval.EvalCase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * EvalRunnerTest：借助 {@link org.springframework.test.web.client.MockRestServiceServer} 验证
 * {@link EvalRunner} 的各类断言路径——expectedContains、oracleContains、JSON 路径、语义相似度（含 CJK 分词）、
 * 可选 LLM 判官与 embedding 相似度阈值、HTTP 错误捕获与用例前置校验。
 */
class EvalRunnerTest {

    @Test
    void rejectsNonHttpAndRelativeTargetsBeforeSending() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        var runner = new EvalRunner(restTemplate, new EvalProperties());
        for (String base : java.util.List.of("file:///tmp", "/local", "ftp://edge.local")) {
            var result = runner.execute(base, new EvalCase("check", "/chat", "GET", Map.of(), "hello"));
            assertThat(result.error()).isEqualTo("targetBaseUrl must be an absolute HTTP(S) URL");
        }
        server.verify();
    }

    @Test
    void executesPostCaseAndPassesWhenExpectedTextIsPresent() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        EvalProperties properties = new EvalProperties();
        properties.setApiKey("dev-key");
        EvalRunner runner = new EvalRunner(restTemplate, properties);

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-API-Key", "dev-key"))
                .andRespond(withSuccess("{\"answer\":\"hello\"}", MediaType.APPLICATION_JSON).header("X-Workspace-Trace","00000000-0000-4000-8000-000000000001"));

        var result = runner.execute("http://edge.local", new EvalCase(
                "chat-smoke",
                "/chat",
                "POST",
                Map.of("message", "hi"),
                "hello"));

        assertThat(result.passed()).isTrue();
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.workspaceTrace()).isEqualTo("00000000-0000-4000-8000-000000000001");
        assertThat(result.responseSnippet()).contains("hello");
        server.verify();
    }

    @Test
    void failsWhenExpectedTextIsMissing() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        EvalRunner runner = new EvalRunner(restTemplate, new EvalProperties());

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andRespond(withSuccess("{\"answer\":\"other\"}", MediaType.APPLICATION_JSON));

        var result = runner.execute("http://edge.local", new EvalCase(
                "chat-smoke",
                "/chat",
                "POST",
                Map.of("message", "hi"),
                "hello"));

        assertThat(result.passed()).isFalse();
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.error()).isEqualTo("response did not contain expected text");
        server.verify();
    }

    @Test
    void passesWhenOracleTextIsPresent() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        EvalRunner runner = new EvalRunner(restTemplate, new EvalProperties());

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andRespond(withSuccess("{\"answer\":\"monolith-compatible\"}", MediaType.APPLICATION_JSON));

        var result = runner.execute("http://edge.local", new EvalCase(
                "chat-oracle",
                "/chat",
                "POST",
                Map.of("message", "hi"),
                "compatible",
                "monolith-compatible"));

        assertThat(result.passed()).isTrue();
        assertThat(result.oracleMatched()).isTrue();
        assertThat(result.oracleExpected()).isNull();
        server.verify();
    }

    @Test
    void failsWhenOracleTextIsMissing() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        EvalRunner runner = new EvalRunner(restTemplate, new EvalProperties());

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andRespond(withSuccess("{\"answer\":\"new-service\"}", MediaType.APPLICATION_JSON));

        var result = runner.execute("http://edge.local", new EvalCase(
                "chat-oracle",
                "/chat",
                "POST",
                Map.of("message", "hi"),
                null,
                "monolith-compatible"));

        assertThat(result.passed()).isFalse();
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.error()).isEqualTo("response did not match monolith oracle");
        assertThat(result.oracleMatched()).isFalse();
        assertThat(result.oracleExpected()).isEqualTo("monolith-compatible");
        server.verify();
    }

    @Test
    void passesWhenJsonPathAssertionsMatch() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        EvalRunner runner = new EvalRunner(restTemplate, new EvalProperties());

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andRespond(withSuccess("{\"answer\":\"ok\",\"items\":[{\"name\":\"refund\"}]}", MediaType.APPLICATION_JSON));

        var result = runner.execute("http://edge.local", new EvalCase(
                "json-path",
                "/chat",
                "GET",
                Map.of(),
                null,
                null,
                Map.of("$.answer", "ok", "$.items[0].name", "refund")));

        assertThat(result.passed()).isTrue();
        server.verify();
    }

    @Test
    void failsWhenJsonPathAssertionDoesNotMatch() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        EvalRunner runner = new EvalRunner(restTemplate, new EvalProperties());

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andRespond(withSuccess("{\"answer\":\"other\"}", MediaType.APPLICATION_JSON));

        var result = runner.execute("http://edge.local", new EvalCase(
                "json-path",
                "/chat",
                "GET",
                Map.of(),
                null,
                null,
                Map.of("$.answer", "ok")));

        assertThat(result.passed()).isFalse();
        assertThat(result.error()).isEqualTo("json path assertion failed: $.answer");
        server.verify();
    }

    @Test
    void failsJsonPathAssertionsWhenResponseIsNotJson() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        EvalRunner runner = new EvalRunner(restTemplate, new EvalProperties());

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andRespond(withSuccess("plain text", MediaType.TEXT_PLAIN));

        var result = runner.execute("http://edge.local", new EvalCase(
                "json-path",
                "/chat",
                "GET",
                Map.of(),
                null,
                null,
                Map.of("$.answer", "ok")));

        assertThat(result.passed()).isFalse();
        assertThat(result.error()).isEqualTo("response was not valid JSON");
        server.verify();
    }

    @Test
    void passesWhenSemanticSimilarityIsAboveThreshold() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        EvalRunner runner = new EvalRunner(restTemplate, new EvalProperties());

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andRespond(withSuccess("refund policy allows manual approval for high risk refunds", MediaType.TEXT_PLAIN));

        var result = runner.execute("http://edge.local", new EvalCase(
                "semantic",
                "/chat",
                "GET",
                Map.of(),
                null,
                null,
                Map.of(),
                "high risk refunds require manual approval",
                0.35D));

        assertThat(result.passed()).isTrue();
        server.verify();
    }

    @Test
    void failsWhenSemanticSimilarityIsBelowThreshold() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        EvalRunner runner = new EvalRunner(restTemplate, new EvalProperties());

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andRespond(withSuccess("weather is sunny", MediaType.TEXT_PLAIN));

        var result = runner.execute("http://edge.local", new EvalCase(
                "semantic",
                "/chat",
                "GET",
                Map.of(),
                null,
                null,
                Map.of(),
                "high risk refunds require manual approval",
                0.5D));

        assertThat(result.passed()).isFalse();
        assertThat(result.error()).contains("semantic similarity below threshold");
        server.verify();
    }

    @Test
    void semanticSimilarityTokenizesCjkCharacters() {
        assertThat(EvalRunner.semanticSimilarity("高风险退款需要人工审批", "退款人工审批")).isGreaterThan(0.5D);
    }

    @Test
    void keepsLegacyResultConstructorOracleNeutral() {
        var result = new com.lrj.platform.protocol.eval.EvalCaseResult("case-1", true, 200, null, "ok", 1);

        assertThat(result.oracleMatched()).isTrue();
        assertThat(result.oracleExpected()).isNull();
    }

    @Test
    void passesWhenLlmJudgeScoreIsAboveThreshold() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        EvalRunner runner = new EvalRunner(restTemplate, new EvalProperties(),
                new StubJudge(true, 0.9D), new StubEmbedding(false, 0D));

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andRespond(withSuccess("退款审批需要人工确认", MediaType.TEXT_PLAIN));

        var result = runner.execute("http://edge.local", judgeCase("退款流程说明", 0.7D));

        assertThat(result.passed()).isTrue();
        server.verify();
    }

    @Test
    void failsWhenLlmJudgeScoreIsBelowThreshold() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        EvalRunner runner = new EvalRunner(restTemplate, new EvalProperties(),
                new StubJudge(true, 0.4D), new StubEmbedding(false, 0D));

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andRespond(withSuccess("今天天气不错", MediaType.TEXT_PLAIN));

        var result = runner.execute("http://edge.local", judgeCase("退款流程说明", 0.7D));

        assertThat(result.passed()).isFalse();
        assertThat(result.error()).contains("llm judge score below threshold");
        server.verify();
    }

    @Test
    void skipsLlmJudgeWhenNotConfigured() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        // judge 关闭：即便 case 带 judgeExpected 也不应触发断言。
        EvalRunner runner = new EvalRunner(restTemplate, new EvalProperties(),
                new StubJudge(false, 0.0D), new StubEmbedding(false, 0D));

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andRespond(withSuccess("任意内容", MediaType.TEXT_PLAIN));

        var result = runner.execute("http://edge.local", judgeCase("退款流程说明", 0.7D));

        assertThat(result.passed()).isTrue();
        server.verify();
    }

    @Test
    void usesConfiguredDefaultJudgeThresholdWhenCaseOmitsIt() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        EvalProperties properties = new EvalProperties();
        properties.setJudgeMinScore(0.8D);
        EvalRunner runner = new EvalRunner(restTemplate, properties,
                new StubJudge(true, 0.6D), new StubEmbedding(false, 0D));

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andRespond(withSuccess("部分相关", MediaType.TEXT_PLAIN));

        var result = runner.execute("http://edge.local", judgeCase("退款流程说明", null));

        assertThat(result.passed()).isFalse();
        assertThat(result.error()).contains("0.8");
        server.verify();
    }

    @Test
    void passesWhenEmbeddingSimilarityIsAboveThreshold() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        EvalRunner runner = new EvalRunner(restTemplate, new EvalProperties(),
                new StubJudge(false, 0D), new StubEmbedding(true, 0.92D));

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andRespond(withSuccess("高风险退款需要人工审批", MediaType.TEXT_PLAIN));

        var result = runner.execute("http://edge.local", embeddingCase("退款需要人工审批", 0.75D));

        assertThat(result.passed()).isTrue();
        server.verify();
    }

    @Test
    void failsWhenEmbeddingSimilarityIsBelowThreshold() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        EvalRunner runner = new EvalRunner(restTemplate, new EvalProperties(),
                new StubJudge(false, 0D), new StubEmbedding(true, 0.3D));

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andRespond(withSuccess("完全不相关的内容", MediaType.TEXT_PLAIN));

        var result = runner.execute("http://edge.local", embeddingCase("退款需要人工审批", 0.75D));

        assertThat(result.passed()).isFalse();
        assertThat(result.error()).contains("embedding similarity below threshold");
        server.verify();
    }

    @Test
    void skipsEmbeddingWhenNotConfigured() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        EvalRunner runner = new EvalRunner(restTemplate, new EvalProperties(),
                new StubJudge(false, 0D), new StubEmbedding(false, 0.0D));

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andRespond(withSuccess("任意内容", MediaType.TEXT_PLAIN));

        var result = runner.execute("http://edge.local", embeddingCase("退款需要人工审批", 0.75D));

        assertThat(result.passed()).isTrue();
        server.verify();
    }

    @Test
    void capturesHttpErrorResponse() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        EvalRunner runner = new EvalRunner(restTemplate, new EvalProperties());

        server.expect(once(), requestTo("http://edge.local/chat"))
                .andRespond(withServerError().body("down"));

        var result = runner.execute("http://edge.local", new EvalCase(
                "chat-smoke",
                "/chat",
                "GET",
                Map.of(),
                null));

        assertThat(result.passed()).isFalse();
        assertThat(result.status()).isEqualTo(500);
        assertThat(result.error()).isEqualTo("target returned HTTP 500");
        assertThat(result.responseSnippet()).isEqualTo("down");
        server.verify();
    }

    @Test
    void validatesCaseBeforeSendingRequest() {
        EvalRunner runner = new EvalRunner(new RestTemplate(), new EvalProperties());

        var result = runner.execute("http://edge.local", new EvalCase(
                "",
                "/chat",
                "GET",
                Map.of(),
                null));

        assertThat(result.passed()).isFalse();
        assertThat(result.status()).isZero();
        assertThat(result.error()).isEqualTo("id is required");
    }

    private static EvalCase judgeCase(String judgeExpected, Double judgeMinScore) {
        return new EvalCase(
                "judge",
                "/chat",
                "GET",
                Map.of(),
                null,
                null,
                Map.of(),
                null,
                null,
                judgeExpected,
                judgeMinScore,
                null,
                null);
    }

    private static EvalCase embeddingCase(String embeddingExpected, Double embeddingMinScore) {
        return new EvalCase(
                "embedding",
                "/chat",
                "GET",
                Map.of(),
                null,
                null,
                Map.of(),
                null,
                null,
                null,
                null,
                embeddingExpected,
                embeddingMinScore);
    }

    private record StubJudge(boolean enabled, double score) implements EvalJudge {
        @Override
        public double score(String criteria, String actualResponse) {
            return score;
        }
    }

    private record StubEmbedding(boolean enabled, double similarity) implements EvalEmbeddingComparator {
        @Override
        public double similarity(String expected, String actual) {
            return similarity;
        }
    }

    @Test
    void requiredJudgeCannotBeSkippedEvenAtZeroThreshold() {
        RestTemplate http = new RestTemplate();
        var server = MockRestServiceServer.bindTo(http).build();
        server.expect(requestTo("http://edge.local/chat")).andRespond(withSuccess("ok", MediaType.TEXT_PLAIN));
        EvalProperties settings = new EvalProperties();
        settings.setJudgeRequired(true);
        var result = new EvalRunner(http, settings).execute("http://edge.local", judgeCase("check", 0D));
        assertThat(result.passed()).isFalse();
        assertThat(result.error()).isEqualTo("JUDGE_DISABLED");
        server.verify();
    }

    /** 仅正文参与文本匹配与计分，元数据仍可独立做结构断言。 */
    @Test
    void scoresReplyWithoutSessionMetadata() {
        var rest = new RestTemplate();
        var server = MockRestServiceServer.bindTo(rest).build();
        var runner = new EvalRunner(rest, new EvalProperties());
        var check = new EvalCase("a", "/chat", "GET", Map.of(), "杭州", null,
                Map.of("$.allowed", true), null, null, null, null, null, null, "$.reply");
        String[] bodies = {
                "{\"reply\":\"杭州\",\"tenantId\":\"a\",\"allowed\":true}",
                "{\"reply\":\"杭州\",\"tenantId\":\"b\",\"allowed\":true}",
                "{\"reply\":\"其他\",\"tenantId\":\"杭州\",\"allowed\":true}",
                "{\"reply\":\"杭州\",\"allowed\":false}",
                "{\"allowed\":true}", "{\"reply\":42}", "{\"reply\":\" \"}", "not JSON"
        };
        for (String body : bodies) {
            server.expect(requestTo("http://edge.local/chat")).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
        }
        server.expect(requestTo("http://edge.local/chat")).andRespond(withServerError().body("private metadata"));
        for (int i = 0; i < bodies.length; i++) {
            var result = runner.execute("http://edge.local", check);
            assertThat(result.passed()).isEqualTo(i < 2);
            if (i < 2) assertThat(result.responseSnippet()).isEqualTo("杭州");
            if (i >= 4) assertThat(result.responseSnippet()).isNull();
        }
        var failed = runner.execute("http://edge.local", check);
        assertThat(failed.status()).isEqualTo(500);
        assertThat(failed.responseSnippet()).isNull();
        assertThat(EvalRunner.semanticSimilarity("杭州", "杭州")).isEqualTo(1.0);
        assertThat(EvalRunner.semanticSimilarity("杭州", "上海")).isZero();
        server.verify();
    }
}
