package com.lrj.platform.security;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;

/** 授权响应必须明确、唯一且有界，用户令牌不得在后台复核时送出。 */
class KnowledgeAuthorityClientTest {
    private record Reply(boolean allowed) {}

    @Test void rejectsUnsafeOriginAndMalformedProofs() throws Exception {
        String key=UUID.randomUUID().toString();
        for (String origin:List.of("http://example.invalid","https://example.invalid/path",
                "https://test@example.invalid","https://example.invalid?token=1")) {
            assertThatThrownBy(()->new KnowledgeAuthorityClient(origin,key)).isInstanceOf(IllegalArgumentException.class);
        }
        var body=new AtomicReference<>("{\"allowed\":true}");
        var count=new AtomicInteger();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/internal/governance/v1/knowledge/decisions",exchange->{
            count.incrementAndGet();
            byte[] bytes=body.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,0);
            try(var out=exchange.getResponseBody()){out.write(bytes);}
        });
        server.start();
        try(var client=new KnowledgeAuthorityClient("http://127.0.0.1:"+server.getAddress().getPort(),key)) {
            assertThatThrownBy(()->client.post("decisions",Map.of(),"user",Reply.class))
                    .isInstanceOf(KnowledgeAuthorityClient.Failure.class);
            assertThat(count).hasValue(0);
            assertThat(client.post("decisions",Map.of(),null,Reply.class).allowed()).isTrue();
            for (String input:List.of("{}", "{\"allowed\":false,\"allowed\":true}",
                    "{\"allowed\":true} {}", "{\"allowed\":\"true\"}",
                    "{\"allowed\":true,\"other\":1}", " ".repeat(16385)+"{\"allowed\":true}")) {
                body.set(input);
                assertThatThrownBy(()->client.post("decisions",Map.of(),null,Reply.class))
                        .isInstanceOf(KnowledgeAuthorityClient.Failure.class)
                        .hasMessage("KNOWLEDGE_AUTHORITY_FAILURE");
            }
        } finally {server.stop(0);}
    }
}
