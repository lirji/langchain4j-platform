"""通过子进程管道向 Java 中央检查点提交真实 AgentScope DAG 状态，模型调用全部替身化。"""
import asyncio
import os
import sys

from agentscope_platform.application.dag import AgentDagApplicationService, DagReviewPolicy
from agentscope_platform.application.dag_recovery import DagRecovery, recovery_scope, fingerprint
from agentscope_platform.application.planning import AgentDagPlanningService
from agentscope_platform.domain.agent import AgentExecution, RunContext, TenantIdentity
from agentscope_platform.domain.dag import AgentDagCritique, AgentPlanRunRequest, DagPlan, DagPlanTask
from agentscope_platform.domain.dag_checkpoint import DagCheckpoint, DagCheckpointRequest

epoch = int(sys.argv[1])
phase = sys.argv[2]


class CentralStore:
    async def read(self):
        return await self.save(None, None)

    async def save(self, revision, state):
        request = DagCheckpointRequest(lease_epoch=epoch, expected_revision=revision, state=state)
        print(request.model_dump_json(by_alias=True), flush=True)
        result = input()
        if phase == "cancel" and result == "409":
            raise SystemExit(74)
        return DagCheckpoint.model_validate_json(result)


class Scenario:
    def __init__(self):
        self.nodes = 0
        self.reviews = 0

    async def plan(self, *args):
        assert phase == "first", "重复规划"
        return DagPlan(tasks=[DagPlanTask(id="one", description="first")])

    async def critique(self, *args):
        self.reviews += 1
        return AgentDagCritique(correctness=0, completeness=0, clarity=0, mainIssue="improve")

    async def revise(self, *args):
        assert phase == "first", "重复修订"
        return DagPlan(tasks=[DagPlanTask(id="two", description="second")])

    async def run(self, goal, ctx):
        self.nodes += 1
        if phase == "first" and self.nodes == 2:
            # 不运行 finally，模拟重规划后的节点已领取、结果未提交时进程退出。
            os._exit(73)
        if phase == "resume":
            assert "second" in goal
        return AgentExecution("answer", "DONE")

    async def generate(self, *args, **kwargs):
        return "summary"


async def main():
    scenario = Scenario()
    app = AgentDagPlanningService(scenario, AgentDagApplicationService(
        scenario, optimized=True, synthesizer=scenario, reviewer=scenario,
        review_policy=DagReviewPolicy(enabled=True, max_replans=1)))
    ctx = RunContext(identity=TenantIdentity(tenant_id="acme", user_id="alice",
                                            scopes=frozenset({"agent"}), department="rd"),
                     internal_token="fixture-only", trace_id="trace")
    recovery = await DagRecovery.open(CentralStore(), fingerprint("test"), 60)
    async with recovery_scope(recovery):
        result = await app.plan_and_run(AgentPlanRunRequest(goal="readonly"), ctx)
    assert phase == "resume" and len(result.attempts) == 2
    assert scenario.nodes == scenario.reviews == 1


asyncio.run(main())
