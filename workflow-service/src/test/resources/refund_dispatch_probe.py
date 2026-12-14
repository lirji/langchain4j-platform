"""只连接测试启动的回环 HTTP 服务。一次写请求丢响应后仅允许读回执。"""
import asyncio
import httpx
import os
import sys
from dataclasses import replace
from pydantic import SecretStr
from agentscope_platform.application.confirmation import ToolConfirmationService
from agentscope_platform.core.config import Settings
from agentscope_platform.core.context import bind_run_context, reset_run_context
from agentscope_platform.domain.agent import RunContext
from agentscope_platform.infrastructure.agentscope.governed_tools import GovernedToolset
from agentscope_platform.infrastructure.http.platform_client import PlatformClient
from agentscope_platform.infrastructure.security.internal_jwt import InternalJwtVerifier
from agentscope_platform.infrastructure.security.tool_confirmation import (
    InMemoryConfirmationReplayStore, JwtToolConfirmationCodec,
)


async def main():
    settings = Settings(
        _env_file=None, workflow_base_url=f"http://127.0.0.1:{int(sys.argv[1])}",
        internal_jwt_secret=SecretStr(os.environ["TEST_INTERNAL_SECRET"]),
        agent_refund_start_enabled=True, agent_refund_dispatch_enabled=True,
        agent_confirmation_secret=SecretStr("test-only-confirmation-secret-at-least-32-bytes"),
        refund_dispatch_secret=SecretStr(os.environ["TEST_DISPATCH_SECRET"]),
    )
    raw = os.environ["TEST_INTERNAL_TOKEN"]
    verified = InternalJwtVerifier(settings).verify_with_expiry(raw)
    ctx = RunContext(verified.identity, raw, "dispatch-it", token_expires_at=verified.expires_at,
                     idempotency_key="refund-v1:order-101-42")
    service = ToolConfirmationService(JwtToolConfirmationCodec(settings), InMemoryConfirmationReplayStore(), settings)
    # 回环联调不读取操作系统代理配置。
    http = httpx.AsyncClient(trust_env=False)
    client = PlatformClient(settings, client=http)
    tools = GovernedToolset(settings, client, confirmation_consumer=service)
    args = {"message": "订单 101 退款"}
    grant = service.issue(tools.confirmable_metadata()["refund_start"], args, ctx)
    grants = service.verify_tokens((grant.grant,), ctx.identity, ctx.idempotency_key)
    token = bind_run_context(replace(ctx, confirmation_grants=grants))
    try:
        tool = tools.tools()[0]
        result = await tool.call(**args)
        assert result.metadata["businessOutcome"] == "WAITING_APPROVAL", result.metadata
        assert (await tool.call(**args)).metadata["businessOutcome"] == "REJECTED"
    finally:
        reset_run_context(token)
        await http.aclose()
        await service.close()


asyncio.run(main())
