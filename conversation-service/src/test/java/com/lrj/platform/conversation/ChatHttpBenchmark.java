package com.lrj.platform.conversation;

import com.lrj.platform.security.InternalToken;
import com.lrj.platform.security.TenantContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 手工基线。真实对话应用绑定回环随机端口，只有知识库和模型使用确定性的 HTTP 替身。 */
class ChatHttpBenchmark {
    private static final List<String> QUESTIONS = List.of(
            "星河展厅周几开放？", "云杉图书馆可以借几本书？", "晨光班车几点出发？", "青玉会议室在哪一层？");
    private static final List<String> TENANTS = List.of("t0", "t1");
    private static final int COUNT = 48;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger retrievals = new AtomicInteger();
    private final AtomicInteger calls = new AtomicInteger();
    private final String secret = UUID.randomUUID().toString();
    private final InternalToken tokens = new InternalToken(secret, Duration.ofMinutes(5));

    @Test
    void chat() throws Exception {
        var stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor();
             var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                     .connectTimeout(Duration.ofSeconds(2)).build()) {
            stub.setExecutor(workers);
            stub.createContext("/rag/query", this::knowledge);
            stub.createContext("/v1/chat/completions", this::model);
            stub.start();
            String base = "http://127.0.0.1:" + stub.getAddress().getPort();
            try (var context = SpringApplication.run(ConversationServiceApplication.class,
                    "--server.address=127.0.0.1", "--server.port=0", "--management.server.port=-1",
                    "--spring.cloud.config.enabled=false", "--platform.security.jwt-secret=" + secret,
                    "--platform.security.authentication-required=true", "--platform.security.allow-api-key-fallback=false",
                    "--platform.gateway.base-url=" + base + "/v1", "--platform.gateway.api-key=fixture",
                    "--platform.gateway.model-name=chat-default", "--app.token-budget.store=in-memory",
                    "--app.conversation.rag.enabled=true", "--app.conversation.rag.knowledge-base-url=" + base,
                    "--app.conversation.memory.store=in-memory", "--app.conversation.memory.profile.enabled=false",
                    "--app.conversation.memory.profile.store=in-memory", "--app.conversation.semantic-cache.store=in-memory",
                    "--app.conversation.router.enabled=false", "--app.conversation.mcp.enabled=false",
                    "--app.conversation.history-aware.enabled=false", "--app.conversation.grounding.enabled=false",
                    "--app.conversation.shadow.enabled=false", "--app.chat.cascade.enabled=false")) {
                int port = ((WebServerApplicationContext) context).getWebServer().getPort();
                run(http, port, 8, 0, 8);
                for (int round = 1; round <= 3; round++) {
                    for (int concurrency : new int[]{1, 8}) run(http, port, concurrency, round, COUNT);
                }
            }
        } finally {
            stub.stop(0);
        }
    }

    private void knowledge(HttpExchange exchange) throws IOException {
        retrievals.incrementAndGet();
        String tenant = tokens.verify(exchange.getRequestHeaders().getFirst("X-Internal-Token")).tenantId();
        String query = json.readTree(exchange.getRequestBody()).path("query").asString();
        int index = QUESTIONS.indexOf(query);
        respond(exchange, 10, Map.of("query", query, "tenantId", tenant, "hits", List.of(Map.of(
                "id", "doc", "score", 1.0, "docId", "doc", "source", "fixture", "text", marker(tenant, index)))));
    }

    private void model(HttpExchange exchange) throws IOException {
        calls.incrementAndGet();
        String messages = json.readTree(exchange.getRequestBody()).path("messages").toString();
        String reply = "missing";
        for (int i = 0; i < QUESTIONS.size(); i++) {
            for (String tenant : TENANTS) {
                String marker = marker(tenant, i);
                if (messages.contains(marker) && messages.contains(QUESTIONS.get(i))) {
                    reply = reply.equals("missing") ? marker : "ambiguous";
                }
            }
        }
        respond(exchange, 40, Map.of("id", "fixture", "model", "chat-default", "object", "chat.completion",
                "choices", List.of(Map.of("index", 0, "finish_reason", "stop",
                        "message", Map.of("role", "assistant", "content", reply))),
                "usage", Map.of("prompt_tokens", 10, "completion_tokens", 5, "total_tokens", 15)));
    }

    private void respond(HttpExchange exchange, long delay, Object response) throws IOException {
        try (exchange) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            byte[] bytes = json.writeValueAsBytes(response);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private static String marker(String tenant, int i) {
        return "proof-" + tenant + "-" + i;
    }

    private void run(HttpClient http, int port, int concurrency, int round, int count) throws Exception {
        int initialCalls = calls.get();
        int initialRetrievals = retrievals.get();
        List<Future<Long>> results = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(concurrency)) {
            for (int i = 0; i < count; i++) {
                // 同一道题在相邻请求中分属两个租户，拒绝来自其他租户的检索证据。
                int index = (i / TENANTS.size()) % QUESTIONS.size();
                String tenant = TENANTS.get(i % TENANTS.size());
                String chat = "bench-" + round + "-" + concurrency + "-" + i;
                results.add(pool.submit(() -> request(http, port, tenant, index, chat)));
            }
        }
        long[] times = new long[count];
        for (int i = 0; i < count; i++) times[i] = results.get(i).get();
        int models = calls.get() - initialCalls;
        int rag = retrievals.get() - initialRetrievals;
        // 耗时只统计正确响应，错误率以全部尝试为分母。
        long[] ok = Arrays.stream(times).filter(t -> t >= 0).sorted().toArray();
        int errors = count - ok.length;
        System.out.printf(java.util.Locale.ROOT,
                "CHAT round=%d concurrency=%d requests=%d p50_ms=%.2f p95_ms=%.2f errors=%d error_pct=%.2f retrievals=%d models=%d%n",
                round, concurrency, count, percentile(ok, 50), percentile(ok, 95), errors, 100.0 * errors / count, rag, models);
        verify(count, errors, rag, models);
    }

    /** 调用量独立于返回内容校验，避免漏检降级或额外重试。 */
    static void verify(int count, int errors, int rag, int models) {
        assertEquals(0, errors, "请求失败或响应校验未通过");
        assertEquals(count, rag, "检索调用总量异常");
        assertEquals(count, models, "模型调用总量异常");
    }

    static double percentile(long[] sorted, int percent) {
        if (sorted.length == 0) return Double.NaN;
        return sorted[(sorted.length * percent - 1) / 100] / 1_000_000.0;
    }

    private long request(HttpClient http, int port, String tenant, int index, String chat) throws InterruptedException {
        String jwt = tokens.mint(new TenantContext.Tenant(tenant, "reader", Set.of("chat")));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/chat?chatId=" + chat))
                .timeout(Duration.ofSeconds(5)).header("X-Internal-Token", jwt).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("message", QUESTIONS.get(index))))).build();
        try {
            long start = System.nanoTime();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            long elapsed = System.nanoTime() - start;
            return valid(response.statusCode(), response.body(), tenant, index, chat) ? elapsed : -1;
        } catch (IOException e) {
            return -1;
        }
    }

    boolean valid(int status, String payload, String tenant, int index, String chat) {
        if (status != 200) return false;
        try {
            var body = json.readTree(payload);
            return body != null && marker(tenant, index).equals(body.path("reply").asString(""))
                    && chat.equals(body.path("chatId").asString(""))
                    && tenant.equals(body.path("tenantId").asString(""))
                    && "reader".equals(body.path("userId").asString(""));
        } catch (tools.jackson.core.JacksonException e) {
            return false;
        }
    }
}
