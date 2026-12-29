package com.lrj.platform.knowledge.ingest.job;

import com.lrj.platform.security.KnowledgeAuthorityClient;
import com.lrj.platform.security.TenantContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;

/** 使用知识应用专用授权服务。入库 API 与后台执行者不共享凭据。 */
@Component
@ConditionalOnProperty(name="app.rag.v9.execution-identity-required",havingValue="true")
final class RemoteExecutionAuthority implements IngestionExecutionAuthority, AutoCloseable {
    private final KnowledgeAuthorityClient client;

    RemoteExecutionAuthority(@Value("${app.rag.v9.execution.origin}") String origin,
                             @Value("${app.rag.v9.execution.credential}") String credential) {
        client=new KnowledgeAuthorityClient(origin,credential);
    }

    private record Intent(String intentRef,String tenant,String subject,String department,String action,String targetDigest) {}
    private record Verified(boolean verified) {}
    private record Bind(String intentRef,String tenant,String subject,String department,String action,String targetDigest,
                        String requestDigest,String fingerprint,String document,long version,boolean create,List<String> scopes) {}
    private record Reply(String fingerprint,String reference,String kind,String membership,String tenant,
                         String subject,String department,List<String> scopes,boolean allowed,
                         String policyRevision,String decisionId,Instant checkedAt,Instant validUntil,
                         String stage,String requestId,String leaseDigest) {}

    private <T> T call(String path,Object input,Class<T> type) {
        try {
            return client.post(path,input,null,type);
        } catch (KnowledgeAuthorityClient.Failure error) {
            if (error.status==403) throw new Failure("EXECUTION_DENIED");
            if (error.status==409) throw RequestFence.conflict();
            throw IngestionExecutionAuthority.unavailable();
        }
    }

    /** 意图目标来自已验签声明和当前业务对象，无法由普通 session 或 API key 补造。 */
    private Intent intent(String tenant,String user,String department,String action,String target) {
        var actor=TenantContext.current();
        var ticket=actor.knowledgeIntent();
        String digest=RequestFence.digest(tenant,target);
        if (ticket==null || !action.equals(ticket.action()) || !digest.equals(ticket.target())
                || !tenant.equals(actor.tenantId()) || !user.equals(actor.userId())
                || !Objects.equals(department,actor.department()) || !actor.hasScope("ingest")
                || ticket.expiresAt()<=System.currentTimeMillis()) throw new Failure("EXECUTION_DENIED");
        return new Intent(ticket.reference(),tenant,user,department,action,digest);
    }

    @Override public void online(String tenant,String user,String department,String action,String target) {
        if (!call("verify-intent",intent(tenant,user,department,action,target),Verified.class).verified())
            throw new Failure("EXECUTION_DENIED");
    }

    /** 首次签发在真实原件入库和目录预留前完成。 */
    @Override public Binding prepare(IngestionSubmissionService.SubmitRequest r,String hash,boolean create,String action,String target) {
        var intent=intent(r.tenantId(),r.userId(),r.department(),action,target);
        String fingerprint=IngestionExecutionAuthority.fingerprint(r,hash,create);
        var binding=call("bindings",new Bind(intent.intentRef(),r.tenantId(),r.userId(),r.department(),action,
                intent.targetDigest(),RequestFence.digest(r.tenantId(),r.idempotencyKey()),fingerprint,
                r.documentId(),r.documentVersion(),create,r.scopes().stream().sorted().toList()), Binding.class);
        if (!"USER".equals(binding.kind()) || !fingerprint.equals(binding.fingerprint())
                || binding.expiresAt()<=System.currentTimeMillis()) throw IngestionExecutionAuthority.review();
        return binding;
    }

    /** 禁止使用没有本次用户意图的底层任务直接签发。 */
    @Override public Binding bind(IngestionJob job,String fingerprint) { throw IngestionExecutionAuthority.review(); }

    /** 每次推进都要求新的阶段、随机请求号和本轮领取身份。 */
    @Override public Decision check(IngestionJob job,Binding binding,String stage) {
        String request=UUID.randomUUID().toString();
        String lease=Set.of("REPLAY","RETRY","BIND").contains(stage) ? "" :
                RequestFence.digest(job.tenantId(),Objects.requireNonNull(job.execution().leaseOwner()));
        Instant start=Instant.now();
        var reply=call("decisions",Map.of("reference",binding.reference(),"fingerprint",binding.fingerprint(),
                "stage",stage,"requestId",request,"leaseDigest",lease),Reply.class);
        if (!request.equals(reply.requestId()) || !stage.equals(reply.stage()) || !lease.equals(reply.leaseDigest())
                || reply.checkedAt()==null || reply.checkedAt().isBefore(start.minusSeconds(1))
                || reply.validUntil()==null || reply.scopes()==null || new HashSet<>(reply.scopes()).size()!=reply.scopes().size())
            throw IngestionExecutionAuthority.unavailable();
        return new Decision(reply.fingerprint(),reply.reference(),reply.kind(),reply.membership(),reply.tenant(),
                reply.subject(),reply.department(),Set.copyOf(reply.scopes()),reply.allowed(),reply.policyRevision(),
                reply.decisionId(),reply.checkedAt(),reply.validUntil());
    }

    @Override public void close() { client.close(); }
}
