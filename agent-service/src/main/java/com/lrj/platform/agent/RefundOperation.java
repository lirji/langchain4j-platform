package com.lrj.platform.agent;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 一次退款业务操作的身份。只接受 HTTP 调用方提供的键，不从模型输出、节点名或用户原文推导。 */
public record RefundOperation(String dedupeId) {
    /** 未传键保留独立发起语义。摘要隔离 Agent 键空间，避免原始键进入工作流日志。 */
    public static RefundOperation fromHeader(String key) {
        if (key == null) return null;
        if (!key.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid Idempotency-Key");
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return new RefundOperation("agent-refund-" + HexFormat.of().formatHex(digest));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
