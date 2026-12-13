package com.lrj.platform.asynctask;

import com.lrj.platform.protocol.event.AsyncTaskLifecycleMessage;
import tools.jackson.databind.ObjectMapper;
import com.lrj.platform.protocol.asynctask.AsyncTask;
import com.lrj.platform.protocol.asynctask.AsyncTaskStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * JdbcAsyncTaskStoreTest：基于内存 H2（MySQL 兼容模式）验证 {@link JdbcAsyncTaskStore} 的关键语义——
 * 「非终态→终态」转变时在同一事务内原子写一条生命周期 outbox 行（非终态更新与已终态 no-op 均不入队，
 * EVENT_ID 幂等），以及 SQL 层租约的抢占（活跃租约阻断他人）、过期重认领与终态任务不可被租约修改。
 */
class JdbcAsyncTaskStoreTest {

    @Test
    void missingSchemaFailsWithoutCreatingTables() {
        DataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:async_task_missing_schema;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");

        assertThatThrownBy(() -> new JdbcAsyncTaskStore(
                dataSource,
                new ObjectMapper(),
                Duration.ofHours(1),
                new DataSourceTransactionManager(dataSource),
                provider(null)))
                .isInstanceOf(DataAccessException.class);
        assertThat(new JdbcTemplate(dataSource).queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='ASYNC_TASK'",
                Integer.class)).isZero();
    }

    @Test
    void transitionToTerminal_atomicallyWritesLifecycleOutboxRow() throws Exception {
        DataSource ds = h2("async_task_lifecycle_atomic");
        AsyncTaskLifecycleOutbox outbox = new AsyncTaskLifecycleOutbox(ds); // 与 store 同一数据源 → 同事务
        ObjectMapper mapper = new ObjectMapper();
        JdbcAsyncTaskStore store = new JdbcAsyncTaskStore(ds, mapper, Duration.ofHours(1),
                new DataSourceTransactionManager(ds), provider(outbox));
        store.put(task("task-x", AsyncTaskStatus.RUNNING, null, null));
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        // 非终态更新：不写 outbox
        store.update("task-x", t -> AsyncTaskStore.withStatus(t, AsyncTaskStatus.RUNNING, null, null));
        assertThat(count(jdbc)).isZero();

        // 转终态：同事务内原子写一条 outbox
        store.update("task-x", t -> AsyncTaskStore.withStatus(t, AsyncTaskStatus.SUCCEEDED, Map.of("a", 1), null));
        assertThat(count(jdbc)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT EVENT_ID FROM ASYNC_TASK_LIFECYCLE_OUTBOX", String.class))
                .isEqualTo("asynctask:task-x:SUCCEEDED");

        // 旧版中继仍需读懂新版生产者提交的事件和 ISO 时间。
        var legacy = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var row = outbox.claimDue(System.currentTimeMillis(), 1).getFirst();
        var message = legacy.readValue(row.payloadJson(), AsyncTaskLifecycleMessage.class);
        assertThat(message.eventId()).isEqualTo(row.eventId());
        assertThat(message.result()).isEqualTo(Map.of("a", 1));
        assertThat(legacy.readTree(row.payloadJson()).path("occurredAt").asText())
                .isEqualTo(message.occurredAt().toString());

        // 已终态的 no-op 重写：不重复入队（EVENT_ID 幂等 + 终态转变判定）
        store.update("task-x", t -> t);
        assertThat(count(jdbc)).isEqualTo(1);
    }

    private static int count(JdbcTemplate jdbc) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM ASYNC_TASK_LIFECYCLE_OUTBOX", Integer.class);
        return n == null ? 0 : n;
    }

    @Test
    void duplicateInsertPreservesTheActiveLease() {
        var store = store("async_task_duplicate_insert");
        var task = task("same", AsyncTaskStatus.PENDING, null, null);
        store.insert(task);
        store.lease("same", "first", Instant.now().plusSeconds(30)).orElseThrow();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> store.insert(task))
                .isInstanceOf(AsyncTaskStore.TaskAlreadyExists.class);
        assertThat(store.get("same").orElseThrow().leaseOwnerId()).isEqualTo("first");
    }

    @Test
    void leaseBlocksAnotherWorkerWhileLeaseIsActive() {
        JdbcAsyncTaskStore store = store("async_task_lease_active");
        store.put(task("task-1", AsyncTaskStatus.PENDING, null, null));

        AsyncTask first = store.lease("task-1", "worker-1", Instant.now().plusSeconds(30)).orElseThrow();
        AsyncTask second = store.lease("task-1", "worker-2", Instant.now().plusSeconds(30)).orElseThrow();

        assertThat(first.leaseOwnerId()).isEqualTo("worker-1");
        assertThat(second.leaseOwnerId()).isEqualTo("worker-1");
    }

    @Test
    void leaseCanReclaimExpiredLease() {
        JdbcAsyncTaskStore store = store("async_task_lease_expired");
        store.put(task("task-1", AsyncTaskStatus.RUNNING, "worker-1", Instant.now().minusSeconds(1)));

        AsyncTask reclaimed = store.lease("task-1", "worker-2", Instant.now().plusSeconds(30)).orElseThrow();

        assertThat(reclaimed.status()).isEqualTo(AsyncTaskStatus.RUNNING);
        assertThat(reclaimed.leaseOwnerId()).isEqualTo("worker-2");
        assertThat(reclaimed.leaseExpiresAt()).isAfter(Instant.now());
    }

    @Test
    void statusCountsComeFromSharedJdbcState() {
        String database = "async_task_status_counts";
        JdbcAsyncTaskStore firstReplica = store(database);
        JdbcAsyncTaskStore secondReplica = store(database);
        firstReplica.put(task("pending-1", AsyncTaskStatus.PENDING, null, null));
        firstReplica.put(task(
                "running-1",
                AsyncTaskStatus.RUNNING,
                "worker-1",
                Instant.now().plusSeconds(30)));

        assertThat(secondReplica.countByStatus(AsyncTaskStatus.PENDING)).isEqualTo(1);
        assertThat(secondReplica.countByStatus(AsyncTaskStatus.RUNNING)).isEqualTo(1);
        assertThat(secondReplica.countByStatus(AsyncTaskStatus.SUCCEEDED)).isZero();
    }

    @Test
    void leaseDoesNotModifyTerminalTask() {
        JdbcAsyncTaskStore store = store("async_task_lease_terminal");
        store.put(task("task-1", AsyncTaskStatus.CANCELLED, null, null));

        AsyncTask task = store.lease("task-1", "worker-1", Instant.now().plusSeconds(30)).orElseThrow();

        assertThat(task.status()).isEqualTo(AsyncTaskStatus.CANCELLED);
        assertThat(task.leaseOwnerId()).isNull();
    }

    @Test
    void statusTransitionAtomicallyRequiresCurrentLiveLease() {
        JdbcAsyncTaskStore store = store("async_task_transition_live_lease");
        store.put(task("without-lease", AsyncTaskStatus.PENDING, null, null));
        store.put(task(
                "expired-lease",
                AsyncTaskStatus.RUNNING,
                "worker-1",
                Instant.now().minusSeconds(1)));
        store.put(task(
                "live-lease",
                AsyncTaskStatus.RUNNING,
                "worker-1",
                Instant.now().plusSeconds(30)));

        assertThat(store.transition(
                "without-lease", "acme", "worker-1", AsyncTaskStatus.SUCCEEDED, Map.of(), null).changed())
                .isFalse();
        assertThat(store.transition(
                "expired-lease", "acme", "worker-1", AsyncTaskStatus.SUCCEEDED, Map.of(), null).changed())
                .isFalse();
        assertThat(store.transition(
                "live-lease", "acme", "worker-1", AsyncTaskStatus.SUCCEEDED, Map.of(), null).changed())
                .isTrue();
    }

    @Test
    void sameServiceReplicasRequireLeaseEpochAndStaleOwnerIsFencedAfterTakeover() {
        JdbcAsyncTaskStore store = store("async_task_lease_fencing");
        store.put(task("task-1", AsyncTaskStatus.PENDING, null, null));

        AsyncTaskStore.LeaseResult first = store.lease(
                "task-1", "agentscope-orchestrator", Instant.now().plusSeconds(30), null);
        AsyncTaskStore.LeaseResult duplicateReplica = store.lease(
                "task-1", "agentscope-orchestrator", Instant.now().plusSeconds(30), null);
        AsyncTaskStore.LeaseResult renewed = store.lease(
                "task-1",
                "agentscope-orchestrator",
                Instant.now().plusSeconds(30),
                first.task().leaseEpoch());

        assertThat(first.acquired()).isTrue();
        assertThat(first.task().leaseEpoch()).isEqualTo(1L);
        assertThat(duplicateReplica.acquired()).isFalse();
        assertThat(renewed.acquired()).isTrue();
        assertThat(renewed.task().leaseEpoch()).isEqualTo(1L);

        store.update("task-1", task -> AsyncTaskStore.withLease(
                task,
                "agentscope-orchestrator",
                Instant.now().minusSeconds(1),
                task.leaseEpoch()));
        AsyncTaskStore.LeaseResult takeover = store.lease(
                "task-1", "agentscope-orchestrator", Instant.now().plusSeconds(30), null);

        assertThat(takeover.acquired()).isTrue();
        assertThat(takeover.task().leaseEpoch()).isEqualTo(2L);
        assertThat(store.transition(
                "task-1",
                "acme",
                "agentscope-orchestrator",
                first.task().leaseEpoch(),
                AsyncTaskStatus.SUCCEEDED,
                Map.of("late", true),
                null).changed()).isFalse();
        assertThat(store.transition(
                "task-1",
                "acme",
                "agentscope-orchestrator",
                takeover.task().leaseEpoch(),
                AsyncTaskStatus.SUCCEEDED,
                Map.of("winner", true),
                null).changed()).isTrue();
    }

    @Test
    void orphanSweepFailsLegacyRunningTaskWithoutLeaseAfterGrace() {
        JdbcAsyncTaskStore store = store("async_task_orphan_null_lease");
        Instant old = Instant.now().minusSeconds(120);
        store.put(new AsyncTask(
                "legacy-task",
                "acme",
                "alice",
                "agent.task",
                AsyncTaskStatus.RUNNING,
                Map.of(),
                null,
                null,
                null,
                old,
                old,
                null,
                null,
                null));

        var failed = store.failOrphans(
                Set.of("agent.task"),
                Instant.now().minusSeconds(60),
                Instant.now().minusSeconds(30),
                10,
                AsyncTaskOrphanReaper.ORPHAN_ERROR);

        assertThat(failed).extracting(AsyncTask::taskId).containsExactly("legacy-task");
        assertThat(store.get("legacy-task").orElseThrow().status())
                .isEqualTo(AsyncTaskStatus.FAILED);
    }

    private static JdbcAsyncTaskStore store(String dbName) {
        DataSource dataSource = h2(dbName);
        return new JdbcAsyncTaskStore(dataSource, new ObjectMapper(), Duration.ofHours(1),
                new DataSourceTransactionManager(dataSource), provider(null));
    }

    private static DataSource h2(String dbName) {
        return AsyncTaskTestDatabase.migrated(dbName);
    }

    /** 极简 ObjectProvider：只需 getIfAvailable()（JdbcAsyncTaskStore 唯一用到），其余委托它。 */
    static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<>() {
            @Override public T getObject() { return value; }
            @Override public T getObject(Object... args) { return value; }
            @Override public T getIfAvailable() { return value; }
            @Override public T getIfUnique() { return value; }
        };
    }

    private static AsyncTask task(String taskId,
                                  AsyncTaskStatus status,
                                  String leaseOwnerId,
                                  Instant leaseExpiresAt) {
        Instant now = Instant.now();
        return new AsyncTask(
                taskId,
                "acme",
                "alice",
                "agent.run",
                status,
                Map.of("goal", "test"),
                null,
                status == AsyncTaskStatus.CANCELLED ? "cancelled by user" : null,
                null,
                now,
                now,
                status.isTerminal() ? now : null,
                leaseOwnerId,
                leaseExpiresAt);
    }
}
