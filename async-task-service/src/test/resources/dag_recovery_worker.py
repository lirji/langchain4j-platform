"""通过 HTTP 或子进程管道向 Java 中央检查点提交真实 AgentScope DAG 状态，模型调用全部替身化。"""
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


async def execute(store, ctx):
    scenario = Scenario()
    app = AgentDagPlanningService(scenario, AgentDagApplicationService(
        scenario, optimized=True, synthesizer=scenario, reviewer=scenario,
        review_policy=DagReviewPolicy(enabled=True, max_replans=1)))
    recovery = await DagRecovery.open(store, fingerprint("test"), 60)
    async with recovery_scope(recovery):
        result = await app.plan_and_run(AgentPlanRunRequest(goal="readonly"), ctx)
    assert phase == "resume" and len(result.attempts) == 2
    assert scenario.nodes == scenario.reviews == 1


async def main():
    ctx = RunContext(identity=TenantIdentity(tenant_id="acme", user_id="alice",
                                            scopes=frozenset({"agent"}), department="rd"),
                     internal_token="fixture-only", trace_id="trace")
    if len(sys.argv) == 3:
        return await execute(CentralStore(), ctx)

    import httpx
    from agentscope_platform.core.config import Settings
    from agentscope_platform.domain.async_task import AsyncTaskStatus
    from agentscope_platform.infrastructure.http.async_task_client import (
        AsyncTaskGatewayError, HttpAsyncTaskClient,
    )

    settings = Settings(_env_file=None, async_task_enabled=True, async_task_role="worker",
                        async_task_dag_recovery_enabled=True, agent_dag_optimization_enabled=True,
                        async_task_worker_id="agentscope-platform",
                        async_task_worker_jwt_secret="test-async-worker-secret-with-at-least-32-bytes",
                        async_task_base_url=f"http://127.0.0.1:{int(sys.argv[3])}")
    # 回环测试不能读取系统代理，避免把测试凭据交给代理。
    local = httpx.AsyncClient(base_url=settings.async_task_base_url, trust_env=False)
    client = HttpAsyncTaskClient(settings, client=local)
    worker = f"agentscope-platform.{phase}"

    class HttpStore:
        async def read(self):
            return await client.checkpoint(task_id, worker, epoch, ctx)

        async def save(self, revision, state):
            if phase == "cancel":
                # 控制管道只同步取消时机，所有状态读写都走 HTTP。
                print("ready", flush=True)
                assert input() == "cancelled"
            try:
                return await client.checkpoint(task_id, worker, epoch, ctx, revision, state)
            except AsyncTaskGatewayError as exc:
                if phase == "cancel" and exc.status_code == 409:
                    # 迟到的成功通知也不能覆盖用户取消。
                    final = await client.update_status(task_id, AsyncTaskStatus.SUCCEEDED, result={"late": True},
                                                       error=None, worker_id=worker, lease_epoch=epoch, context=ctx)
                    assert final.status == AsyncTaskStatus.CANCELLED and final.result is None
                    raise SystemExit(74)
                raise

    try:
        claim = await client.claim(worker)
        assert claim is not None and claim.task.lease_epoch == epoch
        assert claim.task.lease_owner_id == worker
        task_id = claim.task.task_id
        ctx = RunContext(identity=ctx.identity, internal_token=claim.internal_token, trace_id=claim.trace_id)
        if phase != "first":
            try:
                await client.checkpoint(task_id, "agentscope-platform.first", epoch - 1, ctx)
            except AsyncTaskGatewayError as exc:
                assert exc.status_code == 409
            else:
                raise AssertionError("旧租约仍可访问检查点")
        await execute(HttpStore(), ctx)
        final = await client.update_status(task_id, AsyncTaskStatus.SUCCEEDED, result={"attempts": 2},
                                           error=None, worker_id=worker, lease_epoch=epoch, context=ctx)
        assert final.status == AsyncTaskStatus.SUCCEEDED
    finally:
        await local.aclose()


asyncio.run(main())
