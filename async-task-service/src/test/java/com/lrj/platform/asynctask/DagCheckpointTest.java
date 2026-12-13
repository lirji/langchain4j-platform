package com.lrj.platform.asynctask;

import tools.jackson.databind.ObjectMapper;
import com.lrj.platform.protocol.asynctask.*;
import com.lrj.platform.security.AsyncTaskWorkerToken;
import com.lrj.platform.security.InternalToken;
import com.lrj.platform.security.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import com.lrj.platform.migrations.SchemaMigrationRunner;
import com.lrj.platform.migrations.SchemaName;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

/** 同一套断言用于 H2 和隔离 MySQL，检查提交窗口与 fencing。 */
class DagCheckpointTest {
    private DriverManagerDataSource dataSource;
    private DagCheckpointStore checkpoints;
    private JdbcAsyncTaskStore tasks;
    private ReadOnlyTaskDispatch dispatch;
    private JdbcTemplate jdbc;
    private AsyncTask task;
    private AsyncTaskWorkerToken.Principal worker;

    @BeforeEach void setup() {
        String url = System.getenv("DISPATCH_TEST_DB_URL");
        if (url != null && !url.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/lc4j_dispatch_it_[a-z0-9_]+(?:\\?.*)?"))
            throw new IllegalArgumentException("isolated database required");
        var ds = url == null ? AsyncTaskTestDatabase.migrated("checkpoint_" + UUID.randomUUID())
            : new DriverManagerDataSource(url, System.getenv("DISPATCH_TEST_DB_USER"), System.getenv("DISPATCH_TEST_DB_PASSWORD"));
        SchemaMigrationRunner.migrate(ds, SchemaName.ASYNC_TASK);
        dataSource = ds;
        jdbc = new JdbcTemplate(ds);
        // MySQL 用例共用临时库，事件表独立保留，复用任务 ID 前需清除上个用例的事件。
        jdbc.update("DELETE FROM ASYNC_TASK_EVENT WHERE TASK_ID='test'");
        jdbc.update("DELETE FROM ASYNC_TASK");
        var tx = new DataSourceTransactionManager(ds);
        tasks = new JdbcAsyncTaskStore(ds, new ObjectMapper(), Duration.ofHours(24), tx,
            new StaticListableBeanFactory().getBeanProvider(AsyncTaskLifecycleOutbox.class));
        dispatch = new ReadOnlyTaskDispatch(ds, tx, tasks,
            new InternalToken("test-dispatch-internal-secret-32-characters", Duration.ofMinutes(5)), 4, 1, 60);
        checkpoints = new DagCheckpointStore(ds, tx, new ObjectMapper(), new JdbcAsyncTaskEventJournal(ds, new ObjectMapper(), tx));
        var now = Instant.now();
        dispatch.create(new AsyncTask("test", "acme", "alice", "agent.readonly.dag.v2", AsyncTaskStatus.PENDING,
            Map.of("goal", "readonly"), null, null, null, now, now, null),
            new TenantContext.Tenant("acme", "alice", Set.of("agent")), "trace");
        assertThat(dispatch.claim("agentscope-platform.old")).isNull();
        task = dispatch.claim("agentscope-platform.one", 1).task();
        worker = principal("acme", "alice", task.leaseOwnerId());
    }
    private AsyncTaskWorkerToken.Principal principal(String tenant, String user, String owner) {
        return new AsyncTaskWorkerToken.Principal("agentscope-platform", tenant, user, owner);
    }
    private Map<String,Object> state(int calls) {
        return Map.of("schemaVersion", 1, "binding", "a".repeat(64), "deadline", 9999999999L,
            "modelCalls", calls, "reservedTokens", calls * 100, "operations", Map.of());
    }
    private DagCheckpoint access(AsyncTaskWorkerToken.Principal who, long epoch, Long revision, Map<String,Object> state) {
        return checkpoints.access("test", who, new DagCheckpointRequest(epoch, revision, state));
    }
    @Test void writesAndEventAreAtomicAndRevisionIsFenced() {
        assertThat(access(worker, task.leaseEpoch(), null, null).revision()).isZero();
        assertThat(access(worker, task.leaseEpoch(), 0L, state(1)).revision()).isEqualTo(1);
        assertThat(access(worker, task.leaseEpoch(), null, null).state()).containsEntry("modelCalls", 1);
        assertThatThrownBy(() -> access(worker, task.leaseEpoch(), 0L, state(2))).hasMessageContaining("409");
        assertThatThrownBy(() -> access(worker, task.leaseEpoch(), 1L, state(0))).hasMessageContaining("409");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ASYNC_TASK_EVENT WHERE TASK_ID='test'", Integer.class)).isEqualTo(1);
    }
    @Test void takeoverKeepsResultButRejectsOldEpochAndCancel() {
        access(worker, task.leaseEpoch(), 0L, state(1));
        jdbc.update("UPDATE ASYNC_TASK SET LEASE_EXPIRES_AT=1 WHERE TASK_ID='test'");
        assertThatThrownBy(() -> access(worker, task.leaseEpoch(), null, null)).hasMessageContaining("409");
        var next = dispatch.claim("agentscope-platform.two", 1).task();
        var nextWorker = principal("acme", "alice", next.leaseOwnerId());
        assertThat(access(nextWorker, next.leaseEpoch(), null, null).revision()).isEqualTo(1);
        assertThatThrownBy(() -> access(worker, task.leaseEpoch(), 1L, state(2))).hasMessageContaining("409");
        jdbc.update("UPDATE ASYNC_TASK SET STATUS='CANCELLED' WHERE TASK_ID='test'");
        assertThatThrownBy(() -> access(nextWorker, next.leaseEpoch(), 1L, state(2))).hasMessageContaining("409");
    }
    @Test void tenantAndActorCannotReadOrWriteCheckpoint() {
        assertThatThrownBy(() -> access(principal("globex", "alice", task.leaseOwnerId()), task.leaseEpoch(), null, null)).hasMessageContaining("404");
        assertThatThrownBy(() -> access(principal("acme", "bob", task.leaseOwnerId()), task.leaseEpoch(), 0L, state(1))).hasMessageContaining("404");
        assertThatThrownBy(() -> access(principal("acme", "alice", "agentscope-platform.other"), task.leaseEpoch(), null, null)).hasMessageContaining("409");
    }
    @Test void eventFailureRollsBackSnapshot() {
        var journal = org.mockito.Mockito.mock(AsyncTaskEventJournal.class);
        org.mockito.Mockito.when(journal.append(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.any())).thenThrow(new IllegalStateException("event write failed"));
        var broken = new DagCheckpointStore(dataSource, new DataSourceTransactionManager(dataSource), new ObjectMapper(), journal);
        assertThatThrownBy(() -> broken.access("test", worker, new DagCheckpointRequest(task.leaseEpoch(), 0L, state(1))))
            .hasMessageContaining("event write failed");
        assertThat(access(worker, task.leaseEpoch(), null, null).revision()).isZero();
    }
    @Test void concurrentCompareAndSetHasExactlyOneWinner() throws Exception {
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i=0; i<2; i++) futures.add(pool.submit(() -> {
                try { access(worker, task.leaseEpoch(), 0L, state(1)); return true; }
                catch (org.springframework.web.server.ResponseStatusException e) {
                    assertThat(e.getStatusCode().value()).isEqualTo(409); return false;
                }
            }));
            int winners=0;
            for (var f : futures) if (f.get()) winners++;
            assertThat(winners).isEqualTo(1);
        }
    }
    @Test void tombstoneMakesCheckpointInaccessibleAndPreservesAuditData() {
        access(worker, task.leaseEpoch(), 0L, state(1));
        jdbc.update("UPDATE ASYNC_TASK SET STATUS='SUCCEEDED', FINISHED_AT=1 WHERE TASK_ID='test'");
        tasks.cleanup();
        assertThatThrownBy(() -> access(worker, task.leaseEpoch(), null, null)).hasMessageContaining("404");
        assertThat(jdbc.queryForObject("SELECT DELETED FROM ASYNC_TASK_DAG_CHECKPOINT WHERE TASK_ID='test'", Integer.class)).isEqualTo(1);
    }
    private Map<String, Object> snapshot(String digest, String version, String status, boolean reusable, Object result) {
        var op = new java.util.HashMap<String, Object>();
        op.put("fingerprint", digest.repeat(64));
        op.put("version", version);
        op.put("status", status);
        op.put("reusable", reusable);
        op.put("result", result);
        var snapshot = new java.util.HashMap<>(state(1));
        snapshot.put("operations", Map.of("node", op));
        return snapshot;
    }

    @Test void onlyRunningVersionCanCompleteAndCommittedResultsCannotDisappear() {
        long epoch = task.leaseEpoch();
        var running = new java.util.HashMap<>(state(1));
        running.put("operations", Map.of("node", Map.of("fingerprint", "a".repeat(64), "version", "v1", "status", "RUNNING")));
        var done = snapshot("a", "v1", "DONE", true, Map.of("answer", "ok"));
        assertThatThrownBy(() -> access(worker, epoch, 0L, done)).hasMessageContaining("409");
        assertThatThrownBy(() -> access(worker, epoch, 0L, snapshot("a", "v1", "RUNNING", true, null)))
                .hasMessageContaining("400");
        access(worker, epoch, 0L, running);
        assertThatThrownBy(() -> access(worker, epoch, 1L, snapshot("a", "v2", "DONE", true, "wrong")))
                .hasMessageContaining("409");
        assertThatThrownBy(() -> access(worker, epoch, 1L, snapshot("a", "v1", "DONE", true, null)))
                .hasMessageContaining("400");
        access(worker, epoch, 1L, done);
        assertThatThrownBy(() -> access(worker, epoch, 2L, state(1))).hasMessageContaining("409");
        assertThatThrownBy(() -> access(worker, epoch, 2L, snapshot("a", "v1", "DONE", true, "changed")))
                .hasMessageContaining("409");
        assertThatThrownBy(() -> access(worker, epoch, 2L, snapshot("a", "v2", "RUNNING", false, null)))
                .hasMessageContaining("409");
        assertThat(access(worker, epoch, null, null).state()).isEqualTo(done);
        access(worker, epoch, 2L, snapshot("b", "v2", "RUNNING", false, null));
        access(worker, epoch, 3L, snapshot("b", "v3", "RUNNING", false, null));
        assertThat(access(worker, epoch, 4L, snapshot("b", "v3", "DONE", false, "new")).revision()).isEqualTo(5);
    }

    @Test void invalidVersionAndOversizedSnapshotAreRejected() {
        var wrong = new java.util.HashMap<String,Object>(state(0));
        wrong.put("schemaVersion", 2);
        assertThatThrownBy(() -> access(worker, task.leaseEpoch(), 0L, wrong)).hasMessageContaining("400");
        wrong.put("schemaVersion", 1);
        wrong.put("operations", Map.of("node", "x".repeat(2_097_152)));
        assertThatThrownBy(() -> access(worker, task.leaseEpoch(), 0L, wrong)).hasMessageContaining("413");
        assertThat(access(worker, task.leaseEpoch(), null, null).revision()).isZero();
    }

    /** 真正退出第一个 Python 进程，检查另一进程只重跑中断的节点。 */
    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_PYTHON", matches = ".+")
    void resumesReplanAcrossProcesses() throws Exception {
        runWorker(task, worker, "first", 73);
        var before = access(worker, task.leaseEpoch(), null, null);
        assertThat(before.revision()).isPositive();
        jdbc.update("UPDATE ASYNC_TASK SET LEASE_EXPIRES_AT=1 WHERE TASK_ID='test'");
        var next = dispatch.claim("agentscope-platform.two", 1).task();
        var owner = principal("acme", "alice", next.leaseOwnerId());
        assertThatThrownBy(() -> access(worker, task.leaseEpoch(), null, null)).hasMessageContaining("409");
        runWorker(next, owner, "resume", 0);
        var after = access(owner, next.leaseEpoch(), null, null);
        assertThat(after.revision()).isGreaterThan(before.revision());
        assertThat(after.state().get("deadline")).isEqualTo(before.state().get("deadline"));
        assertThat(after.state().toString()).doesNotContain("fixture-only");
    }

    /** 接管进程读到检查点后用户取消，下一次写入必须失败且任务不能再领取。 */
    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_PYTHON", matches = ".+")
    void cancellationFencesRecoveringProcess() throws Exception {
        runWorker(task, worker, "first", 73);
        jdbc.update("UPDATE ASYNC_TASK SET LEASE_EXPIRES_AT=1 WHERE TASK_ID='test'");
        var next = dispatch.claim("agentscope-platform.two", 1).task();
        runWorker(next, principal("acme", "alice", next.leaseOwnerId()), "cancel", 74);
        assertThat(dispatch.claim("agentscope-platform.three", 1)).isNull();
    }

    private void runWorker(AsyncTask lease, AsyncTaskWorkerToken.Principal actor,
                           String phase, int expectedExit) throws Exception {
        var json = new ObjectMapper();
        var builder = new ProcessBuilder(System.getenv("AGENTSCOPE_TEST_PYTHON"), "-I", "-B",
                "src/test/resources/dag_recovery_worker.py", Long.toString(lease.leaseEpoch()), phase);
        builder.environment().clear();
        var process = builder.redirectError(ProcessBuilder.Redirect.INHERIT).start();
        // 超时终止子进程，让阻塞读取也能退出。
        process.onExit().orTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                .exceptionally(error -> process.destroyForcibly());
        try (var input = process.inputReader(); var output = process.outputWriter()) {
            String line;
            while ((line = input.readLine()) != null) {
                var request = json.readValue(line, DagCheckpointRequest.class);
                if ("cancel".equals(phase) && request.state() != null) {
                    var cancelled = tasks.transition("test", "acme", null, AsyncTaskStatus.CANCELLED,
                            null, "cancelled by user");
                    assertThat(cancelled.changed()).isTrue();
                    assertThatThrownBy(() -> checkpoints.access("test", actor, request)).hasMessageContaining("409");
                    output.write("409");
                    output.newLine();
                    output.flush();
                    continue;
                }
                var response = checkpoints.access("test", actor, request);
                output.write(json.writeValueAsString(response));
                output.newLine();
                output.flush();
            }
            assertThat(process.waitFor()).isEqualTo(expectedExit);
        } finally {
            process.destroyForcibly();
        }
    }
}
