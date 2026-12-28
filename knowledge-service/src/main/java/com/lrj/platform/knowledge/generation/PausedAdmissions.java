package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.security.TenantContext;
import java.time.Instant;
import java.util.*;
import java.util.function.Predicate;
import tools.jackson.databind.ObjectMapper;
import static com.lrj.platform.knowledge.generation.GenerationRoute.Gate.SUSPENDED;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.ReadApproval;

/** 停读时已落库但从未领取的队列。只可恢复同一代的读取，保持所有写预留和人工处置状态。 */
final class PausedAdmissions {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final CatalogStore store;
    private final String tenant;
    private final IngestionJobStore jobs;
    private final ProjectionCatalog catalog;

    PausedAdmissions(CatalogStore store,String tenant,IngestionJobStore jobs) {
        this.store=store;
        this.tenant=tenant;
        this.jobs=jobs;
        catalog=new ProjectionCatalog(store,tenant);
    }

    private static void require(boolean ok) {
        if (!ok) throw new IllegalStateException("INDEX_QUEUE_REVIEW_REQUIRED");
    }

    private String actor() {
        var caller=TenantContext.captureRaw();
        if (caller==null || !tenant.equals(caller.tenantId()) || caller.userId().isBlank()
                || !caller.scopes().contains(AdmissionWithdrawal.SCOPE))
            throw new IngestionAuthorizationException("INDEX_ADMISSION_REVIEW_REQUIRED");
        return caller.userId();
    }

    private void check(IngestionJob job,GenerationRoute route) {
        require(tenant.equals(job.tenantId()) && route.gate()==SUSPENDED && route.blocked()
                && ManagedAdmission.field(job).equals(store.read(ManagedAdmission.owner(job.documentId())))
                && store.read(TemplateIngestion.field(job.jobId()))==null);
        ManagedAdmission.require(store,job,route);
    }

    /** 与 worker 领取争用同一 SQL 修订号。失败或未知响应后只按原任务重读，不回收原件。 */
    void hold(String jobId) {
        actor();
        var route=catalog.current();
        var job=jobs.find(tenant,jobId).orElseThrow();
        require(job.jobId().equals(jobId));
        check(job,route);
        if (!IngestionJobStateMachine.held(job)) {
            var paused=IngestionJobStateMachine.holdUnstarted(job,Instant.ofEpochMilli(store.nowMillis()));
            require(IngestionJobStateMachine.held(jobs.save(paused,job.revision())));
        }
    }

    record Review(ReadApproval read,String operator,String operation,String digest) {
        Review {
            GenerationSpec.checkDigest(digest);
            require(!operator.isBlank() && !operator.equals(read.reviewer()) && operation.matches("[A-Za-z0-9_-]{1,64}"));
        }
        String key() { return "paused-queue:"+GenerationSpec.hash(List.of("queue/1",read.suspended().partition(),operation)); }
        String decision() { return GenerationSpec.hash(List.of("resume-queue/1",JSON.writeValueAsString(this))); }
    }

    private record Snapshot(String digest,String count) {}

    /** 停读禁止新受理，人工隔离禁止自动重试。孤立请求、已开工任务和缺少归属的旧预留不能混入。 */
    private Snapshot inspect(GenerationRoute paused) {
        String recovery=store.read(GenerationRecovery.HOLD);
        require(paused.equals(catalog.current()) && paused.gate()==SUSPENDED
                && (recovery==null || "released".equals(recovery)));
        var reservations=new TreeMap<>(store.reservations());
        reservations.values().removeIf(v->v.startsWith("published:") || v.startsWith("withdrawn:"));
        var count=Integer.toString(reservations.size());
        require(!reservations.isEmpty() && count.equals(store.read(ManagedAdmission.PENDING))
                && count.equals(store.read(ManagedAdmission.OWNED)));
        var fields=new ArrayList<>(List.of("unstarted/1",tenant,count));
        var inputs=new TreeMap<String,String>();
        for (var job:jobs.inventory(tenant,1000)) {
            com.lrj.platform.security.RequestDeadlineContext.requireActive();
            require(tenant.equals(job.tenantId()));
            if (job.status()==IngestionStatus.READY || job.status()==IngestionStatus.DELETED) continue;
            require(IngestionJobStateMachine.held(job));
            check(job,paused);
            String key=ManagedAdmission.field(job);
            String recorded=reservations.remove(key);
            require(ManagedAdmission.fingerprint(job,paused).equals(recorded));
            inputs.put(key,GenerationSpec.hash(List.of(recorded,job.jobId(),Long.toString(job.revision()),
                    TemplateIngestion.revisionOf(job),JSON.writeValueAsString(new TreeSet<>(job.scopes())))));
        }
        require(reservations.isEmpty() && paused.equals(catalog.current()));
        inputs.forEach((key,value)->{ fields.add(key); fields.add(value); });
        return new Snapshot(GenerationSpec.hash(fields),count);
    }

    private Map<String,String> expected(GenerationRoute route,String count) {
        var guards=new HashMap<>(Map.of("route",JSON.writeValueAsString(route),ManagedAdmission.PENDING,count,
                ManagedAdmission.OWNED,count));
        ManagedRetirement.requireSettled(store,guards);
        return guards;
    }

    /** 复核者独立登记安全报告和队列摘要，外部只能提供已经核实的报告。 */
    Review approve(ReadApproval proof,String operator,String operation) {
        require(actor().equals(proof.reviewer()) && store.nowMillis()<proof.expiresAt());
        var snapshot=inspect(proof.suspended());
        var review=new Review(proof,operator,operation,snapshot.digest);
        var guards=expected(proof.suspended(),snapshot.count);
        guards.put(review.key(),"");
        var op=GenerationSpec.hash(List.of("approve",review.key()));
        store.commit(new CatalogStore.Change(op,review.decision(),guards,Map.of(review.key(),review.decision()),
                review.decision(),proof.expiresAt()));
        return review;
    }

    /** 仍经目录唯一恢复点校验新鲜的安全报告。此流程没有封存、迁代或自动放行待办的权限。 */
    String resume(Review review,Predicate<ReadApproval> recheck) {
        return catalog.resume(review.read(),review.operator(),review.operation(),recheck,null,new Release(review));
    }

    final class Release {
        private final Review review;
        private Release(Review review) { this.review=review; }

        String check(CatalogStore target,ReadApproval read,String operator,String op) {
            require(target==store && actor().equals(operator) && review.operator().equals(operator)
                    && read.equals(review.read()) && review.operation().equals(op));
            return review.decision();
        }

        void guard(Map<String,String> guards) {
            require(actor().equals(review.operator()) && store.nowMillis()<review.read().expiresAt());
            var snapshot=inspect(review.read().suspended());
            require(snapshot.digest.equals(review.digest()) && review.decision().equals(store.read(review.key())));
            guards.putAll(expected(review.read().suspended(),snapshot.count));
            guards.put(review.key(),review.decision());
        }
    }
}
