package com.lrj.platform.channel;

import com.lrj.platform.security.TenantContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Set;

/** 出站核对仅限本租户渠道管理员，不返回目标、消息内容、请求摘要或凭据。 */
@RestController
@RequestMapping("/channel/deliveries")
@ConditionalOnProperty(name = "channel.delivery.enabled", havingValue = "true")
public class OutboundDeliveryController {
    private final OutboundDeliveryJournal journal;

    OutboundDeliveryController(OutboundDeliveryJournal journal) {
        this.journal = journal;
    }

    /** 展示登记代次和原消息 ID，供下游查证。 */
    @GetMapping
    public ResponseEntity<?> list(@RequestParam(defaultValue = "UNKNOWN") String status,
                                  @RequestParam(defaultValue = "50") int limit) {
        var actor = TenantContext.current();
        if (!actor.hasScope("channel.admin")) return ResponseEntity.status(403).build();
        if (!Set.of("UNKNOWN", "SENDING", "READY", "SENT", "ACCEPTED").contains(status)) {
            return ResponseEntity.badRequest().build();
        }
        return ResponseEntity.ok(journal.list(actor.tenantId(), status, limit).stream().map(e ->
                new Status(e.deliveryKey(), e.messageId(), e.traceId(), e.statusCode(),
                        e.attempt(), e.updatedAt())).toList());
    }

    /** 核对操作不直接发送。明确未送达时仅允许后续原事件重放一次。 */
    @PostMapping("/{key}/review")
    public ResponseEntity<Void> review(@PathVariable String key, @RequestBody Review input) {
        var actor = TenantContext.current();
        if (!actor.hasScope("channel.admin")) return ResponseEntity.status(403).build();
        if (!key.matches("[0-9a-f]{64}") || input.attempt() < 1 || input.delivered() == null
                || input.evidence() == null || !input.evidence().matches("[A-Za-z0-9_.:-]{1,96}")) {
            return ResponseEntity.badRequest().build();
        }
        boolean changed = journal.review(actor.tenantId(), key, input.attempt(), input.delivered(),
                actor.userId(), input.evidence());
        return ResponseEntity.status(changed ? 204 : 409).build();
    }

    public record Review(int attempt, Boolean delivered, String evidence) {}
    public record Status(String key, String messageId, String traceId, String status, int attempt, long updatedAt) {}
}
