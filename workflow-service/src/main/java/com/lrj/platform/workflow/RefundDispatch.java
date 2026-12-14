package com.lrj.platform.workflow;

import com.lrj.platform.persistence.PlusMapperFactory;
import com.lrj.platform.protocol.workflow.RefundDispatchRequest;
import com.lrj.platform.security.OutboundWebhookSigner;
import com.lrj.platform.security.TenantContext;
import com.lrj.platform.workflow.mapper.RefundDispatchMapper;
import com.lrj.platform.workflow.mapper.RefundDispatchMapper.Intent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;

import static com.lrj.platform.workflow.WorkflowService.sha256;

/**
 * 已确认退款的持久执行入口。先提交意图，再在同一行锁下原子提交审批、账本和完成标记。
 * 进程中断由数据库回滚执行事务。接管者只执行固定退款操作，不能审批或重跑整个 Agent。
 */
@RestController
@ConditionalOnProperty(prefix = "app.workflow", name = {"enabled", "refund-dispatch.enabled"}, havingValue = "true")
public class RefundDispatch {
    private static final Logger log = LoggerFactory.getLogger(RefundDispatch.class);
    private static final Duration MAX_WINDOW = Duration.ofMinutes(5);
    private static final int MAX_ATTEMPTS = 3;
    private final RefundDispatchMapper db;
    private final TransactionTemplate tx;
    private final WorkflowService workflow;
    private final String secret;

    public RefundDispatch(DataSource source, @Qualifier("workflowTransactionManager") PlatformTransactionManager manager,
                          WorkflowService workflow, @Value("${app.workflow.refund-dispatch.secret:}") String secret) {
        OutboundWebhookSigner.requireStrongSecret(secret);
        this.secret = secret;
        this.db = PlusMapperFactory.create(source, RefundDispatchMapper.class);
        this.tx = new TransactionTemplate(manager);
        this.workflow = workflow;
        db.due(0);
    }

    /** 同键重放仅接受相同主体、部门和原文。没有确认结果时只能按原键查回执。 */
    @PostMapping("/workflow/refund/dispatch")
    public WorkflowService.StartResult submit(@RequestBody RefundDispatchRequest request) {
        String id = accept(request);
        var result = execute(id);
        if (result != null) return result;
        try {
            return workflow.refundReceipt("default", request.message(), request.dedupeId(), null);
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode().value() != 404) throw ex;
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "refund outcome unconfirmed");
        }
    }

    /** 入口签名与恢复签名分域，持久化内容不能用于重新调用 HTTP 写入口。 */
    String accept(RefundDispatchRequest request) {
        var actor = TenantContext.current();
        if (!actor.hasScope("agent") || actor.tenantId() == null || actor.tenantId().isBlank()
                || actor.userId() == null || actor.userId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        if (actor.tenantId().length() > 128 || actor.userId().length() > 128
                || actor.department() != null && actor.department().length() > 256
                || request.message() == null || request.message().isBlank() || request.message().length() > 20000
                || request.dedupeId() == null || !request.dedupeId().matches("agent-refund-[0-9a-f]{64}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var row = new Intent();
        row.tenantId = actor.tenantId();
        row.userId = actor.userId();
        row.department = actor.department();
        row.messageText = request.message();
        row.dedupeId = request.dedupeId();
        row.dispatchId = sha256(row.tenantId, row.dedupeId);
        row.requestHash = sha256(row.tenantId, row.userId, row.department, row.messageText);
        row.expiresAt = request.expiresAt();
        if (!authorized(row, "refund.dispatch.v1", request.proof())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        row.seal = OutboundWebhookSigner.sign(secret, "refund.recover.v1", row.dedupeId,
                Instant.ofEpochSecond(row.expiresAt), row.requestHash).signature();
        tx.executeWithoutResult(status -> {
            db.enqueue(row, System.currentTimeMillis());
            var existing = db.lock(row.dispatchId);
            if (existing == null || !row.requestHash.equals(existing.requestHash)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            }
        });
        return row.dispatchId;
    }

    private boolean authorized(Intent row, String event, String proof) {
        var now = Instant.now();
        return proof != null && row.expiresAt > now.getEpochSecond()
                && row.expiresAt <= now.plus(MAX_WINDOW).getEpochSecond()
                && OutboundWebhookSigner.verify(secret, new OutboundWebhookSigner.SignedHeaders(
                        row.expiresAt, row.dedupeId, event, proof), row.requestHash, now, MAX_WINDOW);
    }

    /** 每轮有界扫描。另一副本或原请求可能已完成，必须在锁内重新判断。 */
    @Scheduled(fixedDelay = 5000)
    public void recover() {
        for (String id : db.due(System.currentTimeMillis())) {
            try {
                execute(id);
            } catch (RuntimeException ex) {
                log.warn("refund dispatch recovery failed type={}", ex.getClass().getSimpleName());
            }
        }
    }

    private WorkflowService.StartResult execute(String id) {
        try {
            return executeLocked(id);
        } catch (AttemptFailure failure) {
            long now = System.currentTimeMillis();
            boolean rejected = failure.getCause() instanceof ResponseStatusException response
                    && response.getStatusCode().is4xxClientError();
            int changed = db.retry(id, failure.attempts, now, now + 5000L * (failure.attempts + 1),
                    rejected || failure.attempts + 1 >= MAX_ATTEMPTS);
            if (changed == 0) return null; // 另一副本已推进，只允许查询回执。
            if (rejected) throw (ResponseStatusException) failure.getCause();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "refund outcome unconfirmed");
        }
    }

    private WorkflowService.StartResult executeLocked(String id) {
        return tx.execute(status -> {
            var row = db.lock(id);
            if (row == null || !"PENDING".equals(row.status) || row.nextAttemptAt > System.currentTimeMillis()) {
                return null;
            }
            if (!authorized(row, "refund.recover.v1", row.seal)
                    || !id.equals(sha256(row.tenantId, row.dedupeId))
                    || !row.requestHash.equals(sha256(row.tenantId, row.userId, row.department, row.messageText))) {
                finish(id, "REVIEW");
                return null;
            }
            var prior = TenantContext.captureRaw();
            try {
                TenantContext.set(new TenantContext.Tenant(row.tenantId, row.userId, Set.of("agent"), row.department));
                var result = workflow.start("default", row.messageText, row.dedupeId, null);
                finish(id, "COMMITTED");
                return result;
            } catch (RuntimeException ex) {
                throw new AttemptFailure(row.attempts, ex);
            } finally {
                if (prior == null) TenantContext.clear();
                else TenantContext.set(prior);
            }
        });
    }

    private void finish(String id, String state) {
        if (db.finish(id, state, System.currentTimeMillis()) != 1) {
            throw new IllegalStateException("refund dispatch state changed");
        }
    }

    /** 仅在执行事务已经回滚后登记退避，避免失败计数随事务丢失。 */
    private static final class AttemptFailure extends RuntimeException {
        private final int attempts;
        AttemptFailure(int attempts, RuntimeException cause) {
            super(cause);
            this.attempts = attempts;
        }
    }
}
