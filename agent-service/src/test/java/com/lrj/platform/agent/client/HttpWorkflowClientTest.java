package com.lrj.platform.agent.client;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * HttpWorkflowClientTest：验证 {@link HttpWorkflowClient} 对 workflow-service 的 REST 调用——发起退款
 * 审批、查询实例状态、列出待办任务，覆盖传输失败/未找到的 error，以及 403 翻译成中文审批权限提示。
 */
class HttpWorkflowClientTest {

    @Test
    void startRefund_postsMessageAndParsesWaitingReply() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        server.expect(requestTo("/workflow/refund/start"))
                .andExpect(method(POST))
                .andExpect(jsonPath("$.message").value("退订单 O123 的 5000 元"))
                .andRespond(withSuccess(
                        "{\"instanceId\":\"pi-1\",\"status\":\"WAITING_APPROVAL\",\"reply\":null,"
                                + "\"taskId\":\"task-9\",\"priority\":\"HIGH\",\"deduplicated\":false}",
                        APPLICATION_JSON));

        WorkflowClient.StartOutcome outcome = new HttpWorkflowClient(restTemplate)
                .startRefund("退订单 O123 的 5000 元");

        server.verify();
        assertThat(outcome.error()).isNull();
        assertThat(outcome.reply().instanceId()).isEqualTo("pi-1");
        assertThat(outcome.reply().status()).isEqualTo("WAITING_APPROVAL");
        assertThat(outcome.reply().taskId()).isEqualTo("task-9");
    }

    @Test
    void startRefund_transportFailureReturnsError() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        server.expect(requestTo("/workflow/refund/start")).andRespond(withServerError());
        server.expect(requestTo("/workflow/refund/receipt")).andRespond(withStatus(HttpStatus.NOT_FOUND));

        WorkflowClient.StartOutcome outcome = new HttpWorkflowClient(restTemplate).startRefund("退款");

        assertThat(outcome.reply()).isNull();
        assertThat(outcome.error()).isEqualTo(WorkflowClient.UNKNOWN_START);
        server.verify();
    }

    @Test
    void lostStartResponseOnlyReadsReceiptForTheSameKeyAndPayload() {
        var rest = new RestTemplate();
        var server = MockRestServiceServer.createServer(rest);
        var body = new java.util.concurrent.atomic.AtomicReference<String>();
        server.expect(requestTo("/workflow/refund/start"))
                .andExpect(jsonPath("$.dedupeId").isNotEmpty())
                .andExpect(request -> body.set(((org.springframework.mock.http.client.MockClientHttpRequest) request)
                        .getBodyAsString()))
                .andRespond(withServerError());
        server.expect(requestTo("/workflow/refund/receipt"))
                .andExpect(request -> assertThat(((org.springframework.mock.http.client.MockClientHttpRequest) request)
                        .getBodyAsString()).isEqualTo(body.get()))
                .andRespond(withSuccess("""
                        {"instanceId":"existing","status":"WAITING_APPROVAL","deduplicated":true}
                        """, APPLICATION_JSON));
        var outcome = new HttpWorkflowClient(rest).startRefund("退款");
        server.verify();
        assertThat(outcome.reply().instanceId()).isEqualTo("existing");
        assertThat(outcome.reply().deduplicated()).isTrue();
    }

    @Test
    void rejectedWriteIsNotRetriedAndDoesNotExposeResponseBody() {
        var rest = new RestTemplate();
        var server = MockRestServiceServer.createServer(rest);
        server.expect(requestTo("/workflow/refund/start"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN).body("private detail"));
        var result = new HttpWorkflowClient(rest).startRefund("退款");
        assertThat(result.error()).contains("403").doesNotContain("private detail");
        server.verify();
    }

    @Test
    void instance_getsAndParsesStatus() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        server.expect(requestTo("/workflow/instances/pi-1"))
                .andExpect(method(GET))
                .andRespond(withSuccess(
                        "{\"instanceId\":\"pi-1\",\"status\":\"COMPLETED\",\"reply\":\"已退款\"}", APPLICATION_JSON));

        WorkflowClient.InstanceOutcome outcome = new HttpWorkflowClient(restTemplate).instance("pi-1");

        server.verify();
        assertThat(outcome.error()).isNull();
        assertThat(outcome.reply().status()).isEqualTo("COMPLETED");
        assertThat(outcome.reply().reply()).isEqualTo("已退款");
    }

    @Test
    void instance_notFoundReturnsError() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        server.expect(requestTo("/workflow/instances/missing")).andRespond(withStatus(HttpStatus.NOT_FOUND));

        WorkflowClient.InstanceOutcome outcome = new HttpWorkflowClient(restTemplate).instance("missing");

        assertThat(outcome.reply()).isNull();
        assertThat(outcome.error()).contains("not found");
    }

    @Test
    void tasks_getsAndParsesList() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        server.expect(requestTo("/workflow/tasks"))
                .andExpect(method(GET))
                .andRespond(withSuccess(
                        "[{\"taskId\":\"task-9\",\"name\":\"审批退款\",\"instanceId\":\"pi-1\","
                                + "\"priority\":\"HIGH\",\"summary\":\"退5000\",\"assignee\":null}]",
                        APPLICATION_JSON));

        WorkflowClient.TasksOutcome outcome = new HttpWorkflowClient(restTemplate).tasks();

        server.verify();
        assertThat(outcome.error()).isNull();
        assertThat(outcome.tasks()).hasSize(1);
        assertThat(outcome.tasks().get(0).taskId()).isEqualTo("task-9");
    }

    @Test
    void tasks_forbiddenTranslatesToChinesePermissionNotice() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        server.expect(requestTo("/workflow/tasks")).andRespond(withStatus(HttpStatus.FORBIDDEN));

        WorkflowClient.TasksOutcome outcome = new HttpWorkflowClient(restTemplate).tasks();

        assertThat(outcome.tasks()).isEmpty();
        assertThat(outcome.error()).contains("审批权限");
    }
}
