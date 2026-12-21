package com.lrj.platform.gateway;

import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.openai.OpenAiChatResponseMetadata;
import java.util.TreeMap;

/** 仅提取可回查的响应元数据，禁止保存整份 HTTP 消息。 */
public record NexusReceipt(String request, int project, String deployment, long revision) {
    public static NexusReceipt from(ChatResponse response) {
        if (!(response.metadata() instanceof OpenAiChatResponseMetadata metadata)
                || metadata.rawHttpResponse() == null) return null;
        var headers = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        metadata.rawHttpResponse().headers().forEach((name, values) -> {
            if (values.size() == 1) headers.put(name, values.getFirst());
        });
        var id = headers.getOrDefault("X-Request-Id", "");
        var model = headers.getOrDefault("X-Nexus-Model", "");
        if (!id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                || !model.matches("[A-Za-z0-9._:/-]{1,128}")) return null;
        try {
            int project = Integer.parseInt(headers.get("X-Nexus-Project"));
            long revision = Long.parseLong(headers.get("X-Route-Revision"));
            return project > 0 && revision > 0 ? new NexusReceipt(id, project, model, revision) : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
