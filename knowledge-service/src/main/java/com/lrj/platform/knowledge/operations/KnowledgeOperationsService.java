package com.lrj.platform.knowledge.operations;

import com.lrj.platform.security.TenantContext;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import static com.lrj.platform.knowledge.operations.KnowledgeOperations.*;

/** 运营应用服务：所有用户决策都经过状态/权限/版本校验，不自动发布模型生成内容。 */
public class KnowledgeOperationsService {
    private final JdbcKnowledgeOperationsStore store;
    private final Clock clock;
    public KnowledgeOperationsService(JdbcKnowledgeOperationsStore store, Clock clock) {
        this.store = store; this.clock = clock;
    }
    /** 主动反馈仅绑定认证用户，客户端不能伪造租户与提交者。 */
    public Feedback feedback(TenantContext.Tenant actor, FeedbackInput input) {
        return store.feedback(actor.tenantId(), actor.userId(), input, clock.millis());
    }
    /** 管理与本人视图共享查询逻辑，但只有管理视图可省略作者过滤。 */
    public List<Feedback> feedbacks(TenantContext.Tenant actor, boolean inbox, String before, int limit) {
        if (inbox) requireAdmin(actor);
        return store.feedbacks(actor.tenantId(), inbox ? null : actor.userId(), before, limit);
    }
    /** 只使用本人同题的近期反馈选择更完整的召回策略，不能改变文档权限或排序分值。 */
    public boolean retryWithFullRecall(TenantContext.Tenant actor, String question) {
        if (actor.userId() == null || actor.userId().isBlank()) return false;
        long now = clock.millis();
        long from = now - java.time.Duration.ofDays(7).toMillis();
        return feedbacks(actor, false, "~", 32).stream()
                .filter(row -> row.createdAt() >= from && row.createdAt() <= now
                        && actor.tenantId().equals(row.tenantId()) && actor.userId().equals(row.userId())
                        && question.strip().equals(row.input().question().strip()))
                .max(java.util.Comparator.comparingLong(Feedback::createdAt)
                        .thenComparing(row -> row.input().reason() == Reason.HELPFUL))
                .map(row -> row.input().reason() != Reason.HELPFUL).orElse(false);
    }

    public record Quality(int feedback, int helpful, int problems, int resolved,
                          boolean feedbackLimited, boolean candidatesLimited) {}

    /** 只在已授权租户内关联问题与已完成在线复查的修订，多次修订同一反馈按一条计。 */
    public Quality quality(TenantContext.Tenant actor, int days) {
        requireAdmin(actor);
        if (days < 1 || days > 30) throw new IllegalArgumentException("invalid window");
        long from = clock.millis() - java.time.Duration.ofDays(days).toMillis();
        var feedback = store.feedbacks(actor.tenantId(), null, "~", 100);
        var candidates = store.list(actor.tenantId(), "~", 100);
        var problems = new java.util.HashSet<String>();
        int helpful = 0;
        for (Feedback row : feedback) {
            if (row.createdAt() < from) continue;
            if (row.input().reason() == Reason.HELPFUL) helpful++;
            else problems.add(row.id());
        }
        int count = problems.size();
        for (Candidate row : candidates) {
            if (row.status() == Status.PUBLISHED && row.probe() != null && row.probe().successful()) {
                problems.remove(row.feedbackId());
            }
        }
        return new Quality(count + helpful, helpful, count, count - problems.size(),
                feedback.size() == 100, candidates.size() == 100);
    }

    /** 来源反馈必须属于同租户；未信任模型/客户端提供任何已通过标志。 */
    public Candidate create(TenantContext.Tenant actor, CandidateInput input) {
        requireAdmin(actor);
        if (input.feedbackId() != null) store.feedback(actor.tenantId(), input.feedbackId()).orElseThrow(OperationsException::missing);
        var candidate = Candidate.create(actor.tenantId(), actor.userId(), input.feedbackId(), null,
                "ops-" + UUID.randomUUID(), input.draft(), clock.millis());
        return store.create(candidate, input.idempotencyKey(), store.fingerprint(input));
    }
    /** 同时核对管理权限和租户，资源ID本身不能授予访问权。 */
    public Candidate get(TenantContext.Tenant actor, String id) {
        requireAdmin(actor); return store.get(actor.tenantId(), id).orElseThrow(OperationsException::missing);
    }
    /** 管理列表同样受租户边界保护，不能只在详情校验。 */
    public List<Candidate> list(TenantContext.Tenant actor, String before, int limit) {
        requireAdmin(actor); return store.list(actor.tenantId(), before, limit);
    }
    /** 只聚合当前候选关联文档的真实主动反馈，不把反馈数量当作完整线上质量指标。 */
    public java.util.Map<String, Long> feedbackSummary(TenantContext.Tenant actor, String id) {
        Candidate candidate = get(actor, id);
        return store.feedbackSummary(actor.tenantId(), candidate.documentId());
    }
    /** 先授权候选再读审计，防止日志侧泄露其他租户操作。 */
    public List<Audit> history(TenantContext.Tenant actor, String id, int limit) {
        get(actor, id); return store.audit(actor.tenantId(), id, limit);
    }
    /** 编辑使旧评测、审核及探针失效；已经发起发布的内容不能原地修改。 */
    public Candidate edit(TenantContext.Tenant actor, String id, long version, Draft draft) {
        var current = version(actor, id, version);
        editable(current);
        if (draft == null) throw new IllegalArgumentException("draft required");
        return store.save(current.change(draft, Status.DRAFT, null, null, null, actor.userId(), clock.millis()), version, "EDIT");
    }
    /** 真实执行确定性内容契约检查，不把它冒充语义正确性或线上检索质量。 */
    public Candidate evaluate(TenantContext.Tenant actor, String id, long version) {
        var current = version(actor, id, version); editable(current);
        List<CheckResult> results = current.draft().checks().stream().map(check -> {
            boolean passed = current.draft().content().contains(check.requiredText());
            return new CheckResult(check.question(), passed, passed ? "required_text_present" : "required_text_missing");
        }).toList();
        var evidence = new Evidence("CONTENT_CONTRACT", store.fingerprint(current.draft()), results.size(),
                (int) results.stream().filter(CheckResult::passed).count(), clock.millis(), results);
        return store.save(current.change(current.draft(), evidence.successful() ? Status.EVALUATED : Status.DRAFT,
                evidence, null, null, actor.userId(), clock.millis()), version, "EVALUATE");
    }
    /** 仅允许租户知识管理员分派修订，空白负责人表示当前认领人。 */
    public Candidate assign(TenantContext.Tenant actor, String id, long expected, String owner) {
        Candidate current = version(actor, id, expected);
        if (current.status() == Status.PUBLISHING || current.probe() != null && current.probe().successful())
            throw OperationsException.conflict();
        String name = owner == null || owner.isBlank() ? actor.userId() : owner.strip();
        required(name, 128, "assignee");
        return store.save(current.assign(name, actor.userId(), clock.millis()), expected, "ASSIGN");
    }

    private Candidate version(TenantContext.Tenant actor, String id, long expected) {
        var current = get(actor, id);
        if (expected < 0 || current.version() != expected) throw OperationsException.conflict();
        return current;
    }
    private static void requireAdmin(TenantContext.Tenant actor) {
        if (!actor.hasScope("ingest")) throw new OperationsException("forbidden", "ingest scope required");
    }
    private static void editable(Candidate candidate) {
        if (candidate.status() == Status.PUBLISHING || candidate.status() == Status.PUBLISH_FAILED || candidate.status() == Status.PUBLISHED)
            throw OperationsException.conflict();
    }
}
