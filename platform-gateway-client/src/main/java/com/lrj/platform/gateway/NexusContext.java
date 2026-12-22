package com.lrj.platform.gateway;

import dev.langchain4j.http.client.HttpRequest;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

/** 启用时按 UTF-8 原始报文保守计量，工具定义、系统提示和当前轮永远保留。 */
final class NexusContext {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 每个输入字节按最多一个 Token 预留，另留消息封装开销。不能放下当前轮则明确拒绝。 */
    static HttpRequest fit(HttpRequest request, int window, int output) {
        if (window == 0) return request;
        var payload = JSON.readTree(request.body());
        if (!(payload.path("messages") instanceof ArrayNode rows)) {
            throw new IllegalArgumentException("上下文缺少消息");
        }
        int reserve = Math.max(output, Math.max(payload.path("max_tokens").asInt(0),
                payload.path("max_completion_tokens").asInt(0)));
        byte[] body = request.body().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        boolean trimmed = false;
        while (rows.size() > 32 || (long)body.length + reserve + rows.size() * 16L > window) {
            int first = -1, next = -1;
            for (int i = 0; i < rows.size(); i++) {
                String role = rows.get(i).path("role").asString("");
                if ("user".equals(role)) {
                    if (first >= 0) { next = i; break; }
                    first = i;
                }
            }
            if (next < 0) throw new IllegalArgumentException("当前问题、系统提示或工具超过上下文预算");
            // 整轮移除，避免遗留无对应调用的工具结果。轮间系统消息不参与裁剪。
            for (int i = next - 1; i >= first; i--) {
                String role = rows.get(i).path("role").asString("");
                if (!"system".equals(role) && !"developer".equals(role)) rows.remove(i);
            }
            trimmed = true;
            body = JSON.writeValueAsBytes(payload);
        }
        if (!trimmed) return request;
        return HttpRequest.builder().url(request.url()).method(request.method()).headers(request.headers())
                .body(new String(body, java.nio.charset.StandardCharsets.UTF_8)).build();
    }
}
