package com.lrj.platform.knowledge.ingest.job;

import com.lrj.platform.knowledge.ingest.job.mapper.IngestionJobStoreMapper;
import com.lrj.platform.knowledge.ingest.job.mapper.IngestionJobStoreRow;
import com.lrj.platform.persistence.PlusMapperFactory;
import com.lrj.platform.persistence.Rows;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * JDBC ingestion job store。唯一键保证 `(tenant_id,idempotency_key)` 幂等，revision 条件更新防止
 * 多 worker/reconciler 丢失更新。
 */
public class JdbcIngestionJobStore implements IngestionJobStore {

    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {
    };
    private static final TypeReference<Set<String>> STRING_SET = new TypeReference<>() {
    };

    private static final TypeReference<IngestionPreparation> PREPARATION = new TypeReference<>() { };
    private final IngestionJobStoreMapper db;
    private final IngestionExecutionAuthority authority;
    private final java.time.Clock clock;

    /** 旧模式只读旧任务。严禁切换配置后绕过已签发的执行绑定。 */
    private void ensureMode(IngestionJobStoreRow row) {
        if (row.executionBindingNo!=null && authority==null) throw IngestionExecutionAuthority.review();
    }

    private RequestFence bindingKey(IngestionJob job) {
        return RequestFence.from(job.tenantId(),job.jobId(),IngestionExecutionAuthority.fingerprint(job));
    }

    /** 外部调用必须在短事务和心跳锁之外。只将稳定原因码传递到任务。 */
    private void verify(IngestionJob job, IngestionExecutionAuthority.Binding binding, String stage) {
        if (binding==null || binding.expiresAt()<=clock.millis()
                || !binding.fingerprint().equals(IngestionExecutionAuthority.fingerprint(job)))
            throw IngestionExecutionAuthority.review();
        try {
            var decision=authority.check(job,binding,stage);
            IngestionExecutionAuthority.validate(job,binding,decision,clock.instant());
        } catch (IngestionExecutionAuthority.Failure known) {
            throw known;
        } catch (RuntimeException failure) {
            throw IngestionExecutionAuthority.unavailable();
        }
    }

    @Override public boolean requiresExecutionCheck() { return authority!=null; }

    @Override public void checkExecution(IngestionJob job,String stage) {
        if (authority==null) return;
        var key=bindingKey(job);
        var binding=db.readBinding(key,job.tenantId(),job.jobId());
        verify(job,binding,stage);
        if (!binding.equals(db.readBinding(key,job.tenantId(),job.jobId()))) throw IngestionExecutionAuthority.review();
    }

    private IngestionExecutionAuthority.Binding issue(IngestionJob job) {
        if (authority==null) return null;
        try {
            var binding=authority.bind(job,IngestionExecutionAuthority.fingerprint(job));
            verify(job,binding,"BIND");
            return binding;
        } catch (IngestionExecutionAuthority.Failure known) {
            throw known;
        } catch (RuntimeException failure) {
            throw IngestionExecutionAuthority.unavailable();
        }
    }
    private final ObjectMapper mapper;
    private final org.springframework.transaction.support.TransactionTemplate admission;
    private final java.util.function.BiFunction<IngestionJobStoreRow, Integer, IngestionJob> rowMapper = (rs, rowNum) -> {
        ensureMode(rs);
        Map<String, String> rawSinks = read(rs.sinksJson, STRING_MAP);
        EnumMap<IngestionSink, IngestionSinkState> sinks = new EnumMap<>(IngestionSink.class);
        rawSinks.forEach((sink, state) ->
                sinks.put(IngestionSink.valueOf(sink), IngestionSinkState.valueOf(state)));
        Set<IngestionSink> required = read(rs.requiredSinksJson, STRING_SET)
                .stream()
                .map(IngestionSink::valueOf)
                .collect(Collectors.toUnmodifiableSet());
        return new IngestionJob(
                rs.jobId,
                rs.idempotencyKey,
                rs.tenantId,
                rs.userId,
                read(rs.scopesJson, STRING_SET),
                rs.department,
                rs.traceId,
                rs.documentId,
                rs.displayName,
                rs.category,
                Rows.longValue(rs.documentVersion),
                Boolean.TRUE.equals(rs.newDocument),
                Rows.longValue(rs.revision),
                new DocumentSourceRef(
                        rs.sourceBucket,
                        rs.sourceObjectKey,
                        rs.sourceHash,
                        rs.sourceContentType,
                        Rows.longValue(rs.sourceSize)),
                IngestionStatus.valueOf(rs.status),
                sinks,
                required,
                rs.errorText,
                rs.createdAt.toInstant(),
                rs.updatedAt.toInstant(),
                new IngestionExecution(Rows.intValue(rs.retryCount), instant(rs.nextRetryAt),
                        rs.errorCode, rs.failedStage,
                        rs.leaseOwner, instant(rs.leaseUntil)),
                rs.preparationJson == null ? null : read(rs.preparationJson, PREPARATION));
    };

    public JdbcIngestionJobStore(DataSource dataSource, ObjectMapper mapper) {
        this(dataSource, mapper, 5);
    }

    /** 业务配置控制 SQL 与领取事务超时，不能使用0关闭执行上限。 */
    public JdbcIngestionJobStore(DataSource dataSource, ObjectMapper mapper, int queryTimeoutSeconds) {
        this(dataSource,mapper,queryTimeoutSeconds,null,java.time.Clock.systemUTC());
    }

    /** 启用执行复核必须已经应用 V15，启动时只读探测，不尝试在线补建。 */
    public JdbcIngestionJobStore(DataSource dataSource,ObjectMapper mapper,int queryTimeoutSeconds,
                                 IngestionExecutionAuthority authority, java.time.Clock clock) {
        this.authority=authority;
        this.clock=java.util.Objects.requireNonNull(clock);
        if (queryTimeoutSeconds < 1) throw new IngestionResourceException(IngestionResourceError.ADMISSION_CONFIG);
        this.db = PlusMapperFactory.create(dataSource, IngestionJobStoreMapper.class, queryTimeoutSeconds);
        this.mapper = mapper;
        this.admission = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        // 领取是短事务；每次统计读取最新已提交状态，外部模型与索引 I/O 不在锁内。
        admission.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        admission.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        admission.setTimeout(queryTimeoutSeconds);
        initialize();
        if (authority!=null) db.readBinding(RequestFence.from("schema-check","task","0".repeat(64)),
                "schema-check","task");
    }

    @Override
    public IngestionJob createOrGet(IngestionJob job) {
        return createWithContentGuard(job, null,null).orElseThrow();
    }

    @Override
    public Optional<IngestionJob> createIfContentUnchanged(IngestionJob job, long generation) {
        return createWithContentGuard(job, generation,null);
    }

    /** 仅受管 API 启动时只读探测 V14 的表和列，旧模式启动不要求此迁移。 */
    @Override public void verifyAdmissionFence() {
        try {
            db.withdrawn(RequestFence.forDigest("schema-check","0".repeat(64),"0".repeat(64)));
        } catch (RuntimeException missing) {
            throw new IllegalStateException("INDEX_REQUEST_FENCE_REQUIRED",missing);
        }
    }

    /** 受管请求固定按请求栅栏、内容守卫的次序加锁，外部目录调用不进入 SQL 事务。 */
    @Override public Optional<IngestionJob> createReserved(IngestionJob job,Long generation,String fingerprint) {
        return createWithContentGuard(job,generation,RequestFence.from(job.tenantId(),job.idempotencyKey(),fingerprint));
    }

    /** 在同一短事务内锁守卫、检查序号、插入任务并推进序号，未知结果由幂等键恢复。 */
    private Optional<IngestionJob> createWithContentGuard(IngestionJob job,Long expectedGeneration,RequestFence fence) {
        return insertBound(job,expectedGeneration,fence,issue(job));
    }

    @Override public void online(String tenant,String user,String department,String action,String target) {
        if (authority!=null) authority.online(tenant,user,department,action,target);
    }

    @Override public Creation prepareCreation(IngestionSubmissionService.SubmitRequest request,String hash,
                                               boolean create,String action,String target) {
        var binding=authority==null ? null : authority.prepare(request,hash,create,action,target);
        if (binding==null) return IngestionJobStore.super.prepareCreation(request,hash,create,action,target);
        return (job,generation,digest)->{
            verify(job,binding,"BIND");
            return insertBound(job,generation,digest==null ? null :
                    RequestFence.from(job.tenantId(),job.idempotencyKey(),digest),binding);
        };
    }

    /** 网络验证已完成，再进入请求栅栏与内容锁。 */
    private Optional<IngestionJob> insertBound(IngestionJob job,Long expectedGeneration,RequestFence fence,
                                                IngestionExecutionAuthority.Binding binding) {
        return admission.execute(transaction -> {
            if (fence!=null && lockFence(fence)) throw RequestFence.conflict();
            String hash = job.source().contentHash();
            db.ensureContentGuard(job.tenantId(), hash);
            long generation = db.lockContentGuard(job.tenantId(), hash);
            var replay = findByIdempotency(job.tenantId(), job.idempotencyKey());
            if (replay.isPresent()) return replay;
            if (expectedGeneration != null && generation != expectedGeneration) return Optional.empty();
            var result = insertOrReplay(job);
            // 仅成功插入的一方持有传入对象。重复键返回重新读取的对象，不覆盖已有绑定。
            if (binding!=null && result==job && (db.insertBinding(bindingKey(job),binding,Timestamp.from(job.createdAt()))!=1
                    || db.attachBinding(job.tenantId(),job.jobId())!=1)) throw IngestionExecutionAuthority.review();
            if (result.jobId().equals(job.jobId()) && db.advanceContentGeneration(job.tenantId(), hash) != 1)
                throw new IngestionJobConflictException("content guard missing");
            return Optional.of(result);
        });
    }

    private boolean lockFence(RequestFence fence) {
        db.ensureRequestFence(fence);
        Integer closed=db.lockRequestFence(fence);
        if (closed==null || closed!=0 && closed!=1) throw RequestFence.conflict();
        return closed==1;
    }

    /** 只有锁住原请求、证明从未创建过任务后，才持久拒绝迟到的 SQL 重试。 */
    @Override public boolean withdrawIfAbsent(String tenant,String request,String fingerprint) {
        var fence=RequestFence.from(tenant,request,fingerprint);
        return Boolean.TRUE.equals(admission.execute(transaction->{
            boolean withdrawn=lockFence(fence);
            if (findByIdempotency(tenant,request).isPresent()) {
                if (withdrawn) throw RequestFence.conflict();
                return false;
            }
            if (!withdrawn && db.withdrawRequest(fence)!=1) throw RequestFence.conflict();
            return true;
        }));
    }

    @Override public boolean withdrawn(String tenant,String digest,String fingerprint) {
        return db.withdrawn(RequestFence.forDigest(tenant,digest,fingerprint))==1;
    }

    @Override
    public ContentSnapshot contentSnapshot(String tenantId, String contentHash, int limit) {
        if (limit < 1 || limit == Integer.MAX_VALUE) throw new IllegalArgumentException("invalid content candidate limit");
        // 顺序不可反转：读候选之后再读序号会遗漏两次查询之间创建的并发任务。
        Long generation = db.contentGeneration(tenantId, contentHash);
        var matches = Rows.map(db.contentMatches(tenantId, contentHash, limit + 1), rowMapper);
        return new ContentSnapshot(generation == null ? 0L : generation,
                matches.subList(0, Math.min(limit, matches.size())), matches.size() > limit);
    }

    private IngestionJob insertOrReplay(IngestionJob job) {
        try {
            db.writeCreateOrGet1(
                    job.tenantId(),
                    job.jobId(),
                    job.idempotencyKey(),
                    job.userId(),
                    write(job.scopes()),
                    job.department(),
                    job.traceId(),
                    job.documentId(),
                    job.displayName(),
                    job.category(),
                    job.documentVersion(),
                    job.newDocument(),
                    job.revision(),
                    job.source().bucket(),
                    job.source().objectKey(),
                    job.source().contentHash(),
                    job.source().contentType(),
                    job.source().size(),
                    job.status().name(),
                    writeSinks(job.sinks()),
                    write(job.requiredSinks().stream()
                            .map(Enum::name).collect(Collectors.toUnmodifiableSet())),
                    job.error(),
                    Timestamp.from(job.createdAt()),
                    Timestamp.from(job.updatedAt()),
                    job.execution().retries(),
                    timestamp(job.execution().nextRetryAt()),
                    job.execution().errorCode(),
                    job.execution().failedStage(),
                    job.execution().leaseOwner(),
                    timestamp(job.execution().leaseUntil()),
                    job.preparation() == null ? null : write(job.preparation()));
            return job;
        } catch (DuplicateKeyException ex) {
            return findByIdempotency(job.tenantId(), job.idempotencyKey())
                    .orElseThrow(() -> new IngestionJobConflictException("jobId already exists"));
        }
    }

    @Override
    public Optional<IngestionJob> find(String tenantId, String jobId) {
        return Rows.map(db.readFind1(tenantId, jobId), rowMapper)
                .stream().findFirst();
    }

    @Override
    public IngestionJob save(IngestionJob job, long expectedRevision) {
        if (job.revision() != expectedRevision) {
            throw new IngestionJobConflictException("stale ingestion job revision");
        }
        long nextRevision = expectedRevision + 1;
        int updated = db.writeSave1(
                nextRevision,
                job.status().name(),
                writeSinks(job.sinks()),
                write(job.requiredSinks().stream()
                        .map(Enum::name).collect(Collectors.toUnmodifiableSet())),
                job.error(),
                Timestamp.from(job.updatedAt()),
                job.execution().retries(),
                timestamp(job.execution().nextRetryAt()),
                job.execution().errorCode(),
                job.execution().failedStage(),
                job.execution().leaseOwner(),
                timestamp(job.execution().leaseUntil()),
                job.tenantId(),
                job.jobId(),
                expectedRevision,
                job.preparation() == null ? null : write(job.preparation()),
                write(IngestionPreparation.PENDING));
        if (updated != 1) {
            throw new IngestionJobConflictException("stale ingestion job revision");
        }
        return job.withRevision(nextRevision);
    }

    /** 全局守卫序列化额度检查/租约写入；CAS 冲突使整个事务回滚，不消耗公平轮次。 */
    /** 与在线领取共用短事务。默认单租户额度为一时不启动重建。 */
    public Optional<String> acquireBuild(String tenant, IngestionJobProperties limits) {
        if (tenant == null || tenant.isBlank()) throw new IllegalArgumentException("INDEX_BUILD_TENANT");
        return admission.execute(status -> {
            var guard = db.lockAdmission();
            if (guard == null || !java.util.Objects.equals(guard.globalLimit,limits.getGlobalConcurrency())
                    || !java.util.Objects.equals(guard.tenantLimit,limits.getTenantConcurrency()))
                return Optional.empty();
            String token = java.util.UUID.randomUUID().toString();
            if (db.countActive(Timestamp.from(Instant.now())) >= guard.globalLimit - 1) return Optional.empty();
            return db.acquireBuild(tenant,token,guard.globalLimit,guard.tenantLimit)==1 ? Optional.of(token) : Optional.empty();
        });
    }

    /** 已过期的执行者不得归还其他副本的新令牌。 */
    public boolean releaseBuild(String token) {
        return Boolean.TRUE.equals(admission.execute(status -> db.releaseBuild(token)==1));
    }

    @Override
    public Optional<Claim> claim(ClaimRequest request) {
        return admission.execute(status -> {
            var guard = db.lockAdmission();
            if (guard == null) throw new IngestionResourceException(IngestionResourceError.ADMISSION_CONFIG);
            if (guard.globalLimit == null && guard.tenantLimit == null) {
                db.bindAdmissionPolicy(request.globalLimit(),request.tenantLimit());
            } else if (!java.util.Objects.equals(guard.globalLimit,request.globalLimit())
                    || !java.util.Objects.equals(guard.tenantLimit,request.tenantLimit())) {
                throw new IngestionResourceException(IngestionResourceError.ADMISSION_CONFIG);
            }
            if (db.countActive(Timestamp.from(request.now())) >= request.globalLimit()) return Optional.empty();
            var candidates = db.nextFair(request.tenantId(),request.jobId(),Timestamp.from(request.now()),request.tenantLimit());
            if (candidates.isEmpty()) return Optional.empty();
            var original = rowMapper.apply(candidates.getFirst(),0);
            var started = original.status() == IngestionStatus.RECEIVED
                    ? IngestionJobStateMachine.start(original,request.now()) : original;
            var leased = save(started.withExecution(started.execution().lease(java.util.UUID.randomUUID().toString(),
                    request.now().plus(request.leaseDuration()))), original.revision());
            long sequence = Math.incrementExact(guard.grantSequence);
            if (db.advanceAdmission(sequence) != 1) throw new IngestionJobConflictException("admission guard missing");
            if (db.updateTenantTurn(original.tenantId(),sequence) == 0) db.insertTenantTurn(original.tenantId(),sequence);
            return Optional.of(new Claim(original,leased));
        });
    }

    @Override
    public List<IngestionJob> findRunnable(int limit) {
        if (limit < 1) {
            return List.of();
        }
        return Rows.map(db.readFindRunnable1(limit), rowMapper);
    }

    @Override
    public List<IngestionJob> findRecoverable(Instant processingStaleBefore, int limit) {
        return findRecoverable(processingStaleBefore, Instant.now(), limit);
    }

    @Override
    public List<IngestionJob> findRecoverable(Instant processingStaleBefore, Instant now, int limit) {
        if (limit < 1) {
            return List.of();
        }
        return Rows.map(db.readFindRecoverable1(Timestamp.from(now), Timestamp.from(now), Timestamp.from(processingStaleBefore), limit), rowMapper);
    }

    @Override
    public Optional<IngestionJob> findByDocumentVersion(String tenantId, String documentId, long version) {
        return Rows.map(db.findByDocumentVersion(tenantId, documentId, version), rowMapper).stream().findFirst();
    }

    @Override
    public Optional<IngestionJob> findByIdempotency(String tenantId, String idempotencyKey) {
        return Rows.map(db.readFindByIdempotency1(tenantId, idempotencyKey), rowMapper)
                .stream().findFirst();
    }

    @Override
    public List<IngestionJob> inventory(String tenant,int limit) {
        if (limit<1 || limit>10000) throw new IllegalArgumentException("INDEX_INVENTORY_LIMIT");
        var rows=db.inventory(tenant,limit+1);
        if (rows.size()>limit) throw new IllegalStateException("INDEX_INVENTORY_LIMIT");
        return Rows.map(rows,rowMapper);
    }

    @Override
    public Map<IngestionStatus, Long> countsByStatus() {
        Map<IngestionStatus, Long> result = new EnumMap<>(IngestionStatus.class);
        db.countsByStatus().forEach(row -> result.put(IngestionStatus.valueOf(row.status), row.total));
        return result;
    }

    @Override
    public Optional<Instant> oldestPending() {
        Timestamp oldest = Rows.one(db.readOldestPending1());
        return Optional.ofNullable(oldest).map(Timestamp::toInstant);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private void initialize() {
        db.readInitialize1();
        // 校验 V12 已运行；启动读取不创建业务守卫行。
        db.contentGeneration("", "");
        // 启动时检测 V10 缺失，避免服务健康而领取轮询持续失败；自动提交查询立即释放锁。
        if (db.lockAdmission() == null) throw new IngestionResourceException(IngestionResourceError.ADMISSION_CONFIG);
    }

    private String writeSinks(Map<IngestionSink, IngestionSinkState> sinks) {
        return write(sinks.entrySet().stream().collect(Collectors.toMap(
                entry -> entry.getKey().name(),
                entry -> entry.getValue().name())));
    }

    private String write(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            throw new IllegalStateException("cannot serialize ingestion job", ex);
        }
    }

    private <T> T read(String value, TypeReference<T> type) {
        try {
            return mapper.readValue(value, type);
        } catch (JacksonException ex) {
            throw new IllegalStateException("cannot deserialize ingestion job", ex);
        }
    }
}
