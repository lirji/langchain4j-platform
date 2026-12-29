package com.lrj.platform.edge;

import com.lrj.platform.security.KnowledgeAuthorityClient;
import com.lrj.platform.security.TenantContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** 在 Casdoor 登录证明仍有效时为专用写入口申请短时意图，不读取文件正文。 */
@Component
@ConditionalOnProperty(name="edge.knowledge-execution.enabled",havingValue="true")
final class KnowledgeIntentGateway implements AutoCloseable {
    private final KnowledgeAuthorityClient client;

    KnowledgeIntentGateway(@Value("${edge.knowledge-execution.origin}") String origin,
                           @Value("${edge.knowledge-execution.credential}") String credential,
                           CasdoorSecurityProperties login) {
        if (!login.isEnabled() || login.getMode()!=CasdoorSecurityProperties.Mode.ONLY)
            throw new IllegalStateException("KNOWLEDGE_CASDOOR_REQUIRED");
        client=new KnowledgeAuthorityClient(origin,credential);
    }

    private record Ticket(String intentRef,long expiresAt) {}

    static String action(ServerHttpRequest req) {
        if (req.getMethod()!=HttpMethod.POST) return null;
        var path=req.getURI().getRawPath();
        if (path.equals("/rag/ingestions")) return "UPLOAD";
        if (path.matches("/rag/ingestions/[A-Za-z0-9_-]+/retry")) return "RETRY";
        if (path.matches("/rag/operations/candidates/[A-Za-z0-9_-]+/publish")) return "PUBLISH";
        return null;
    }

    /** 目标摘要与平台 RequestFence.digest 的 UTF-8 长度前缀一致。 */
    Mono<TenantContext.KnowledgeIntent> issue(ServerHttpRequest req,TenantContext.Tenant tenant,String user) {
        return Mono.fromCallable(()->{
            String action=action(req);
            var keys=req.getHeaders().getOrEmpty("Idempotency-Key");
            if (!tenant.hasScope("ingest") || req.getHeaders().getOrEmpty("Authorization").size()!=1
                    || ("UPLOAD".equals(action) && keys.size()!=1)) throw new IllegalArgumentException();
            String key=switch(action) {
                case "UPLOAD" -> keys.getFirst();
                case "RETRY" -> req.getURI().getRawPath().split("/")[3];
                case "PUBLISH" -> req.getURI().getRawPath().split("/")[4];
                default -> throw new IllegalArgumentException();
            };
            MessageDigest hash=MessageDigest.getInstance("SHA-256");
            for (String field:List.of(tenant.tenantId(),key)) {
                if (field.isBlank() || !StandardCharsets.UTF_8.newEncoder().canEncode(field))
                    throw new IllegalArgumentException();
                byte[] bytes=field.getBytes(StandardCharsets.UTF_8);
                hash.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                hash.update(bytes);
            }
            String target=HexFormat.of().formatHex(hash.digest());
            var body=Map.of("requestId",UUID.randomUUID().toString(),"action",action,
                    "tenant",tenant.tenantId(),"targetDigest",target);
            var ticket=client.post("intents",body,user,Ticket.class);
            if (ticket.expiresAt()<=System.currentTimeMillis()) throw new IllegalStateException();
            return new TenantContext.KnowledgeIntent(action,target,ticket.intentRef(),ticket.expiresAt());
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @Override public void close() { client.close(); }
}
