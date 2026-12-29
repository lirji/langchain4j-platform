package com.lrj.platform.knowledge.ingest.job;

import com.lrj.platform.knowledge.generation.GenerationSpec;
import java.time.Instant;
import java.util.*;

/**
 * 仅供受信的组织授权适配器实现。在线绑定必须另验当前用户意图或同步服务凭据，
 * 后台复核必须取当前成员版本和有效范围，不能用任务快照构造允许结果。
 */
public interface IngestionExecutionAuthority {
    /** 只接受不可直接用于访问资源的引用，不允许传递用户令牌。 */
    record Binding(String fingerprint, String reference, String kind, String membership, long expiresAt, String decisionId) {
        public Binding {
            if (!Set.of("USER","SERVICE").contains(kind) || !fingerprint.matches("[a-f0-9]{64}")
                    || !reference.matches("[A-Za-z0-9_-]{1,128}") || !membership.matches("[A-Za-z0-9_-]{1,128}")
                    || !decisionId.matches("[A-Za-z0-9_-]{1,128}") || expiresAt <= 0) throw review();
        }
        @Override public String toString() { return "ExecutionBinding[redacted]"; }
    }

    /** 当前决定必须覆盖完整原范围，不能向旧任务追加刚取得的权限。 */
    record Decision(String fingerprint, String reference, String kind, String membership, String tenant,
                    String subject, String department, Set<String> scopes, boolean allowed,
                    String policyRevision, String decisionId, Instant checkedAt, Instant validUntil) {
        @Override public String toString() { return "ExecutionDecision[redacted]"; }
    }

    /** 旧测试替身按原接口绑定，远程实现需先在线核对意图并在对象写入前绑定。 */
    default void online(String tenant,String user,String department,String action,String target) {}
    default Binding prepare(IngestionSubmissionService.SubmitRequest request,String hash,boolean create,String action,String target) {
        return null;
    }

    /** 适配器按业务请求指纹幂等签发，限时访问身份服务。 */
    Binding bind(IngestionJob job, String fingerprint);

    /** 当前阶段的短时在线决定。依赖不可用须抛出异常，明确拒绝返回 allowed=false。 */
    Decision check(IngestionJob job, Binding binding, String stage);

    /** 不含重试、租约和临时对象键，重放相同业务请求不会因为生成了新任务号而改签。 */
    static String fingerprint(IngestionJob job) {
        return fingerprint(job.tenantId(),job.userId(),job.idempotencyKey(),job.documentId(),
                job.documentVersion(),job.newDocument(),job.source().contentHash(),job.source().contentType(),
                job.displayName(),job.category(),job.department(),job.scopes());
    }

    /** 暂存与持久任务共用同一域和有序字段，不二次规范化旧任务。 */
    static String fingerprint(IngestionSubmissionService.SubmitRequest job,String hash,boolean create) {
        return fingerprint(job.tenantId(),job.userId(),job.idempotencyKey(),job.documentId(),job.documentVersion(),
                create,hash,job.contentType(),job.displayName(),job.category(),job.department(),job.scopes());
    }

    private static String fingerprint(String tenant,String user,String key,String document,long version,boolean create,
                                      String hash,String type,String display,String category,String department,Set<String> scopes) {
        var parts = new ArrayList<>(List.of("execution/1",tenant,user,key,document,Long.toString(version),
                Boolean.toString(create),hash,type,display,category==null?"":category,department==null?"":department));
        parts.addAll(new TreeSet<>(scopes));
        return GenerationSpec.hash(parts);
    }

    /** 绑定和复核独立于文档 edit 判断。拒绝、旧任务与临时依赖故障不能混同。 */
    static void validate(IngestionJob job, Binding binding, Decision decision, Instant now) {
        if (binding == null || !fingerprint(job).equals(binding.fingerprint())
                || binding.expiresAt() <= now.toEpochMilli()) throw review();
        if (decision == null || decision.checkedAt()==null || decision.validUntil()==null
                || decision.checkedAt().isAfter(now) || !decision.validUntil().isAfter(now)
                || decision.policyRevision()==null || decision.policyRevision().isBlank()
                || decision.decisionId()==null || decision.decisionId().isBlank()) throw unavailable();
        if (!decision.allowed() || !binding.reference().equals(decision.reference())
                || !binding.fingerprint().equals(decision.fingerprint()) || !binding.kind().equals(decision.kind())
                || !binding.membership().equals(decision.membership()) || !job.tenantId().equals(decision.tenant())
                || !job.userId().equals(decision.subject()) || decision.scopes()==null
                || !job.scopes().contains("ingest") || !decision.scopes().containsAll(job.scopes())
                || job.newDocument() && (job.department()==null || !job.department().equals(decision.department())))
            throw new Failure("EXECUTION_DENIED");
    }

    /** 只保留稳定错误码，不记录可能含凭据的外部异常。 */
    final class Failure extends IngestionAuthorizationException {
        Failure(String code) { super(code); }
    }
    static Failure review() { return new Failure("EXECUTION_REVIEW_REQUIRED"); }
    static IngestionResourceException unavailable() {
        return new IngestionResourceException(IngestionResourceError.EXECUTION_UNAVAILABLE);
    }
}
