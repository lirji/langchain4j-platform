package com.lrj.platform.gateway;

import com.lrj.platform.security.TenantContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import org.slf4j.MDC;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 每个实际 HTTP 调用一份元数据。异步响应不重新读取租户，凭据只用于原地址的只读查单。 */
final class NexusCall {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient LOOKUP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final Map<String,Object> data = new LinkedHashMap<>();
    private final Path directory;
    private final String key;
    private final java.net.http.HttpRequest lookup;
    private boolean terminal;
    private Integer input, output;

    NexusCall(String base, Map<String,List<String>> headers, String alias, Path directory, String app) {
        this.directory = directory;
        key = UUID.fromString(header(headers, "Idempotency-Key")).toString();
        String project = header(headers, "X-Expected-Project");
        lookup = java.net.http.HttpRequest.newBuilder(URI.create(base.replaceFirst("/$", "") + "/requests/by-key"))
                .timeout(Duration.ofMillis(1500)).header("Authorization", header(headers, "Authorization"))
                .header("X-Expected-Project", project).header("Idempotency-Key", key).GET().build();
        var actor = TenantContext.current();
        data.put("at", System.currentTimeMillis());
        data.put("project", Integer.parseInt(project));
        data.put("key", key);
        data.put("app", app);
        data.put("step", alias);
        data.put("tenant", tag(actor.tenantId()));
        data.put("user", tag(actor.tenantId() + "/" + actor.userId()));
        if (actor.department() != null) data.put("department", tag(actor.tenantId() + "/" + actor.department()));
        var parent = header(headers, "traceparent");
        var run = parent.matches("[0-9a-f]{2}-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}")
                ? parent.substring(3, 35) : Optional.ofNullable(MDC.get("traceId")).orElse(MDC.get("workspaceTrace"));
        data.put("run", run == null ? key : tag(run));
        data.put("outcome", "UNCONFIRMED");
        save(true);
    }

    private static String tag(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    private static String header(Map<String,List<String>> headers, String name) {
        return headers.entrySet().stream().filter(e -> name.equalsIgnoreCase(e.getKey()))
                .flatMap(e -> e.getValue().stream()).findFirst().orElse("");
    }

    synchronized void opened(Map<String,List<String>> headers) {
        String id = header(headers, "X-Request-Id");
        if (id.matches("[0-9a-f-]{36}")) data.put("request", id);
        String model = header(headers, "X-Nexus-Model");
        if (model.matches("[a-zA-Z0-9._/-]{1,128}")) data.put("model", model);
        String revision = header(headers, "X-Route-Revision");
        if (revision.matches("[1-9][0-9]{0,17}")) data.put("revision", Long.parseLong(revision));
    }

    // 只保留用量，不保存回答。格式错误由原 SDK 处理。
    synchronized void readUsage(String body) {
        if (body == null || !body.contains("\"usage\"")) return;
        try { usage(JSON.readTree(body).path("usage"), "prompt_tokens", "completion_tokens"); }
        catch (RuntimeException ignored) { /* 未知用量保持待核 */ }
    }

    private void usage(JsonNode body, String in, String out) {
        var a = body.path(in);
        var b = body.path(out);
        if (a.isIntegralNumber() && b.isIntegralNumber() && a.canConvertToInt() && b.canConvertToInt()
                && a.intValue() >= 0 && b.intValue() >= 0) {
            input = a.intValue();
            output = b.intValue();
        }
    }

    /** 丢失响应时只发送 GET，绝不复发推理。缺少终态或可信用量时保留待核。 */
    synchronized void finish(Throwable error, boolean complete) {
        if (terminal) return;
        terminal = true;
        data.put("delivered", complete);
        if (complete && input != null && data.containsKey("request")) data.put("outcome", "SUCCEEDED");
        else if (!(error instanceof dev.langchain4j.exception.HttpException http
                && http.statusCode() < 500 && http.statusCode() != 409)) {
            try {
                var reply = LOOKUP.send(lookup, HttpResponse.BodyHandlers.ofString());
                if (reply.statusCode() == 200 && reply.body().length() < 16384) {
                    var record = JSON.readTree(reply.body());
                    String id = UUID.fromString(record.path("request").asString()).toString();
                    String state = record.path("outcome").asString();
                    if (id.equals(data.getOrDefault("request", id))
                            && Set.of("SUCCEEDED","FAILED","CANCELLED","UNKNOWN","UNCONFIRMED").contains(state)) {
                        data.put("request", id);
                        data.put("outcome", state);
                        input = output = null;
                        usage(record, "input_tokens", "output_tokens");
                        if ("SUCCEEDED".equals(state) && input != null && error != null) {
                            error.addSuppressed(new NexusRecovery((long) input + output));
                        }
                    }
                }
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            catch (Exception ignored) { /* 回执可能迟到，按原键对账 */ }
        }
        if (input != null) {
            data.put("input", input);
            data.put("output", output);
        }
        save(false);
    }

    /** 先写临时文件再原子替换。初始写入失败禁止发送，终态写入失败保留原待核记录。 */
    private void save(boolean first) {
        if (directory == null) return;
        try {
            var tmp = Files.createTempFile(directory, ".event-", ".tmp");
            try {
                Files.write(tmp, JSON.writeValueAsBytes(data));
                Files.move(tmp, directory.resolve(key + ".json"), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(tmp); }
        } catch (Exception failure) {
            if (first) throw new IllegalStateException("推理计量目录不可写", failure);
            org.slf4j.LoggerFactory.getLogger(NexusCall.class).warn("推理回执待核，操作号 {}", key);
        }
    }
}
