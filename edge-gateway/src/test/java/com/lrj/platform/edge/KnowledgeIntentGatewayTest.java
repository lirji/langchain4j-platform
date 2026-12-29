package com.lrj.platform.edge;

import com.lrj.platform.security.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;

/** 真实 Netty 请求经边缘换发。仅使用合成登录证明，原令牌不进入下游。 */
class KnowledgeIntentGatewayTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    @Test void exchange() throws Exception {
        String file=System.getenv("V9_AUTH_READY");
        var fixture=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        String user=UUID.randomUUID().toString(), secret=UUID.randomUUID().toString();
        String origin="http://127.0.0.1:"+fixture.getAddress().getPort();
        if (file!=null) {
            var settings=JSON.readTree(Files.readString(Path.of(file)));
            user=settings.get("user").asString();
            secret=settings.get("gateway").asString();
            origin=settings.get("baseUrl").asString();
            assertThat(origin).matches("http://127[.]0[.]0[.]1:[0-9]+");
        }
        fixture.createContext("/internal/governance/v1/knowledge/intents",exchange->{
            var body=JSON.readTree(exchange.getRequestBody());
            if (!body.get("action").asString().equals("UPLOAD")) {exchange.sendResponseHeaders(403,-1);exchange.close();return;}
            byte[] data=JSON.writeValueAsBytes(Map.of("intentRef",UUID.randomUUID().toString(),
                    "expiresAt",System.currentTimeMillis()+60000));
            exchange.sendResponseHeaders(200,data.length);
            try(var out=exchange.getResponseBody()) {out.write(data);}
        });
        fixture.start();
        var casdoor=new CasdoorSecurityProperties();
        casdoor.setEnabled(true);
        casdoor.setMode(CasdoorSecurityProperties.Mode.ONLY);
        casdoor.setScopeAllowlist(List.of("ingest"));
        var headers=new InternalSecurityProperties();
        var key=UUID.randomUUID().toString();
        var jwt=new InternalToken(key, Duration.ofMinutes(5));
        var login=new CasdoorTokenExchangeFilter(casdoor,headers,jwt,value-> Mono.just(Jwt.withTokenValue(value)
                .header("alg","RS256").claim("owner","unit").subject("alice").claim("permissions","ingest")
                .claim("groups",List.of("unit/sales")).build()));
        var captured=new java.util.concurrent.atomic.AtomicReference<String>();
        try(var gateway=new KnowledgeIntentGateway(origin,secret,casdoor);var http=HttpClient.newHttpClient()) {
            login.knowledgeAuthority(gateway);
            var handler=new HttpWebHandlerAdapter(exchange->login.filter(exchange,next->{
                var received=next.getRequest().getHeaders();
                if (received.containsHeader("Authorization")) return Mono.error(new IllegalStateException());
                captured.set(received.getFirst(headers.getInternalHeader()));
                return next.getResponse().setComplete();
            }));
            var server=reactor.netty.http.server.HttpServer.create().host("127.0.0.1").port(0)
                    .handle(new ReactorHttpHandlerAdapter(handler)).bindNow();
            try {
                var data=new HashMap<String,String>();
                data.put("key",key);
                var uri=URI.create("http://127.0.0.1:"+server.port()+"/rag/ingestions");
                for (String doc:List.of("manual","transferred")) {
                    var request=HttpRequest.newBuilder(uri).header("Authorization","Bearer "+user)
                            .timeout(Duration.ofSeconds(8)).header("Idempotency-Key","key-"+doc)
                            .POST(HttpRequest.BodyPublishers.noBody()).build();
                    captured.set(null);
                    assertThat(http.send(request,HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
                    var actor=jwt.verify(captured.get());
                    assertThat(actor.knowledgeIntent()).isNotNull();
                    assertThat(actor.department()).isEqualTo("sales");
                    assertThat(jwt.verify(jwt.mint(actor)).knowledgeIntent()).isNull();
                    data.put(doc,captured.get());
                }
                if (file!=null) Files.writeString(Path.of(file).resolveSibling("intents.json"),
                        JSON.writeValueAsString(data),StandardOpenOption.CREATE_NEW);
            } finally { server.disposeNow(); }
        } finally { fixture.stop(0); }
    }
}
