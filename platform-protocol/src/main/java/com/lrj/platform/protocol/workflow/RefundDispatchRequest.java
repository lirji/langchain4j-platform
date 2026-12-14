package com.lrj.platform.protocol.workflow;

/** 一次性确认消费后的短时发起授权。过期时间为 Unix 秒，身份仅取自验签上下文。 */
public record RefundDispatchRequest(String message, String dedupeId, long expiresAt, String proof) {
    @Override
    public String toString() {
        return "RefundDispatchRequest[redacted]";
    }
}
