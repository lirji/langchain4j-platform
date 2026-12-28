package com.lrj.platform.knowledge.ingest.job;

import com.lrj.platform.knowledge.generation.GenerationSpec;
import java.util.List;

/** 目录与 SQL 共用同一组稳定请求摘要。数据库无须存储外部幂等键或正文。 */
public record RequestFence(String tenantDigest,String requestDigest,String fingerprint) {
    public RequestFence {
        if (!tenantDigest.matches("[a-f0-9]{64}") || !requestDigest.matches("[a-f0-9]{64}")
                || !fingerprint.matches("[a-f0-9]{64}")) throw conflict();
    }

    /** 与已部署目录键格式兼容。 */
    public static String digest(String tenant,String request) {
        if (tenant.isBlank() || request.isBlank()) throw conflict();
        return GenerationSpec.hash(List.of(tenant,request));
    }

    static RequestFence from(String tenant,String request,String fingerprint) {
        return forDigest(tenant,digest(tenant,request),fingerprint);
    }

    static RequestFence forDigest(String tenant,String digest,String fingerprint) {
        if (tenant.isBlank()) throw conflict();
        return new RequestFence(GenerationSpec.hash(List.of("tenant/1",tenant)),digest,fingerprint);
    }

    static IngestionJobConflictException conflict() {
        return new IngestionJobConflictException("INDEX_REQUEST_FENCE_CONFLICT");
    }
}
