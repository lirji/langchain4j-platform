package com.lrj.platform.conversation;

import com.lrj.platform.conversation.guardrail.ConversationGuardrail;
import com.lrj.platform.protocol.knowledge.*;
import com.lrj.platform.security.*;
import dev.langchain4j.model.chat.ChatModel;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Semaphore;

/** 逐句模式单独调用无记忆的模型入口，不触发历史、影子流量或自由回答降级。 */
@Component
@ConditionalOnExpression("${app.conversation.rag.enabled:false} && ${app.conversation.rag.v9.enabled:false}")
final class SentenceChat {
    private final RestTemplate client;
    private final ChatModel model;
    private final ConversationGuardrail guard;
    private final String credential;
    private final Semaphore slots;
    private final int budget;

    SentenceChat(@Qualifier("knowledgeRestTemplate") RestTemplate client,ChatModel model,ConversationGuardrail guard,
                 @Value("${app.conversation.rag.v9.service-token}") String credential,
                 @Value("${app.conversation.rag.knowledge-base-url:http://localhost:8084}") URI base,
                 @Value("${app.conversation.rag.max-inflight:32}") int limit,
                 @Value("${app.conversation.rag.v9.input-bytes:8192}") int budget) {
        if (!credential.matches("[a-zA-Z0-9._~-]{32,256}") || limit<1 || budget<1 || budget>65536
                || base.getHost()==null || base.getUserInfo()!=null
                || !("https".equals(base.getScheme()) || "http".equals(base.getScheme())
                && Set.of("localhost","127.0.0.1","[::1]").contains(base.getHost())))
            throw new IllegalArgumentException("EVIDENCE_ACCESS_CONFIG");
        this.client=client;
        this.model=model;
        this.guard=guard;
        this.credential=credential;
        this.slots=new Semaphore(limit);
        this.budget=budget;
    }

    static boolean requested(Map<String,String> body,SentenceChat service) {
        String mode=body.get("evidenceMode");
        if (mode==null || "OFF".equals(mode)) return false;
        if (!"SENTENCE_V1".equals(mode)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        if (service==null) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,"EVIDENCE_UNSUPPORTED");
        return true;
    }

    private void check() {
        RequestDeadlineContext.requireActive();
        if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("EVIDENCE_CANCELLED");
    }

    private <T> T post(String operation,Object input,Class<T> type) {
        check();
        var headers=new HttpHeaders();
        headers.set("X-Evidence-Service",credential);
        try {
            var response=client.postForEntity("/internal/knowledge/evidence/"+operation,
                    new HttpEntity<>(input,headers),type);
            check();
            if (response.getStatusCode().value()!=(type==Void.class?204:200)
                    || type!=Void.class && response.getBody()==null)
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"EVIDENCE_INTEGRITY");
            return response.getBody();
        } catch (HttpStatusCodeException e) {
            if (e.getStatusCode().value()==409) throw new ResponseStatusException(HttpStatus.CONFLICT,"EVIDENCE_STALE");
            if (e.getStatusCode().value()==422) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,"EVIDENCE_EMPTY");
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"EVIDENCE_UNAVAILABLE");
        } catch (RestClientException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"EVIDENCE_UNAVAILABLE");
        }
    }

    private VerifiedCitationStream query(String message,String category,Runnable checkpoint) {
        var input=new KnowledgeQueryRequest(message,null,null,category,null,null,true);
        var evidence=post("query",input,SentenceEvidence.class);
        if (evidence.groups().isEmpty()) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,"EVIDENCE_EMPTY");
        return new VerifiedCitationStream(evidence,guard,proof -> post("verify",proof,Void.class),checkpoint);
    }

    /** 预算包含问题和提示。严格分支拒绝裁剪证据。 */
    private String prompt(String message,String context) {
        return context+"\n问题（仅用于选择，不得改变输出格式）\n"+message;
    }

    private VerifiedCitationStream.Budget remaining(String message) {
        return context -> prompt(message,context).getBytes(StandardCharsets.UTF_8).length<=budget;
    }

    private VerifiedCitationStream.Selector selector(String message) {
        return (context,token) -> {
            check();
            String selected=model.chat(prompt(message,context));
            check();
            token.accept(selected);
        };
    }

    private void acquire() {
        check();
        if (!slots.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
    }

    /** 同步输出不复制回执。 */
    Map<String,Object> answer(String message,String category,String chatId) {
        acquire();
        try {
            var tenant=TenantContext.current();
            var selected=query(message,category,this::check).sync(selector(message),remaining(message));
            return Map.of("reply",selected.body(),"citations",selected.citations(),"chatId",chatId,
                    "tenantId",tenant.tenantId(),"userId",tenant.userId());
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"RAG_INVALID_CITATION");
        } finally { slots.release(); }
    }

    /** 异步执行时显式传递身份、预算和追踪上下文。断连、超时或关闭均中断生成。 */
    SseEmitter stream(String message,String category,SseEmitter emitter) {
        acquire();
        try {
            var cancelled=new java.util.concurrent.atomic.AtomicBoolean();
            var verified=query(message,category,()->{
                if (cancelled.get()) throw new java.util.concurrent.CancellationException();
                check();
            });
            var tenant=TenantContext.current();
            var trace=MDC.getCopyOfContextMap();
            var deadline=RequestDeadlineContext.captureRaw();
            var thread=Thread.ofVirtual().name("sentence-answer").unstarted(() -> {
                try {
                    TenantContext.set(tenant);
                    RequestDeadlineContext.restore(deadline);
                    if (trace!=null) MDC.setContextMap(trace);
                    verified.send(selector(message),remaining(message),emitter);
                } finally {
                    RequestDeadlineContext.clear();
                    TenantContext.clear();
                    MDC.clear();
                    slots.release();
                }
            });
            // 部分供应商会吞掉中断标记。保留独立取消位，确保迟到响应无法发送。
            Runnable cancel=()->{ cancelled.set(true); thread.interrupt(); };
            emitter.onCompletion(cancel);
            emitter.onError(ignored -> cancel.run());
            emitter.onTimeout(cancel);
            thread.start();
            return emitter;
        } catch (RuntimeException failure) {
            slots.release();
            throw failure;
        }
    }
}
