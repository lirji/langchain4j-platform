package contracts.agent

import org.springframework.cloud.contract.spec.Contract

/** 幂等键只绑定退款操作，保持 Agent 既有响应格式。 */
Contract.make {
    description "POST /agent/run binds the caller's refund key"
    request {
        method POST()
        url "/agent/run"
        headers {
            contentType(applicationJson())
            header("Idempotency-Key", "refund-v1:order-101-42")
        }
        body(goal: "check refund status")
    }
    response {
        status OK()
        headers {
            contentType(applicationJson())
        }
        body(goal: "check refund status", finalAnswer: "Waiting for approval.",
                stopReason: "DONE", depth: 0, tenantId: "acme", steps: [])
    }
}
