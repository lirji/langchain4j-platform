package com.lrj.platform.interop;

import com.lrj.platform.observability.OutboundTraceForwarder;
import com.lrj.platform.security.InternalToken;
import com.lrj.platform.security.OutboundTenantForwarder;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.restclient.RestTemplateBuilder;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 手工运行，固定下游耗时，对照同一主机的并发与客户端延迟。 */
class AgentHttpPoolBenchmark {
    @Test
    void singleOrigin() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 64);
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var ports = ConcurrentHashMap.<Integer>newKeySet();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(workers);
            server.createContext("/", exchange -> {
                try (exchange) {
                    ports.add(exchange.getRemoteAddress().getPort());
                    peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                    try {
                        Thread.sleep(120);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        active.decrementAndGet();
                    }
                    exchange.sendResponseHeaders(200, 1);
                    exchange.getResponseBody().write('x');
                }
            });
            server.start();
            var props = new InteropProperties();
            props.setAgentBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var tenant = new OutboundTenantForwarder(new InternalToken("x".repeat(48), Duration.ofMinutes(1)), "X-Test");
            var factory = new InteropConfig().agentRequestFactory(new RestTemplateBuilder(), props);
            try {
                var client = new InteropConfig().interopAgentRestTemplate(new RestTemplateBuilder(), tenant,
                        new OutboundTraceForwarder(), props, factory);
                client.getForObject("/", String.class);
                for (int round = 0; round < 3; round++) {
                    peak.set(0);
                    ports.clear();
                    var start = new CountDownLatch(1);
                    var results = new ArrayList<Future<Long>>();
                    for (int i = 0; i < 32; i++) {
                        results.add(workers.submit(() -> {
                            start.await();
                            long before = System.nanoTime();
                            assertEquals("x", client.getForObject("/", String.class));
                            return (System.nanoTime() - before) / 1_000_000;
                        }));
                    }
                    start.countDown();
                    long[] ms = new long[results.size()];
                    for (int i = 0; i < ms.length; i++) ms[i] = results.get(i).get();
                    Arrays.sort(ms);
                    System.out.printf("agent-http peak=%d ports=%d p95=%dms max=%dms%n",
                            peak.get(), ports.size(), ms[30], ms[31]);
                }
            } finally {
                factory.destroy();
            }
        } finally {
            server.stop(0);
        }
    }
}
