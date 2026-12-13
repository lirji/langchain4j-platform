package com.lrj.platform.agent;

import com.lrj.platform.protocol.agent.AgentRunReply;
import com.lrj.platform.protocol.agent.AgentRunRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * {@code /agent/run} 同步入口。校验 {@link AgentRunRequest#goal()} 非空后交给 {@link DeepAgentService}
 * 跑一轮 ReAct 循环，再经 {@link AgentRunMapper} 转成 {@link AgentRunReply} 返回（含逐步 thought/action/observation
 * 与 finalAnswer、stopReason）。由 {@code app.agent.enabled} 门控（默认开）。
 */
@RestController
@ConditionalOnProperty(name = "app.agent.enabled", havingValue = "true", matchIfMissing = true)
public class AgentController {

    private final DeepAgentService agent;

    public AgentController(DeepAgentService agent) {
        this.agent = agent;
    }

    public ResponseEntity<?> run(AgentRunRequest request) {
        return run(request, null);
    }

    /** 请求键只保护退款写入，不缓存整次模型回复。 */
    @PostMapping("/agent/run")
    public ResponseEntity<?> run(@RequestBody AgentRunRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        if (request.goal() == null || request.goal().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "goal is required"));
        }
        DeepAgentService.Run run = agent.run(request.goal(), RefundOperation.fromHeader(key));
        return ResponseEntity.ok(AgentRunMapper.toReply(run));
    }
}
