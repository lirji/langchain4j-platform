package com.lrj.platform.workflow;

import com.lrj.platform.audit.AuditLogger;
import com.lrj.platform.protocol.workflow.RefundDispatchRequest;
import com.lrj.platform.security.OutboundWebhookSigner;
import java.time.Instant;
import com.lrj.platform.security.OutboundCallbackPolicy;
import com.lrj.platform.security.TenantContext;
import org.flowable.engine.ProcessEngine;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.delegate.DelegateExecution;
import org.flowable.engine.delegate.ExecutionListener;
import org.flowable.spring.SpringProcessEngineConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * 用真实 H2/MySQL-mode + Flowable 验证退款幂等账本的数据库并发与事务边界。
 * 默认测试套件排除；{@code -Pflowable-it} 单独运行。
 */
@Tag("flowable-it")
class WorkflowIdempotencyAtomicityTest {

    private ProcessEngine engine;
    private WorkflowService service;
    private ControllableDelegates delegates;
    private CountingStore store;
    private JdbcTemplate jdbc;
    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        DataSource dataSource = WorkflowTestDatabase.migrated(
                "workflow-idem-" + System.nanoTime(), ";LOCK_TIMEOUT=10000");
        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        delegates = new ControllableDelegates();

        SpringProcessEngineConfiguration config = new SpringProcessEngineConfiguration();
        config.setDataSource(dataSource);
        config.setTransactionManager(transactionManager);
        config.setDatabaseSchemaUpdate("false");
        config.setDatabaseType("mysql");
        config.setHistory("audit");
        config.setAsyncExecutorActivate(false);
        Map<Object, Object> beans = new HashMap<>();
        beans.put("serviceTaskDelegates", delegates);
        beans.put("workflowTerminalOutboxListener", (ExecutionListener) execution -> { });
        config.setBeans(beans);

        engine = config.buildProcessEngine();
        engine.getRepositoryService().createDeployment()
                .addClasspathResource("processes/refund-approval.bpmn20.xml")
                .deploy();

        JdbcWorkflowIdempotencyStore jdbcStore = new JdbcWorkflowIdempotencyStore(dataSource);
        store = new CountingStore(jdbcStore);
        jdbc = new JdbcTemplate(dataSource);
        WorkflowProperties properties = new WorkflowProperties();
        RuntimeService runtimeService = engine.getRuntimeService();
        service = new WorkflowService(
                runtimeService,
                engine.getTaskService(),
                engine.getHistoryService(),
                mock(AuditLogger.class),
                properties,
                mock(WorkflowReplyStore.class),
                mock(WorkflowMetrics.class),
                new WorkflowOutbox(dataSource),
                mock(WorkflowAsyncTaskNotifier.class),
                new WorkflowTerminalEventOutbox(dataSource),
                mock(ApplicationEventPublisher.class),
                mock(OutboundCallbackPolicy.class),
                store,
                transactionManager);
        executor = Executors.newFixedThreadPool(2);
    }

    private static final String SECRET = "test-only-dispatch-secret-at-least-32-bytes";
    private static final String KEY = "agent-refund-" + "a".repeat(64);

    private RefundDispatch dispatch() {
        var ds = jdbc.getDataSource();
        return new RefundDispatch(ds, new DataSourceTransactionManager(ds), service, SECRET);
    }

    private RefundDispatchRequest signedRequest() {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("agent"), "sales"));
        var expires = Instant.now().plusSeconds(90);
        var proof = OutboundWebhookSigner.sign(SECRET, "refund.dispatch.v1", KEY, expires,
                WorkflowService.sha256("acme", "alice", "sales", "退款订单 101"));
        return new RefundDispatchRequest("退款订单 101", KEY, proof.timestamp(), proof.signature());
    }

    @Test
    void dispatchRecoveryCompetesWithReplayAfterCrash() throws Exception {
        var request = signedRequest();
        // 进程在意图提交后停止。两个新执行器使用独立连接竞争恢复。
        dispatch().accept(request);
        assertThat(ledgerCount()).isZero();
        var worker = dispatch();
        var other = dispatch();
        delegates.blockFirstAssess();
        var first = executor.submit(worker::recover);
        try {
            assertThat(delegates.awaitFirstAssess()).isTrue();
            var second = executor.submit(other::recover);
            delegates.releaseFirstAssess();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        } finally {
            delegates.releaseFirstAssess();
        }
        var result = other.submit(request);
        assertThat(result.deduplicated()).isTrue();
        assertThat(service.refundReceipt("default", request.message(), KEY, null).instanceId())
                .isEqualTo(result.instanceId());
        assertThat(delegates.assessCalls).hasValue(1);
        assertThat(ledgerCount()).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM WF_REFUND_DISPATCH WHERE STATUS='COMMITTED' AND MESSAGE_TEXT IS NULL", Integer.class)).isOne();
    }

    @Test
    void dispatchRejectsChangedAuthorityAndStopsExpiredWork() {
        var request = signedRequest();
        var worker = dispatch();
        worker.accept(request);
        for (var caller : java.util.List.of(
                new TenantContext.Tenant("acme", "alice", Set.of(), "sales"),
                new TenantContext.Tenant("acme", "bob", Set.of("agent"), "sales"),
                new TenantContext.Tenant("acme", "alice", Set.of("agent"), "other"),
                new TenantContext.Tenant("other", "alice", Set.of("agent"), "sales"))) {
            TenantContext.set(caller);
            assertThatThrownBy(() -> worker.submit(request)).isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("403");
        }
        signedRequest();
        assertThatThrownBy(() -> worker.submit(new RefundDispatchRequest("changed", KEY,
                request.expiresAt(), request.proof()))).hasMessageContaining("403");
        jdbc.update("UPDATE WF_REFUND_DISPATCH SET EXPIRES_AT=1");
        worker.recover();
        assertThat(jdbc.queryForObject("SELECT STATUS FROM WF_REFUND_DISPATCH", String.class)).isEqualTo("REVIEW");
        assertThat(ledgerCount()).isZero();
        assertThat(TenantContext.current().department()).isEqualTo("sales");
    }

    @Test
    void dispatchRollsBackAndRecoversAfterTransientFailure() {
        var request = signedRequest();
        var worker = dispatch();
        delegates.failAssess = true;
        assertThatThrownBy(() -> worker.submit(request)).isInstanceOf(RuntimeException.class);
        assertThat(ledgerCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT ATTEMPTS FROM WF_REFUND_DISPATCH", Integer.class)).isOne();
        delegates.failAssess = false;
        jdbc.update("UPDATE WF_REFUND_DISPATCH SET NEXT_ATTEMPT_AT=0");
        dispatch().recover();
        assertThat(ledgerCount()).isOne();
        assertThat(worker.submit(request).deduplicated()).isTrue();
    }

    @Test
    void dispatchCannotCommitApprovalWithoutCompletionMarker() {
        var request = signedRequest();
        var worker = dispatch();
        jdbc.execute("ALTER TABLE WF_REFUND_DISPATCH ADD CONSTRAINT TEST_FAIL_MARKER CHECK (STATUS <> 'COMMITTED')");
        for (int attempt = 1; attempt <= 3; attempt++) {
            jdbc.update("UPDATE WF_REFUND_DISPATCH SET NEXT_ATTEMPT_AT=0");
            assertThatThrownBy(() -> worker.submit(request)).hasMessageContaining("503");
            assertThat(ledgerCount()).isZero();
            assertThat(processCount()).isZero();
            assertThat(engine.getTaskService().createTaskQuery().count()).isZero();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM WF_REFUND_DISPATCH WHERE STATUS='REVIEW' AND ATTEMPTS=3 AND MESSAGE_TEXT IS NULL", Integer.class)).isOne();
        jdbc.execute("ALTER TABLE WF_REFUND_DISPATCH DROP CONSTRAINT TEST_FAIL_MARKER");
        worker.recover();
        assertThatThrownBy(() -> worker.submit(request)).hasMessageContaining("503");
        assertThat(ledgerCount()).isZero();
        assertThat(delegates.assessCalls).hasValue(3);
    }

    @Test
    void dispatchDetectsConflictingSignedPayloadAndTamperedIntent() {
        var request = signedRequest();
        var worker = dispatch();
        worker.accept(request);
        var proof = OutboundWebhookSigner.sign(SECRET, "refund.dispatch.v1", KEY,
                Instant.ofEpochSecond(request.expiresAt()), WorkflowService.sha256("acme", "alice", "sales", "另一笔退款"));
        assertThatThrownBy(() -> worker.submit(new RefundDispatchRequest("另一笔退款", KEY, proof.timestamp(), proof.signature())))
                .hasMessageContaining("409");
        jdbc.update("UPDATE WF_REFUND_DISPATCH SET MESSAGE_TEXT='changed'");
        worker.recover();
        assertThat(jdbc.queryForObject("SELECT STATUS FROM WF_REFUND_DISPATCH", String.class)).isEqualTo("REVIEW");
        assertThat(ledgerCount()).isZero();
    }

    /** Java 发出临时身份，Python 消费一次授权。模拟首个进程只提交意图就退出。 */
    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_PYTHON", matches = ".+")
    void dispatchAcrossAgentScopeHttpAndFlowable() throws Exception {
        String secret = "test-only-internal-jwt-secret-at-least-32-bytes";
        var tokens = new com.lrj.platform.security.InternalToken(secret, java.time.Duration.ofMinutes(3));
        var owner = new TenantContext.Tenant("acme", "alice", Set.of("agent"), "sales");
        var json = new tools.jackson.databind.ObjectMapper();
        var confirmed = new java.util.concurrent.atomic.AtomicReference<WorkflowService.StartResult>();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var problems = new java.util.concurrent.CopyOnWriteArrayList<Throwable>();
        server.createContext("/workflow/refund/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                calls.add(path);
                TenantContext.set(tokens.verify(exchange.getRequestHeaders().getFirst("X-Internal-Token")));
                assertThat(TenantContext.current()).isEqualTo(owner);
                if (path.endsWith("/dispatch")) {
                    dispatch().accept(json.readValue(exchange.getRequestBody(), RefundDispatchRequest.class));
                    // 第二个执行器接管并提交，首次 HTTP 响应丢失。
                    dispatch().recover();
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                var receipt = json.readValue(exchange.getRequestBody(),
                        com.lrj.platform.protocol.workflow.RefundReceiptRequest.class);
                var result = service.refundReceipt(receipt.chatId(), receipt.message(), receipt.dedupeId(), null);
                confirmed.set(result);
                byte[] body = json.writeValueAsBytes(result);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (Throwable problem) {
                problems.add(problem);
            } finally {
                TenantContext.clear();
            }
        });
        server.start();
        try {
            var builder = new ProcessBuilder(System.getenv("AGENTSCOPE_TEST_PYTHON"), "-I", "-B",
                    "src/test/resources/refund_dispatch_probe.py", Integer.toString(server.getAddress().getPort()));
            builder.environment().clear();
            builder.environment().put("TEST_INTERNAL_SECRET", secret);
            builder.environment().put("TEST_INTERNAL_TOKEN", tokens.mint(owner));
            builder.environment().put("TEST_DISPATCH_SECRET", SECRET);
            var process = builder.inheritIO().start();
            try {
                assertThat(process.waitFor(40, TimeUnit.SECONDS)).isTrue();
                assertThat(problems).isEmpty();
                assertThat(calls).containsExactly("/workflow/refund/dispatch", "/workflow/refund/receipt");
                assertThat(process.exitValue()).isZero();
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
            assertThat(ledgerCount()).isOne();
            assertThat(delegates.assessCalls).hasValue(1);
            // 查单确认外部审批已经创建后，通过审批人的拒绝操作撤销待办。不得再发一次退款。
            var approval = confirmed.get();
            assertThat(approval.taskId()).isNotBlank();
            TenantContext.set(new TenantContext.Tenant("other", "bob", Set.of("approve")));
            assertThatThrownBy(() -> service.complete(approval.taskId(), false, "跨租户"))
                    .isInstanceOf(ResponseStatusException.class);
            TenantContext.set(new TenantContext.Tenant("acme", "bob", Set.of("approve")));
            service.complete(approval.taskId(), false, "撤回重复风险申请");
            assertThatThrownBy(() -> service.complete(approval.taskId(), false, "重复撤回"))
                    .isInstanceOf(ResponseStatusException.class);
            TenantContext.set(owner);
            assertThat(service.historyDetail(false, approval.instanceId()).outcome()).isEqualTo("rejected");
            dispatch().recover();
            assertThat(ledgerCount()).isOne();
            assertThat(delegates.assessCalls).hasValue(1);
        } finally {
            TenantContext.clear();
            server.stop(0);
        }
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        if (executor != null) {
            executor.shutdownNow();
        }
        if (engine != null) {
            engine.close();
        }
    }

    @Test
    void rateLimitedModelRoutesToHumanAndReplayDoesNotReassess() {
        var rest = new org.springframework.web.client.RestTemplate();
        var model = org.springframework.test.web.client.MockRestServiceServer.createServer(rest);
        model.expect(org.springframework.test.web.client.match.MockRestRequestMatchers
                        .requestTo("/conversation/workflow/ticket"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators
                        .withStatus(HttpStatus.TOO_MANY_REQUESTS));
        var properties = new WorkflowProperties();
        properties.setLlmMaxAttempts(3);
        delegates.live = new ServiceTaskDelegates(new HttpWorkflowAiClient(rest), mock(WorkflowReplyStore.class),
                mock(AuditLogger.class), properties);
        var original = start("acme", "alice", "default", "退款订单 101", "agent-refund-101");
        var replay = start("acme", "alice", "default", "退款订单 101", "agent-refund-101");
        model.verify();
        assertThat(original.status()).isEqualTo("WAITING_APPROVAL");
        assertThat(original.priority()).isEqualTo("HIGH");
        assertThat(replay.instanceId()).isEqualTo(original.instanceId());
        assertThat(replay.deduplicated()).isTrue();
        assertThat(delegates.assessCalls).hasValue(1);
        assertThat(engine.getTaskService().createTaskQuery().count()).isOne();
        assertThat(ledgerCount()).isOne();
    }

    @Test
    void concurrentSameRequestCreatesExactlyOneProcess() throws Exception {
        delegates.blockFirstAssess();

        Future<WorkflowService.StartResult> first = executor.submit(
                () -> start("acme", "alice", "chat-1", "退款订单 101", "refund-101"));
        assertThat(delegates.awaitFirstAssess()).isTrue();

        Future<WorkflowService.StartResult> second = executor.submit(
                () -> start("acme", "alice", "chat-1", "退款订单 101", "refund-101"));
        assertThat(store.awaitTwoClaimAttempts()).isTrue();
        assertThat(second.isDone()).isFalse();

        delegates.releaseFirstAssess();
        WorkflowService.StartResult firstResult = get(first);
        WorkflowService.StartResult secondResult = get(second);

        assertThat(firstResult.instanceId()).isEqualTo(secondResult.instanceId());
        assertThat(Set.of(firstResult.deduplicated(), secondResult.deduplicated()))
                .containsExactlyInAnyOrder(false, true);
        assertThat(processCount()).isOne();
        assertThat(ledgerCount()).isOne();
    }

    @Test
    void sameKeyWithChangedArgumentsReturnsConflictWithoutSecondProcess() {
        start("acme", "alice", "chat-1", "退款订单 101", "refund-101");

        assertThatThrownBy(() -> start("acme", "alice", "chat-1", "篡改后的退款请求", "refund-101"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(processCount()).isOne();
        assertThat(ledgerCount()).isOne();
    }

    @Test
    void sameKeyIsIndependentAcrossTenants() {
        WorkflowService.StartResult tenantA = start(
                "tenant-a", "alice", "chat-1", "退款订单 101", "refund-101");
        WorkflowService.StartResult tenantB = start(
                "tenant-b", "bob", "chat-1", "退款订单 101", "refund-101");

        assertThat(tenantA.instanceId()).isNotEqualTo(tenantB.instanceId());
        assertThat(processCount()).isEqualTo(2);
        assertThat(ledgerCount()).isEqualTo(2);
    }

    @Test
    void workflowFailureRollsBackClaimAndAllowsRetry() {
        delegates.failAssess = true;
        assertThatThrownBy(() -> start("acme", "alice", "chat-1", "退款订单 101", "refund-101"))
                .isInstanceOf(RuntimeException.class);
        assertThat(processCount()).isZero();
        assertThat(ledgerCount()).isZero();

        delegates.failAssess = false;
        WorkflowService.StartResult retried = start(
                "acme", "alice", "chat-1", "退款订单 101", "refund-101");
        assertThat(retried.deduplicated()).isFalse();
        assertThat(processCount()).isOne();
        assertThat(ledgerCount()).isOne();
    }

    @Test
    void purgeRetainsDeletedLedgerAndPreventsOldRequestFromRecreatingWorkflow() {
        WorkflowService.StartResult original = start(
                "acme", "alice", "chat-1", "退款订单 101", "refund-101");

        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("approve")));
        try {
            assertThat(service.purge("chat-1")).isOne();
        } finally {
            TenantContext.clear();
        }
        assertThat(processCount()).isZero();
        assertThat(ledgerCount()).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT DELETED FROM WF_IDEMPOTENCY WHERE INSTANCE_ID = ?",
                Integer.class, original.instanceId())).isOne();

        // 保留幂等墓碑，避免迟到重试重新触发已清理工作流的业务副作用。
        assertThatThrownBy(() -> start("acme", "alice", "chat-1", "退款订单 101", "refund-101"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(processCount()).isZero();

        WorkflowService.StartResult recreated = start(
                "acme", "alice", "chat-1", "退款订单 101", "refund-101-new");
        assertThat(recreated.instanceId()).isNotEqualTo(original.instanceId());
        assertThat(recreated.deduplicated()).isFalse();
        assertThat(processCount()).isOne();
        assertThat(ledgerCount()).isEqualTo(2);
    }

    @Test
    void firstRequestAfterUpgradeAdoptsLegacyBusinessKey() {
        String legacyId = createLegacyInstance("退款订单 101");

        WorkflowService.StartResult adopted = start(
                "acme", "alice", "chat-1", "退款订单 101", "refund-101");

        assertThat(adopted.instanceId()).isEqualTo(legacyId);
        assertThat(adopted.deduplicated()).isTrue();
        assertThat(processCount()).isOne();
        assertThat(ledgerCount()).isOne();
    }

    @Test
    void firstRequestAfterUpgradeRejectsChangedLegacyArguments() {
        createLegacyInstance("原始退款请求");

        assertThatThrownBy(() -> start(
                "acme", "alice", "chat-1", "篡改后的退款请求", "refund-101"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(processCount()).isOne();
        assertThat(ledgerCount()).isZero();
    }

    @Test
    void lostStartResponseCanReadReceiptWithoutAnotherCreation() {
        var original = start("acme", "alice", "chat-1", "退款订单 101", "refund-101");
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("chat")));
        try {
            var receipt = service.refundReceipt("chat-1", "退款订单 101", "refund-101", null);
            assertThat(receipt.instanceId()).isEqualTo(original.instanceId());
            assertThat(receipt.deduplicated()).isTrue();
            assertThat(engine.getHistoryService().createHistoricProcessInstanceQuery().count()).isEqualTo(1);
            TenantContext.set(new TenantContext.Tenant("acme", "bob", Set.of("chat")));
            assertThatThrownBy(() -> service.refundReceipt("chat-1", "退款订单 101", "refund-101", null))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                    .hasMessageContaining("409");
            TenantContext.set(new TenantContext.Tenant("other", "alice", Set.of("chat")));
            assertThatThrownBy(() -> service.refundReceipt("chat-1", "退款订单 101", "refund-101", null))
                    .hasMessageContaining("404");
        } finally { TenantContext.clear(); }
    }

    @Test
    void personalHistorySeparatesApplicantReviewerAndTenantAcrossPages() {
        var first = start("acme", "alice", "chat-1", "退款订单 101", "refund-101");
        start("acme", "alice", "chat-2", "退款订单 102", "refund-102");
        String id = first.instanceId();
        try {
            TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("chat")));
            assertThat(service.history(false, 0, 1)).hasSize(1)
                    .doesNotContainAnyElementsOf(service.history(false, 1, 1));
            assertThat(service.historyDetail(false, id).finished()).isNull();
            assertThatThrownBy(() -> service.history(false, 0, 31)).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> service.historyDetail(false, "..")).isInstanceOf(ResponseStatusException.class);
            TenantContext.set(new TenantContext.Tenant("acme", "bob", Set.of("approve")));
            assertHidden(false, id);
            assertHidden(true, id);
            service.complete(first.taskId(), false, "待补充凭证");
            var receipt = service.historyDetail(true, id);
            assertThat(receipt.outcome()).isEqualTo("rejected");
            assertThat(receipt.comment()).isEqualTo("待补充凭证");
            TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("approve")));
            assertThat(service.historyDetail(false, id)).isEqualTo(receipt);
            assertHidden(true, id);
            TenantContext.set(new TenantContext.Tenant("other", "alice", Set.of("approve")));
            assertHidden(false, id);
            TenantContext.set(new TenantContext.Tenant("other", "bob", Set.of("approve")));
            assertHidden(true, id);
        } finally {
            TenantContext.clear();
        }
    }

    private void assertHidden(boolean handled, String id) {
        assertThatThrownBy(() -> service.historyDetail(handled, id))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    private WorkflowService.StartResult start(String tenantId,
                                               String userId,
                                               String chatId,
                                               String message,
                                               String dedupeId) {
        TenantContext.set(new TenantContext.Tenant(tenantId, userId, Set.of("chat")));
        try {
            return service.start(chatId, message, dedupeId, null);
        } finally {
            TenantContext.clear();
        }
    }

    private String createLegacyInstance(String message) {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("chat")));
        try {
            String businessKey = WorkflowService.buildBusinessKey("acme", "chat-1", "refund-101");
            Map<String, Object> variables = new HashMap<>();
            variables.put("tenantId", "acme");
            variables.put("userId", "alice");
            variables.put("chatId", "chat-1");
            variables.put("message", message);
            variables.put("terminalOutcome", "auto");
            return engine.getRuntimeService()
                    .startProcessInstanceByKey("refundApproval", businessKey, variables)
                    .getId();
        } finally {
            TenantContext.clear();
        }
    }

    private WorkflowService.StartResult get(Future<WorkflowService.StartResult> future) throws Exception {
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (ExecutionException error) {
            if (error.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw error;
        }
    }

    private long processCount() {
        return engine.getHistoryService().createHistoricProcessInstanceQuery()
                .processDefinitionKey("refundApproval").count();
    }

    private int ledgerCount() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM WF_IDEMPOTENCY", Integer.class);
        return count == null ? 0 : count;
    }

    public static final class ControllableDelegates {
        private ServiceTaskDelegates live;
        private final AtomicInteger assessCalls = new AtomicInteger();
        private volatile CountDownLatch firstAssessEntered = new CountDownLatch(0);
        private volatile CountDownLatch releaseFirstAssess = new CountDownLatch(0);
        volatile boolean failAssess;

        void blockFirstAssess() {
            firstAssessEntered = new CountDownLatch(1);
            releaseFirstAssess = new CountDownLatch(1);
        }

        boolean awaitFirstAssess() throws InterruptedException {
            return firstAssessEntered.await(5, TimeUnit.SECONDS);
        }

        void releaseFirstAssess() {
            releaseFirstAssess.countDown();
        }

        public void assess(DelegateExecution execution) {
            int call = assessCalls.incrementAndGet();
            if (live != null) {
                live.assess(execution);
                return;
            }
            if (failAssess) {
                throw new IllegalStateException("simulated assess failure");
            }
            if (call == 1 && firstAssessEntered.getCount() > 0) {
                firstAssessEntered.countDown();
                try {
                    if (!releaseFirstAssess.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test release timed out");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("test interrupted", interrupted);
                }
            }
            execution.setVariable("priority", "HIGH");
            execution.setVariable("category", "refund");
            execution.setVariable("summary", "refund request");
        }

        public void resolve(DelegateExecution execution) { }

        public void reject(DelegateExecution execution) { }
    }

    private static final class CountingStore implements WorkflowIdempotencyStore {
        private final WorkflowIdempotencyStore delegate;
        private final CountDownLatch claimAttempts = new CountDownLatch(2);

        private CountingStore(WorkflowIdempotencyStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public Claim claim(String tenantId,
                           String operation,
                           String keyHash,
                           String requestHash,
                           String businessKey) {
            claimAttempts.countDown();
            return delegate.claim(tenantId, operation, keyHash, requestHash, businessKey);
        }

        @Override
        public void attachInstance(String tenantId,
                                   String operation,
                                   String keyHash,
                                   String requestHash,
                                   String instanceId) {
            delegate.attachInstance(tenantId, operation, keyHash, requestHash, instanceId);
        }

        @Override
        public java.util.Optional<String> findCommitted(String tenant, String operation, String keyHash, String requestHash) {
            return delegate.findCommitted(tenant, operation, keyHash, requestHash);
        }

        @Override
        public void deleteByInstance(String instanceId) {
            delegate.deleteByInstance(instanceId);
        }

        boolean awaitTwoClaimAttempts() throws InterruptedException {
            return claimAttempts.await(5, TimeUnit.SECONDS);
        }
    }
}
