package com.lrj.platform.knowledge.ingest.job.mapper;

import java.util.List;
import com.lrj.platform.knowledge.ingest.job.RequestFence;
import org.apache.ibatis.annotations.Param;

/** 类型化持久化入口；SQL在同名XML，调用者不能传入SQL文本。 */
public interface IngestionJobStoreMapper {
    /** 任务与原始执行引用同事务写入；按精确租户和任务读取当前绑定。 */
    int insertBinding(@Param("key") RequestFence key,
            @Param("binding") com.lrj.platform.knowledge.ingest.job.IngestionExecutionAuthority.Binding binding,
            @Param("created") java.sql.Timestamp created);
    int attachBinding(@Param("tenantId") String tenant, @Param("jobId") String job);
    com.lrj.platform.knowledge.ingest.job.IngestionExecutionAuthority.Binding readBinding(
            @Param("key") RequestFence key,@Param("tenantId") String tenant, @Param("jobId") String job);

    /** 入库和核销在同一数据库短事务中串行，任一请求指纹不符均拒绝。 */
    int ensureRequestFence(@Param("fence") RequestFence fence);
    Integer lockRequestFence(@Param("fence") RequestFence fence);
    int withdrawRequest(@Param("fence") RequestFence fence);
    int withdrawn(@Param("fence") RequestFence fence);

    /** 使用文档版本唯一索引，查询不持有数据库锁。 */
    List<IngestionJobStoreRow> findByDocumentVersion(@Param("tenantId") String tenantId,
            @Param("documentId") String documentId, @Param("version") long version);

    /** 内容守卫只锁定短事务，远程权限/注册表查询不进入此边界。 */
    int ensureContentGuard(@Param("tenantId") String tenantId, @Param("contentHash") String contentHash);
    Long contentGeneration(@Param("tenantId") String tenantId, @Param("contentHash") String contentHash);
    long lockContentGuard(@Param("tenantId") String tenantId, @Param("contentHash") String contentHash);
    int advanceContentGeneration(@Param("tenantId") String tenantId, @Param("contentHash") String contentHash);
    List<IngestionJobStoreRow> contentMatches(@Param("tenantId") String tenantId,
                                            @Param("contentHash") String contentHash, @Param("limit") int limit);
    /** 保留原writeCreateOrGet1操作的条件与影响行数契约。 */
    int writeCreateOrGet1(
        @Param("tenantId") String tenantId,
        @Param("jobId") String jobId,
        @Param("idempotencyKey") String idempotencyKey,
        @Param("userId") String userId,
        @Param("scopesJson") String scopesJson,
        @Param("department") String department,
        @Param("traceId") String traceId,
        @Param("documentId") String documentId,
        @Param("displayName") String displayName,
        @Param("category") String category,
        @Param("documentVersion") Long documentVersion,
        @Param("newDocument") Boolean newDocument,
        @Param("revision") Long revision,
        @Param("sourceBucket") String sourceBucket,
        @Param("sourceObjectKey") String sourceObjectKey,
        @Param("sourceHash") String sourceHash,
        @Param("sourceContentType") String sourceContentType,
        @Param("sourceSize") Long sourceSize,
        @Param("status") String status,
        @Param("sinksJson") String sinksJson,
        @Param("requiredSinksJson") String requiredSinksJson,
        @Param("errorText") String errorText,
        @Param("createdAt") java.sql.Timestamp createdAt,
        @Param("updatedAt") java.sql.Timestamp updatedAt,
        @Param("retryCount") Integer retryCount,
        @Param("nextRetryAt") java.sql.Timestamp nextRetryAt,
        @Param("errorCode") String errorCode,
        @Param("failedStage") String failedStage,
        @Param("leaseOwner") String leaseOwner,
        @Param("leaseUntil") java.sql.Timestamp leaseUntil,
        @Param("preparationJson") String preparationJson);
    /** 保留原readFind1操作的条件与影响行数契约。 */
    List<IngestionJobStoreRow> readFind1(@Param("tenantId") String tenantId, @Param("jobId") String jobId);
    /** 保留原writeSave1操作的条件与影响行数契约。 */
    int writeSave1(
        @Param("revision") Long revision,
        @Param("status") String status,
        @Param("sinksJson") String sinksJson,
        @Param("requiredSinksJson") String requiredSinksJson,
        @Param("errorText") String errorText,
        @Param("updatedAt") java.sql.Timestamp updatedAt,
        @Param("retryCount") Integer retryCount,
        @Param("nextRetryAt") java.sql.Timestamp nextRetryAt,
        @Param("errorCode") String errorCode,
        @Param("failedStage") String failedStage,
        @Param("leaseOwner") String leaseOwner,
        @Param("leaseUntil") java.sql.Timestamp leaseUntil,
        @Param("tenantId") String tenantId,
        @Param("jobId") String jobId,
        @Param("revision2") Long revision2,
        @Param("preparationJson") String preparationJson,
        @Param("pendingPreparationJson") String pendingPreparationJson);
    /** 保留原readFindRunnable1操作的条件与影响行数契约。 */
    List<IngestionJobStoreRow> readFindRunnable1(@Param("limit") Integer limit);
    /** 保留原readFindRecoverable1操作的条件与影响行数契约。 */
    List<IngestionJobStoreRow> readFindRecoverable1(
        @Param("nextRetryAt") java.sql.Timestamp nextRetryAt,
        @Param("leaseUntil") java.sql.Timestamp leaseUntil,
        @Param("updatedAt") java.sql.Timestamp updatedAt,
        @Param("limit") Integer limit);
    /** 保留原readFindByIdempotency1操作的条件与影响行数契约。 */
    List<IngestionJobStoreRow> readFindByIdempotency1(@Param("tenantId") String tenantId, @Param("idempotencyKey") String idempotencyKey);
    /** 保留原readOldestPending1操作的条件与影响行数契约。 */
    List<java.sql.Timestamp> readOldestPending1();
    /** 保留原readInitialize1操作的条件与影响行数契约。 */
    List<IngestionJobStoreRow> readInitialize1();
    /** 维护预检只返回指定租户，调用侧多读一条检测截断。 */
    List<IngestionJobStoreRow> inventory(@Param("tenantId") String tenantId,@Param("limit") int limit);

    /** 状态统计由数据库聚合，避免拉取任务明细。 */
    List<IngestionJobStoreRow> countsByStatus();
    /** 领取全局锁仅保持一个短事务，保证多个副本的额度统计与 CAS 原子。 */
    IngestionAdmissionRow lockAdmission();
    int bindAdmissionPolicy(@Param("globalLimit") int globalLimit, @Param("tenantLimit") int tenantLimit);
    int acquireBuild(@Param("tenant") String tenant, @Param("owner") String owner,
                     @Param("globalLimit") int globalLimit, @Param("tenantLimit") int tenantLimit);
    int releaseBuild(@Param("owner") String owner);
    long countActive(@Param("now") java.sql.Timestamp now);
    List<IngestionJobStoreRow> nextFair(@Param("tenantId") String tenantId, @Param("jobId") String jobId,
                                     @Param("now") java.sql.Timestamp now, @Param("tenantLimit") int tenantLimit);
    int advanceAdmission(@Param("sequence") long sequence);
    int updateTenantTurn(@Param("tenantId") String tenantId, @Param("sequence") long sequence);
    int insertTenantTurn(@Param("tenantId") String tenantId, @Param("sequence") long sequence);
}
