package com.lrj.platform.agent;

import com.lrj.platform.agent.actions.RefundStartAction;
import com.lrj.platform.agent.client.HttpWorkflowClient;
import com.lrj.platform.agent.dag.AgentDagPlan;
import com.lrj.platform.agent.dag.AgentDagProperties;
import com.lrj.platform.agent.dag.AgentDagService;
import com.lrj.platform.agent.process.ProcessController;
import com.lrj.platform.agent.process.ProcessService;
import com.lrj.platform.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 从 MVC 入口经过真实工具和 HTTP 客户端，验证丢响应重跑与 DAG 并行节点使用相同业务键。 */
class RefundRecoveryTest {
    private static final String KEY = "refund-request-42";
    private static final String BODY = "{\"goal\":\"refund\"}";
    private static final String REPLY = """
            {"instanceId":"existing","status":"WAITING_APPROVAL","deduplicated":true}
            """;

    @AfterEach
    void clear() { TenantContext.clear(); }

    private DeepAgentService agent(RestTemplate http) {
        var props = new AgentProperties();
        props.setMaxSteps(1);
        return new DeepAgentService((goal, actions, scratch, history) -> {
            assertThat(goal).doesNotContain(KEY);
            return new AgentDecision("", "refund_start", "refund", "", "");
        }, List.of(new RefundStartAction(new HttpWorkflowClient(http))), props);
    }

    @Test
    void unconfirmedRequestReusesKeyAfterAgentRestart() throws Exception {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("agent")));
        var http = new RestTemplate();
        var workflow = MockRestServiceServer.createServer(http);
        assertThat(new HttpWorkflowClient(http).startRefund("refund", " ").error()).isNotNull();
        String id = RefundOperation.fromHeader(KEY).dedupeId();
        assertThat(id).doesNotContain(KEY).isNotEqualTo(RefundOperation.fromHeader("other").dedupeId());
        workflow.expect(requestTo("/workflow/refund/start")).andExpect(jsonPath("$.dedupeId").value(id))
                .andRespond(withServerError());
        workflow.expect(requestTo("/workflow/refund/receipt")).andExpect(jsonPath("$.dedupeId").value(id))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));
        workflow.expect(requestTo("/workflow/refund/start")).andExpect(jsonPath("$.dedupeId").value(id))
                .andRespond(withSuccess(REPLY, MediaType.APPLICATION_JSON));
        for (String expected : List.of("尚未确认", "existing")) {
            var mvc = MockMvcBuilders.standaloneSetup(new AgentController(agent(http))).build();
            var response = mvc.perform(post("/agent/run").header("Idempotency-Key", KEY)
                    .contentType(MediaType.APPLICATION_JSON).content(BODY)).andExpect(status().isOk()).andReturn();
            assertThat(response.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                    .contains(expected).doesNotContain(KEY);
        }
        workflow.verify();
    }

    @Test
    void processWorkersAndSynthesisShareTheKeyAndRejectMalformedHeaders() throws Exception {
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("agent")));
        var http = new RestTemplate();
        var workflow = MockRestServiceServer.createServer(http);
        workflow.expect(org.springframework.test.web.client.ExpectedCount.times(3), requestTo("/workflow/refund/start"))
                .andExpect(jsonPath("$.dedupeId").value(RefundOperation.fromHeader(KEY).dedupeId()))
                .andRespond(withSuccess(REPLY, MediaType.APPLICATION_JSON));
        try (var pool = Executors.newFixedThreadPool(2)) {
            var dag = new AgentDagService(agent(http), pool, new AgentDagProperties(), null, null, null, new ObjectMapper());
            var process = new ProcessService(goal -> new AgentDagPlan(List.of(
                    new AgentDagPlan.Task("a", "first", List.of()), new AgentDagPlan.Task("b", "second", List.of()))), dag);
            var mvc = MockMvcBuilders.standaloneSetup(new ProcessController(process, null)).build();
            mvc.perform(post("/agent/process/run/async").header("Idempotency-Key", "bad key")
                    .contentType(MediaType.APPLICATION_JSON).content(BODY)).andExpect(status().isBadRequest());
            mvc.perform(post("/agent/process/run").header("Idempotency-Key", "bad key")
                    .contentType(MediaType.APPLICATION_JSON).content(BODY)).andExpect(status().isBadRequest());
            mvc.perform(post("/agent/process/run").header("Idempotency-Key", KEY)
                    .contentType(MediaType.APPLICATION_JSON).content(BODY)).andExpect(status().isOk());
            workflow.verify();
        }
    }
}
