package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.security.TenantContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/** Agent 对话只读取已生效画像，用户显式提交的事实仍须走原有治理流程。 */
@RestController
@RequestMapping("/internal/agent-memory")
public class AgentMemoryController {
    private final ObjectProvider<UserProfileStore> stores;
    private final int limit;

    public AgentMemoryController(ObjectProvider<UserProfileStore> stores,
                                 @Value("${app.conversation.memory.profile.recall-limit:12}") int limit) {
        this.stores = stores;
        this.limit = Math.clamp(limit, 0, 50);
    }

    /** 代次和可见事实来自同一次快照，避免把旧对话绑定到清空后的新代次。 */
    @GetMapping
    public Recall recall() {
        var owner = owner();
        var snapshot = store().snapshot(owner.tenantId(), owner.userId());
        var facts = snapshot.activeItems().stream().map(MemoryItem::text).toList();
        return new Recall(owner.tenantId(), owner.userId(), snapshot.enabled(), snapshot.generation(),
                facts.subList(Math.max(0, facts.size() - limit), facts.size()));
    }

    /** 只写入待确认候选。用户在生成期间停用或遗忘时由存储层原子拒绝旧代次。 */
    @PostMapping
    public Proposal propose(@RequestBody Candidate request) {
        var owner = owner();
        if (request.generation() == null || request.generation() < 0 || request.text() == null
                || request.text().length() > 2000 || ProfileMemoryText.normalize(request.text()).isBlank()
                || request.chatId() == null || !request.chatId().matches("[A-Za-z0-9_-]{1,96}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        String text = request.text().strip();
        var item = new MemoryItem(Integer.toHexString(ProfileMemoryText.normalize(text).hashCode()),
                text, "preference", System.currentTimeMillis(), request.chatId());
        return new Proposal(store().offer(owner.tenantId(), owner.userId(), item, request.generation()));
    }

    private TenantContext.Tenant owner() {
        var owner = TenantContext.current();
        if (!owner.hasScope("agent") || !owner.hasScope("chat")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return owner;
    }

    private GovernedProfileStore store() {
        if (stores.getIfAvailable() instanceof GovernedProfileStore governed) return governed;
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
    }

    public record Recall(String tenantId, String userId, boolean enabled, long generation, List<String> facts) {}
    public record Candidate(String chatId, String text, Long generation) {}
    public record Proposal(boolean pending) {}
}
