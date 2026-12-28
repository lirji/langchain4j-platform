package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.ingest.job.IngestionAuthorizationException;
import com.lrj.platform.knowledge.ingest.job.RequestFence;
import com.lrj.platform.security.TenantContext;
import java.util.List;

/** 孤立写预留的限时双人核销。签批、回执只存摘要，不能将一个操作号改绑其他请求。 */
record AdmissionWithdrawal(String tenant,String request,String document,String fingerprint,
                           String operator,String reviewer,String operation,long expiresAt) {
    static final String SCOPE="v9.admission.reconcile";

    AdmissionWithdrawal {
        GenerationSpec.checkDigest(fingerprint);
        if (tenant.isBlank() || request.isBlank() || document.isBlank() || operator.isBlank()
                || reviewer.isBlank() || operator.equals(reviewer) || !operation.matches("[A-Za-z0-9_-]{1,64}")
                || expiresAt<=0 || expiresAt>9007199254740991L) throw denied();
    }

    private static IngestionAuthorizationException denied() {
        return new IngestionAuthorizationException("INDEX_ADMISSION_REVIEW_REQUIRED");
    }

    void authorize(CatalogStore store,String partition,boolean reviewing) {
        var actor=TenantContext.captureRaw();
        if (!tenant.equals(partition) || actor==null || !tenant.equals(actor.tenantId())
                || !(reviewing?reviewer:operator).equals(actor.userId()) || !actor.scopes().contains(SCOPE)
                || store.nowMillis()>=expiresAt) throw denied();
    }

    String requestDigest() { return RequestFence.digest(tenant,request); }
    String key() { return "admission:"+requestDigest(); }
    String ticket() { return "withdrawal:"+action("ticket"); }
    String action(String kind) { return GenerationSpec.hash(List.of("withdrawal/1",kind,tenant,operation)); }

    String digest() {
        return GenerationSpec.hash(List.of(action("approval"),requestDigest(),document,fingerprint,
                operator,reviewer,Long.toString(expiresAt)));
    }
}
