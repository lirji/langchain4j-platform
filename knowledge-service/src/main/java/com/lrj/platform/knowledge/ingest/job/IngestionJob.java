package com.lrj.platform.knowledge.ingest.job;

import com.lrj.platform.knowledge.KnowledgeIdentity;

import java.time.Instant;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 可持久化、可重放的文档入库状态。该对象只保存 S3 引用与逐 sink 结果，不保存框架状态或原文字节。
 */
public record IngestionJob(
        String jobId,
        String idempotencyKey,
        String tenantId,
        String userId,
        Set<String> scopes,
        String department,
        String traceId,
        String documentId,
        String displayName,
        String category,
        long documentVersion,
        boolean newDocument,
        long revision,
        DocumentSourceRef source,
        IngestionStatus status,
        Map<IngestionSink, IngestionSinkState> sinks,
        Set<IngestionSink> requiredSinks,
        String error,
        Instant createdAt,
        Instant updatedAt,
        IngestionExecution execution,
        IngestionPreparation preparation
) {

    /** 兼容旧任务构造方式，未携带准备标记的任务按旧恢复协议处理。 */
    public IngestionJob(String jobId, String idempotencyKey, String tenantId, String userId,
                        Set<String> scopes, String department, String traceId, String documentId,
                        String displayName, String category, long documentVersion, boolean newDocument,
                        long revision, DocumentSourceRef source, IngestionStatus status,
                        Map<IngestionSink, IngestionSinkState> sinks, Set<IngestionSink> requiredSinks,
                        String error, Instant createdAt, Instant updatedAt, IngestionExecution execution) {
        this(jobId, idempotencyKey, tenantId, userId, scopes, department, traceId, documentId,
                displayName, category, documentVersion, newDocument, revision, source, status,
                sinks, requiredSinks, error, createdAt, updatedAt, execution, null);
    }

    /** 已绑定引用不可被替换或清空；失租后的绑定仍由存储 revision 拦截。 */
    public IngestionJob withPreparation(IngestionPreparation value) {
        Objects.requireNonNull(value, "preparation");
        if (preparation != null && preparation.bound() && !preparation.equals(value)) {
            throw new IngestionJobConflictException("prepared result is immutable");
        }
        return new IngestionJob(jobId, idempotencyKey, tenantId, userId, scopes, department,
                traceId, documentId, displayName, category, documentVersion, newDocument,
                revision, source, status, sinks, requiredSinks, error, createdAt, updatedAt, execution, value);
    }

    /** 保留旧构造签名；迁移前任务从空恢复状态开始。 */
    public IngestionJob(String jobId, String idempotencyKey, String tenantId, String userId,
                        Set<String> scopes, String department, String traceId, String documentId,
                        String displayName, String category, long documentVersion, boolean newDocument,
                        long revision, DocumentSourceRef source, IngestionStatus status,
                        Map<IngestionSink, IngestionSinkState> sinks, Set<IngestionSink> requiredSinks,
                        String error, Instant createdAt, Instant updatedAt) {
        this(jobId, idempotencyKey, tenantId, userId, scopes, department, traceId, documentId,
                displayName, category, documentVersion, newDocument, revision, source, status,
                sinks, requiredSinks, error, createdAt, updatedAt, IngestionExecution.EMPTY);
    }

    /** 状态机与租约更新复用不可变快照，避免重试字段在状态转换时丢失。 */
    public IngestionJob withExecution(IngestionExecution value) {
        return new IngestionJob(jobId, idempotencyKey, tenantId, userId, scopes, department,
                traceId, documentId, displayName, category, documentVersion, newDocument,
                revision, source, status, sinks, requiredSinks, error, createdAt, updatedAt, value, preparation);
    }

    public IngestionJob {
        execution = execution == null ? IngestionExecution.EMPTY : execution;
        jobId = requireText(jobId, "jobId");
        idempotencyKey = requireText(idempotencyKey, "idempotencyKey");
        tenantId = identity(tenantId, "tenantId");
        userId = identity(userId, "userId");
        scopes = Set.copyOf(Objects.requireNonNull(scopes, "scopes is required"));
        department = KnowledgeIdentity.optionalDepartment(department);
        traceId = requireText(traceId, "traceId");
        documentId = requireText(documentId, "documentId");
        displayName = requireText(displayName, "displayName");
        category = normalizeOptional(category);
        if (documentVersion < 1) {
            throw new IllegalArgumentException("documentVersion must be positive");
        }
        if (revision < 0) {
            throw new IllegalArgumentException("revision must be non-negative");
        }
        Objects.requireNonNull(source, "source is required");
        Objects.requireNonNull(status, "status is required");
        Objects.requireNonNull(createdAt, "createdAt is required");
        Objects.requireNonNull(updatedAt, "updatedAt is required");
        sinks = immutableSinkMap(sinks);
        requiredSinks = Set.copyOf(requiredSinks);
        if (requiredSinks.isEmpty() || !sinks.keySet().containsAll(requiredSinks)) {
            throw new IllegalArgumentException("requiredSinks must be present in sinks");
        }
    }

    public static IngestionJob received(
            String jobId,
            String idempotencyKey,
            String tenantId,
            String userId,
            Set<String> scopes,
            String department,
            String traceId,
            String documentId,
            String displayName,
            String category,
            long documentVersion,
            boolean newDocument,
            DocumentSourceRef source,
            Set<IngestionSink> enabledSinks,
            Instant now
    ) {
        EnumMap<IngestionSink, IngestionSinkState> states = new EnumMap<>(IngestionSink.class);
        enabledSinks.forEach(sink -> states.put(sink, IngestionSinkState.PENDING));
        Set<IngestionSink> required = enabledSinks.stream()
                .filter(IngestionSink::requiredByDefault)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        return new IngestionJob(jobId, idempotencyKey, tenantId, userId,
                scopes, department, traceId, documentId,
                displayName, category, documentVersion, newDocument,
                0, source, IngestionStatus.RECEIVED, states, required,
                null, now, now, IngestionExecution.EMPTY, IngestionPreparation.PENDING);
    }

    /** 异步阶段之间仍保留候选版本。人工处理前若能证明从未触发外部写入，则可让同步入口接手。 */
    public boolean reservesDocumentVersion() {
        return switch (status) {
            case READY, DELETED -> false;
            case MANUAL_REVIEW -> (execution.errorCode()!=null && execution.errorCode().startsWith("EXECUTION_"))
                    || IngestionJobStateMachine.held(this) || preparation == null || preparation.bound()
                    || sinks.values().stream().anyMatch(state -> state != IngestionSinkState.PENDING);
            case RECEIVED, PROCESSING, PARTIAL, FAILED, DELETING -> true;
        };
    }

    public IngestionJob withRevision(long nextRevision) {
        return new IngestionJob(jobId, idempotencyKey, tenantId, userId,
                scopes, department, traceId, documentId,
                displayName, category, documentVersion, newDocument,
                nextRevision, source, status, sinks, requiredSinks,
                error, createdAt, updatedAt, execution, preparation);
    }

    private static Map<IngestionSink, IngestionSinkState> immutableSinkMap(
            Map<IngestionSink, IngestionSinkState> source
    ) {
        Objects.requireNonNull(source, "sinks is required");
        return Collections.unmodifiableMap(new EnumMap<>(source));
    }

    /** 认证主体不能借业务文本的 trim 规则改写为另一个租户或用户。 */
    static String identity(String value, String field) {
        if (!KnowledgeIdentity.isExact(value)) {
            throw new IllegalArgumentException("invalid " + field);
        }
        return value;
    }

    private static String requireText(String value, String field) {
        Objects.requireNonNull(value, field + " is required");
        String normalized = value.trim();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return normalized;
    }

    private static String normalizeOptional(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
