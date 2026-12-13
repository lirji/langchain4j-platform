package com.lrj.platform.agent;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DeepAgentServiceTest：验证 {@link DeepAgentService} 的 ReAct 循环——直接 finish、执行动作并把观察
 * 喂回轨迹、重复动作触发 LOOP 停止，以及 delegate 子 Agent 的深度上限。
 */
class DeepAgentServiceTest {

    @Test
    void finishesWhenBrainChoosesFinish() {
        DeepAgentService service = new DeepAgentService(
                new ScriptedBrain(finish("done")),
                List.of(new EchoAction()),
                props());

        DeepAgentService.Run run = service.run("goal");

        assertThat(run.stopReason()).isEqualTo("DONE");
        assertThat(run.finalAnswer()).isEqualTo("done");
        assertThat(run.steps()).isEmpty();
    }

    @Test
    void executesActionAndFeedsObservationIntoTrace() {
        DeepAgentService service = new DeepAgentService(
                new ScriptedBrain(act("echo", "hello", "noted"), finish("answer")),
                List.of(new EchoAction()),
                props());

        DeepAgentService.Run run = service.run("goal");

        assertThat(run.stopReason()).isEqualTo("DONE");
        assertThat(run.steps()).hasSize(1);
        assertThat(run.steps().getFirst().observation()).isEqualTo("echo:hello");
    }

    @Test
    void stopsRepeatedActionsAsLoop() {
        AgentProperties props = props();
        props.setMaxRepeats(2);
        DeepAgentService service = new DeepAgentService(
                new ScriptedBrain(act("echo", "same", ""), act("echo", "same", "")),
                List.of(new EchoAction()),
                props);

        DeepAgentService.Run run = service.run("goal");

        assertThat(run.stopReason()).isEqualTo("LOOP");
        assertThat(run.steps().getLast().observation()).contains("stopped: action repeated");
    }

    @Test
    void delegateRunsSubAgentUntilDepthCap() {
        AgentProperties props = props();
        props.setMaxDepth(1);
        DeepAgentService service = new DeepAgentService(
                new ScriptedBrain(
                        act("delegate", "sub goal", ""),
                        act("delegate", "too deep", ""),
                        finish("top done")),
                List.of(new EchoAction()),
                props);

        DeepAgentService.Run run = service.run("goal");

        assertThat(run.steps()).hasSize(1);
        assertThat(run.steps().getFirst().observation()).contains("[sub-agent");
    }

    @Test
    void repeatedRefundInTheSameRunDoesNotResubmitAnUnknownWrite() {
        var workflow = org.mockito.Mockito.mock(com.lrj.platform.agent.client.WorkflowClient.class);
        org.mockito.Mockito.when(workflow.startRefund("refund")).thenReturn(
                new com.lrj.platform.agent.client.WorkflowClient.StartOutcome(null,
                        com.lrj.platform.agent.client.WorkflowClient.UNKNOWN_START));
        var action = new com.lrj.platform.agent.actions.RefundStartAction(workflow);
        var service = new DeepAgentService(new ScriptedBrain(
                act("refund_start", "refund", ""), act("REFUND_START", " refund ", ""), finish("check"),
                act("refund_start", "refund", ""), finish("check")), List.of(action), props());
        var first = service.run("goal");
        assertThat(first.steps()).hasSize(2).allSatisfy(step -> assertThat(step.observation()).contains("尚未确认"));
        org.mockito.Mockito.verify(workflow).startRefund("refund");
        service.run("independent goal");
        org.mockito.Mockito.verify(workflow, org.mockito.Mockito.times(2)).startRefund("refund");
    }

    @Test
    void lateModelDecisionCannotInvokeToolOrRetry() {
        var props = props();
        props.setMaxWallClockMs(10);
        var now = new java.util.concurrent.atomic.AtomicLong();
        var tool = org.mockito.Mockito.spy(new EchoAction());
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        AgentBrain brain = (goal, actions, notes, history) -> {
            calls.incrementAndGet();
            now.addAndGet(11);
            if (goal.equals("retry")) throw new IllegalStateException("transient");
            return act("echo", "late", "");
        };
        var service = new DeepAgentService(brain, List.of(tool), props, null, now::get, text -> 1);
        assertThat(service.run("late").stopReason()).isEqualTo("TIMEOUT");
        assertThat(service.run("retry").stopReason()).isEqualTo("TIMEOUT");
        assertThat(calls.get()).isEqualTo(2);
        org.mockito.Mockito.verify(tool, org.mockito.Mockito.never()).run("late");
    }

    @Test
    void failedAttemptsAndDelegationShareOneTokenBudget() {
        var props = props();
        props.setMaxTokens(7);
        for (String mode : List.of("delegate", "retry")) {
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            AgentBrain brain = (goal, actions, notes, history) -> {
                calls.incrementAndGet();
                if (mode.equals("retry")) throw new IllegalStateException("transient");
                return act("delegate", "child", "");
            };
            var service = new DeepAgentService(brain, List.of(), props, null, () -> 0L, text -> 1);
            assertThat(service.run("goal").stopReason()).isEqualTo("BUDGET");
            assertThat(calls.get()).isOne();
        }
    }

    @Test
    void ledgerRejectionIsNeverRetriedOrConvertedToAgentOutput() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        AgentBrain brain = (goal, actions, notes, history) -> {
            calls.incrementAndGet();
            throw new com.lrj.platform.metering.budget.BudgetLedger.Exceeded();
        };
        var service = new DeepAgentService(brain, List.of(), props());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.run("goal"))
                .isInstanceOf(com.lrj.platform.metering.budget.BudgetLedger.Exceeded.class);
        assertThat(calls.get()).isOne();
    }

    private static AgentDecision act(String action, String input, String note) {
        return new AgentDecision("thought", action, input, note, "");
    }

    private static AgentDecision finish(String answer) {
        return new AgentDecision("done", "finish", "", "", answer);
    }

    private static AgentProperties props() {
        AgentProperties props = new AgentProperties();
        props.setMaxSteps(5);
        props.setMaxRepeats(3);
        props.setLoopWindow(6);
        return props;
    }

    private static class ScriptedBrain implements AgentBrain {
        private final Deque<AgentDecision> script = new ArrayDeque<>();

        ScriptedBrain(AgentDecision... decisions) {
            script.addAll(List.of(decisions));
        }

        @Override
        public AgentDecision decide(String goal, String actions, String scratchpad, String history) {
            AgentDecision decision = script.poll();
            return decision == null ? finish("fallback") : decision;
        }
    }

    private static class EchoAction implements AgentAction {
        @Override
        public String name() {
            return "echo";
        }

        @Override
        public String description() {
            return "echo input";
        }

        @Override
        public String run(String input) {
            return "echo:" + input;
        }
    }
}
