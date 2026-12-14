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
        var rows = snapshot.ranked().stream().limit(limit).toList().reversed();
        return new Recall(owner.tenantId(), owner.userId(), snapshot.enabled(), snapshot.generation(),
                rows.stream().map(GovernedProfileStore.Entry::text).toList(), snapshot.autoExtract(),
                rows.stream().map(GovernedProfileStore.Entry::recordId).toList(),
                rows.stream().map(GovernedProfileStore.Entry::version).toList());
    }

    /** 仅向已授权的内部调用提供有界重排集合，不发送待审核内容、审计或其他用户的标识。 */
    @GetMapping("/pool")
    public Pool pool() {
        var owner = owner();
        var snapshot = store().snapshot(owner.tenantId(), owner.userId());
        var rows = snapshot.ranked().stream().limit(50).toList();
        return new Pool(owner.tenantId(), owner.userId(), snapshot.enabled(), snapshot.generation(),
                rows.stream().map(GovernedProfileStore.Entry::recordId).toList(),
                rows.stream().map(GovernedProfileStore.Entry::text).toList(),
                (int) rows.stream().filter(GovernedProfileStore.Entry::pinned).count(), limit,
                snapshot.autoExtract(), rows.stream().map(GovernedProfileStore.Entry::version).toList());
    }

    /** 持久索引使用完整的有界授权快照，保持旧重排接口的 50 条契约。 */
    @GetMapping("/index-pool")
    public IndexPool indexPool() {
        var owner = owner();
        var snapshot = store().snapshot(owner.tenantId(), owner.userId());
        var rows = snapshot.ranked();
        return new IndexPool(owner.tenantId(), owner.userId(), snapshot.enabled(), snapshot.generation(),
                rows.stream().map(GovernedProfileStore.Entry::text).toList(),
                rows.stream().map(GovernedProfileStore.Entry::recordId).toList(),
                (int) rows.stream().filter(GovernedProfileStore.Entry::pinned).count(), limit,
                snapshot.autoExtract(), rows.stream().map(GovernedProfileStore.Entry::version).toList());
    }

    public record IndexPool(String tenantId, String userId, boolean enabled, long generation,
                            List<String> facts, List<Long> recordIds, int pinnedCount, int recallLimit, boolean autoExtract, List<Long> versions) {}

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

    /** 新版自动提取走批量入口，保留原单条入口供显式偏好和旧客户端使用。 */
    @PostMapping("/batch")
    public Proposal proposeBatch(@RequestBody MemoryProposalBatch batch) {
        var owner = owner();
        if (!batch.valid()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return new Proposal(store().offerBatch(owner.tenantId(), owner.userId(), batch));
    }

    /** 只允许普通画像召回计数，不接受其他用户或作用域。 */
    @PostMapping("/used")
    public Usage used(@RequestBody Selection selection) {
        var me = owner();
        return new Usage(selection.generation() != null && store().used(me.tenantId(), me.userId(),
                selection.generation(), selection.recordIds(), selection.versions()));
    }

    public record Selection(Long generation, List<Long> recordIds, List<Long> versions) {}
    public record Usage(boolean valid) {}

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

    public record Recall(String tenantId, String userId, boolean enabled, long generation, List<String> facts, boolean autoExtract, List<Long> recordIds, List<Long> versions) {}
    public record Pool(String tenantId, String userId, boolean enabled, long generation, List<Long> recordIds,
                       List<String> facts, int pinnedCount, int recallLimit, boolean autoExtract, List<Long> versions) {}
    public record Candidate(String chatId, String text, Long generation) {}
    public record Proposal(boolean pending) {}
}
