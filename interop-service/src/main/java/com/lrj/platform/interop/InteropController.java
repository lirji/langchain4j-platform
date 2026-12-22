package com.lrj.platform.interop;

import com.lrj.platform.protocol.interop.AgentCard;
import com.lrj.platform.protocol.interop.McpToolCallReply;
import com.lrj.platform.protocol.interop.McpToolCallRequest;
import com.lrj.platform.protocol.interop.McpToolDescriptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.SerializationFeature;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * interop-service 的 MCP 互操作入口：对外暴露 Agent Card（{@code /interop/agent-card}、
 * {@code /interop/a2a/agent-card}）与 MCP 工具面（{@code /interop/mcp/tools}、
 * {@code /interop/mcp/tools/{toolName}}、{@code /interop/mcp/call}）。工具目录来自
 * {@link InteropToolRegistry}，工具调用经 {@link InteropToolDispatcher} 转发到 AgentScope。
 */
@RestController
public class InteropController {

    private static final JsonMapper CANONICAL = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(InteropController.class);

    /** 工具名、说明与入参结构共同标识工具契约，映射遍历顺序不影响版本。 */
    static String contract(McpToolDescriptor tool) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(CANONICAL.writeValueAsBytes(tool));
            return "\"" + java.util.HexFormat.of().formatHex(digest) + "\"";
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private final InteropToolRegistry registry;
    private final InteropToolDispatcher dispatcher;

    public InteropController(InteropToolRegistry registry, InteropToolDispatcher dispatcher) {
        this.registry = registry;
        this.dispatcher = dispatcher;
    }

    @GetMapping("/interop/agent-card")
    public AgentCard agentCard() {
        return buildAgentCard();
    }

    @GetMapping("/interop/a2a/agent-card")
    public AgentCard a2aAgentCard() {
        return buildAgentCard();
    }

    private AgentCard buildAgentCard() {
        return new AgentCard(
                "langchain4j-platform",
                "Platform agent interoperability surface backed by service-net tools.",
                "0.1.0",
                concat(
                        "a2a.agent-card",
                        "mcp.tools.list",
                        "mcp.tools.call"),
                Map.of(
                        "agentCard", "/interop/agent-card",
                        "a2aAgentCard", "/interop/a2a/agent-card",
                        "mcpTools", "/interop/mcp/tools",
                        "mcpTool", "/interop/mcp/tools/{toolName}",
                        "mcpCall", "/interop/mcp/call"));
    }

    @GetMapping("/interop/mcp/tools")
    public List<McpToolDescriptor> tools() {
        return registry.tools();
    }

    @GetMapping("/interop/mcp/tools/{toolName}")
    public ResponseEntity<?> tool(@PathVariable String toolName) {
        return registry.find(toolName)
                .<ResponseEntity<?>>map(tool -> ResponseEntity.ok().eTag(contract(tool)).body(tool))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "unknown tool")));
    }

    /** 保留原有直接调用方式。 */
    public ResponseEntity<?> call(McpToolCallRequest request) {
        return call(request, null);
    }

    /** 客户端可要求精确匹配已审核的工具契约，冲突时在分发前拒绝，不记录入参或结果。 */
    @PostMapping("/interop/mcp/call")
    public ResponseEntity<?> call(@RequestBody McpToolCallRequest request,
                                  @RequestHeader(value="If-Match", required=false) String expected) {
        String version = null;
        if (request != null && request.tool() != null && !request.tool().isBlank()) {
            var descriptor = registry.find(request.tool());
            if (descriptor.isEmpty()) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(new McpToolCallReply(request.tool(), false, null, "unknown tool"));
            }
            version = contract(descriptor.get());
            if (expected != null && !expected.equals(version)) {
                LOG.warn("MCP contract mismatch tool={} version={}", descriptor.get().name(), version);
                return ResponseEntity.status(HttpStatus.PRECONDITION_FAILED)
                        .body(new McpToolCallReply(request.tool(), false, null, "tool contract changed"));
            }
        }
        McpToolCallReply reply = dispatcher.dispatch(request);
        if (version != null) LOG.info("MCP call tool={} version={} success={}", request.tool(), version, reply.success());
        if (reply.success()) {
            return ResponseEntity.ok(reply);
        }
        if (request == null || request.tool() == null || request.tool().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", reply.error()));
        }
        HttpStatus status = "unknown tool".equals(reply.error()) ? HttpStatus.NOT_FOUND : HttpStatus.BAD_GATEWAY;
        if ("goal is required".equals(reply.error())) {
            status = HttpStatus.BAD_REQUEST;
        }
        return ResponseEntity.status(status).body(reply);
    }

    private List<String> concat(String... builtIns) {
        java.util.ArrayList<String> capabilities = new java.util.ArrayList<>(List.of(builtIns));
        capabilities.addAll(registry.capabilityNames());
        return List.copyOf(capabilities);
    }
}
