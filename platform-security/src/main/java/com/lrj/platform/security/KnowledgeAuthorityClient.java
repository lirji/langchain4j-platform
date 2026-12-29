package com.lrj.platform.security;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.Flow;

/** 知识应用独立授权通道。只允许固定服务端地址，敏感请求与响应绝不随异常返回。 */
public final class KnowledgeAuthorityClient implements AutoCloseable {
    private static final int LIMIT = 16384;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .disable(tools.jackson.databind.MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();
    private final HttpClient http;
    private final URI base;
    private final String credential;
    private final Semaphore permits = new Semaphore(16);

    /** 隔离联验允许本机回环，其余地址必须为受控 HTTPS origin。 */
    public KnowledgeAuthorityClient(String origin, String credential) {
        URI u=URI.create(origin);
        if (u.getHost()==null || u.getUserInfo()!=null || u.getQuery()!=null || u.getFragment()!=null
                || !Set.of("","/").contains(u.getPath())
                || !("https".equals(u.getScheme()) || "http".equals(u.getScheme()) && "127.0.0.1".equals(u.getHost()))
                || credential==null || !credential.matches("[!-~]{32,512}"))
            throw new IllegalArgumentException("KNOWLEDGE_AUTHORITY_CONFIG");
        this.base=u.resolve("/internal/governance/v1/knowledge/");
        this.credential=credential;
        http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** 保留明确拒绝、冲突和依赖不可用的区分。 */
    public static final class Failure extends RuntimeException {
        public final int status;
        private Failure(int status) {
            super("KNOWLEDGE_AUTHORITY_FAILURE");
            this.status=status;
        }
    }

    /** 一次有界请求。仅意图签发允许提交用户令牌。 */
    public <T> T post(String action, Object input, String user, Class<T> type) {
        if (!Set.of("intents","verify-intent","bindings","decisions").contains(action)
                || action.equals("intents")!=(user!=null) || !permits.tryAcquire()) throw new Failure(503);
        try {
            byte[] body=JSON.writeValueAsBytes(input);
            if (body.length>LIMIT) throw new Failure(403);
            var builder=HttpRequest.newBuilder(base.resolve(action)).timeout(Duration.ofSeconds(3))
                    .header("Authorization","Bearer "+credential).header("Content-Type","application/json");
            if (user!=null) builder.header("X-User-Access-Token",user);
            var request=builder.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            var result=http.sendAsync(request, response -> new LimitedBody());
            HttpResponse<byte[]> response;
            try {
                response=result.get(3,TimeUnit.SECONDS);
            } finally {
                if (!result.isDone()) result.cancel(true);
            }
            return switch(response.statusCode()) {
                case 200 -> Objects.requireNonNull(JSON.readValue(response.body(),type));
                case 403,409 -> throw new Failure(response.statusCode());
                default -> throw new Failure(503);
            };
        } catch (Failure e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Failure(503);
        } catch (Exception e) {
            throw new Failure(503);
        } finally {
            permits.release();
        }
    }

    /** 限制分块返回的总字节数，不依赖 Content-Length。 */
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        final HttpResponse.BodySubscriber<byte[]> delegate=HttpResponse.BodySubscribers.ofByteArray();
        int remaining=LIMIT;
        Flow.Subscription subscription;
        public CompletionStage<byte[]> getBody() { return delegate.getBody(); }
        public void onSubscribe(Flow.Subscription sub) { subscription=sub; delegate.onSubscribe(sub); }
        public void onComplete() { delegate.onComplete(); }
        public void onError(Throwable error) { delegate.onError(error); }
        public void onNext(List<ByteBuffer> items) {
            for (var item:items) if ((remaining-=item.remaining())<0) {
                subscription.cancel();
                delegate.onError(new IOException("KNOWLEDGE_AUTHORITY_LIMIT"));
                return;
            }
            delegate.onNext(items);
        }
    }

    @Override public void close() { http.close(); }
}
