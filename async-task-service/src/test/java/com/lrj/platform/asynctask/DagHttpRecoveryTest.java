package com.lrj.platform.asynctask;

import com.lrj.platform.protocol.asynctask.AsyncTask;
import com.lrj.platform.protocol.asynctask.AsyncTaskStatus;
import com.lrj.platform.security.InternalToken;
import com.lrj.platform.security.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** 两个独立 AgentScope 进程通过实际 HTTP 领取和恢复任务，取消请求必须使用任务所有者身份。 */
@EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_PYTHON", matches = ".+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "management.server.port=-1", "spring.cloud.config.enabled=false",
        "spring.flyway.enabled=false", "app.async-task.store=jdbc", "app.async-task.dispatch.enabled=true",
        "app.async-task.webhook.enabled=false", "app.async-task.cleanup-initial-delay-ms=600000",
        "app.async-task.datasource.driver-class-name=org.h2.Driver",
        "app.async-task.datasource.username=sa", "app.async-task.datasource.password=",
        "platform.security.authentication-required=true",
        "platform.security.jwt-secret=test-only-internal-secret-with-at-least-32-bytes",
        "platform.security.async-worker.secret=test-async-worker-secret-with-at-least-32-bytes"
})
class DagHttpRecoveryTest {
    private static final TenantContext.Tenant OWNER = new TenantContext.Tenant("acme", "alice", Set.of("agent"));
    @LocalServerPort int port;
    @Autowired ReadOnlyTaskDispatch dispatch;
    @Autowired DataSource dataSource;
    @Autowired InternalToken tokens;
    @Autowired AsyncTaskStore tasks;

    @DynamicPropertySource
    static void isolatedDatabase(DynamicPropertyRegistry registry) {
        String url = AsyncTaskTestDatabase.migrated("http_" + UUID.randomUUID()).getUrl();
        registry.add("app.async-task.datasource.url", () -> url);
    }

    @Test
    void resumesAfterExitAndFencesCancelledWrites() throws Exception {
        for (String phase : new String[]{"resume", "cancel"}) {
            String id = UUID.randomUUID().toString();
            var now = Instant.now();
            dispatch.create(new AsyncTask(id, "acme", "alice", "agent.readonly.dag.v2", AsyncTaskStatus.PENDING,
                    Map.of("goal", "readonly"), null, null, null, now, now, null), OWNER, "trace");
            runWorker(id, "first", 73);
            assertThat(new JdbcTemplate(dataSource).update(
                    "UPDATE ASYNC_TASK SET LEASE_EXPIRES_AT=1 WHERE TASK_ID=?", id)).isOne();
            runWorker(id, phase, phase.equals("cancel") ? 74 : 0);
            var finished = tasks.get(id).orElseThrow();
            assertThat(finished.leaseEpoch()).isEqualTo(2);
            if (phase.equals("resume")) {
                assertThat(finished.status()).isEqualTo(AsyncTaskStatus.SUCCEEDED);
                assertThat(finished.result()).isEqualTo(Map.of("attempts", 2));
            } else {
                assertThat(finished.status()).isEqualTo(AsyncTaskStatus.CANCELLED);
                assertThat(finished.result()).isNull();
            }
        }
    }

    private int cancel(String id, TenantContext.Tenant caller) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/async/tasks/" + id))
                .timeout(Duration.ofSeconds(5)).header("X-Internal-Token", tokens.mint(caller)).DELETE().build();
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    private void runWorker(String id, String phase, int expectedExit) throws Exception {
        var builder = new ProcessBuilder(System.getenv("AGENTSCOPE_TEST_PYTHON"), "-I", "-B",
                "src/test/resources/dag_recovery_worker.py", phase.equals("first") ? "1" : "2",
                phase, Integer.toString(port));
        builder.environment().clear();
        var process = builder.redirectError(ProcessBuilder.Redirect.INHERIT).start();
        process.onExit().orTimeout(40, TimeUnit.SECONDS).exceptionally(error -> process.destroyForcibly());
        try (var input = process.inputReader(); var output = process.outputWriter()) {
            if (phase.equals("cancel")) {
                assertThat(input.readLine()).isEqualTo("ready");
                assertThat(cancel(id, new TenantContext.Tenant("other", "alice", Set.of("agent")))).isEqualTo(404);
                assertThat(cancel(id, new TenantContext.Tenant("acme", "bob", Set.of("agent")))).isEqualTo(404);
                assertThat(cancel(id, OWNER)).isEqualTo(200);
                output.write("cancelled");
                output.newLine();
                output.flush();
            }
            assertThat(process.waitFor()).isEqualTo(expectedExit);
        } finally {
            process.destroyForcibly();
        }
    }
}
