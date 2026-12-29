package com.lrj.platform.knowledge.ingest.job;

import java.time.Instant;
import com.lrj.platform.knowledge.lifecycle.DocumentParsingException;

/** 有限指数退避；接口仅公开错误码，原始异常由 worker 日志保留。 */
public final class IngestionRetryPolicy {
    private final IngestionJobProperties properties;

    public IngestionRetryPolicy(IngestionJobProperties properties) {
        properties.validateRecovery();
        this.properties = properties;
    }

    /** 参数/权限/版本问题需要人工修复，其余失败按上限退避，避免无限自动重试。 */
    public IngestionJob failed(IngestionJob job, Exception failure, String stage, Instant now) {
        DocumentParsingException parsing = failure instanceof DocumentParsingException ex ? ex : null;
        boolean permanent = parsing != null ? !parsing.error().retryable() : failure instanceof IllegalArgumentException
                || failure instanceof IngestionAuthorizationException
                || failure instanceof IngestionJobConflictException;
        String code = parsing != null ? parsing.error().code()
                : permanent ? "INVALID_INPUT_OR_PERMISSION" : "DEPENDENCY_FAILURE";
        if (failure instanceof PreparedResultException prepared) {
            permanent = !prepared.error().retryable();
            code = prepared.error().code();
        }
        if (failure instanceof IngestionResourceException resource) {
            permanent = !resource.error().retryable(); code = resource.error().code();
        }
        if (job.execution().retries() >= properties.getMaxRetries()) {
            permanent = true;
            code = "RETRY_EXHAUSTED";
        }
        if (failure instanceof IngestionExecutionAuthority.Failure
                || failure instanceof IngestionResourceException resource && resource.error()==IngestionResourceError.EXECUTION_UNAVAILABLE) {
            // 已经开始写授权或登记的情况不能凭一次重试解除隔离。
            boolean uncertain = job.newDocument() && job.sinks().get(IngestionSink.AUTHORIZATION)!=null
                    && job.sinks().get(IngestionSink.AUTHORIZATION)!=IngestionSinkState.PENDING
                    || job.sinks().get(IngestionSink.REGISTRY)==IngestionSinkState.FAILED;
            if (uncertain) {
                permanent = true;
                code = "EXECUTION_RECONCILE";
            } else if (failure instanceof IngestionExecutionAuthority.Failure) code=failure.getMessage();
        }
        long delay = Math.min(properties.getMaxRetryDelay().toMillis(),
                properties.getRetryDelay().toMillis() * (1L << Math.min(job.execution().retries(), 30)));
        var execution = new IngestionExecution(job.execution().retries(),
                permanent ? null : now.plusMillis(delay), code, stage, null, null);
        IngestionJob result = job.withExecution(execution);
        return permanent ? IngestionJobStateMachine.manualReview(result, now) : result;
    }
}
