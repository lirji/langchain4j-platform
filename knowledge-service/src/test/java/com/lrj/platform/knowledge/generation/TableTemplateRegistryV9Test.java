package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static com.lrj.platform.knowledge.generation.TableTemplateRegistry.*;
import static com.lrj.platform.knowledge.generation.TableTemplateRegistry.Decision.*;
import static org.junit.jupiter.api.Assertions.*;

class TableTemplateRegistryV9Test {
    private static final String H = "1".repeat(64);
    private static final Access ACCESS = (partition, source, action) -> {
        if (!partition.equals("A") || !source.equals("orders")) throw new SecurityException();
        return action == Action.SUBMIT ? "writer" : "reviewer";
    };

    private Definition definition(int revision) {
        var template = new TablePolicy.Template("orders", revision, List.of(List.of("ID"), List.of("Price")),
                List.of(new TablePolicy.Key(1, TablePolicy.Format.LITERAL)), false);
        return new Definition(List.of(new TablePolicy.Binding(0, "", 1, template)), List.of());
    }

    @Test void memory() throws Exception { exercise(new CatalogStore.Memory()); }

    @Test @EnabledIfEnvironmentVariable(named="V9_REDIS_PORT", matches="[0-9]+")
    void redis() throws Exception {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("V9_REDIS_PORT")));
        factory.afterPropertiesSet();
        factory.start();
        var redis = new StringRedisTemplate(factory);
        String prefix = "v9-templates-" + UUID.randomUUID() + ":";
        try {
            exercise(new CatalogStore.Redis(redis, prefix, "A"));
            var restarted = registry(new CatalogStore.Redis(redis, prefix, "A"));
            assertNotNull(restarted.history("orders", 1).revocation());
            assertThrows(IllegalStateException.class, () -> registry(new CatalogStore.Redis(redis, prefix, "B"))
                    .history("orders", 1));
        } finally {
            redis.delete(prefix + "rag:v9:{QQ}:catalog");
            factory.destroy();
        }
    }

    private TableTemplateRegistry registry(CatalogStore store) {
        return new TableTemplateRegistry(store, "A", ACCESS, Clock.systemUTC());
    }

    private void exercise(CatalogStore store) throws Exception {
        var registry = registry(store);
        var first = registry.submit("orders", 1, definition(1));
        String digest = first.digest();
        assertEquals(first, registry.submit("orders", 1, definition(1)));
        assertThrows(IllegalStateException.class, () -> registry.submit("orders", 1, definition(2)));
        assertThrows(IllegalStateException.class, () -> registry.submit("orders", 3, definition(3)));
        assertThrows(IllegalStateException.class, () -> registry.resolve("orders", digest));
        assertThrows(SecurityException.class, () -> registry.resolve("other", digest));
        assertThrows(SecurityException.class, () -> new TableTemplateRegistry(store, "B", ACCESS, Clock.systemUTC())
                .history("orders", 1));
        assertThrows(SecurityException.class, () -> new TableTemplateRegistry(store, "A", (p,s,a) -> "writer",
                Clock.systemUTC()).review("orders", 1, digest, APPROVE));
        assertThrows(IllegalStateException.class, () -> registry.review("orders", 1, H, APPROVE));
        var approval = registry.review("orders", 1, digest, APPROVE);
        assertEquals(approval, registry.review("orders", 1, digest, APPROVE));
        assertThrows(IllegalStateException.class, () -> registry.review("orders", 1, digest, REJECT));
        race(store, registry.submit("orders", 2, definition(2)).digest());
        var splitter = new DocumentSplitterFactory("recursive", "chars", 120, 2, 0, null,
                "recursive", 120, 0, 1, 95, 120, 0, null);
        var limits = new DocumentParsingProperties();
        var artifacts = new GenerationSpec.Artifacts(H,H,H,H,digest,H,H,
                new GenerationSpec.Space("local",H,H,H,"q","d",16,true,"cosine"));
        var route = new GenerationRoute("A", "G1", 1, 0, 0, GenerationRoute.Gate.OPEN, false,
                GenerationSpec.from(splitter, limits, artifacts));
        new ProjectionCatalog(store, "A").initialize(route, "init", H);
        var jobs = new InMemoryIngestionJobStore();
        var sources = new InMemoryDocumentSourceStore();
        byte[] bytes = "ID,Price\n001,17\n002,19\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String hash = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var source = sources.put(new DocumentSourceStore.PutSource("A","doc",1,"text/csv",bytes.length,hash,
                new ByteArrayInputStream(bytes)));
        jobs.createOrGet(IngestionJob.received("job","id","A","u",Set.of(),null,"trace","doc",
                "test.csv","untrusted",1,true,source,Set.of(IngestionSink.VECTOR),Instant.now()));
        try (var worker = new TemplateIngestion(store,"A",ACCESS,jobs,sources,splitter,limits,artifacts)) {
            var pin = worker.bind("job", "orders");
            assertThrows(SecurityException.class, () -> worker.bind("job","untrusted"));
            var third = registry.submit("orders", 3, definition(3));
            registry.review("orders", 3, third.digest(), APPROVE);
            assertEquals(pin, worker.bind("job", "orders"));
            var work = new IngestionModelWork(new IngestionResourceProperties(), () -> {});
            assertEquals(BusinessKeyPlan.Mode.DECLARED, worker.prepare(pin, work).tableKeys().get(0).mode());
            bytes[bytes.length-2] = '8';
            sources.put(new DocumentSourceStore.PutSource("A","doc",1,"text/csv",bytes.length,hash,
                    new ByteArrayInputStream(bytes)));
            assertThrows(IllegalStateException.class, () -> worker.prepare(pin, work));
            registry.revoke("orders", 1, digest);
            assertThrows(IllegalStateException.class, () -> worker.bind("job","orders"));
            assertThrows(IllegalStateException.class, () -> worker.prepare(pin, work));
        }
    }

    private void race(CatalogStore store, String digest) throws Exception {
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = Arrays.stream(Decision.values()).map(d -> executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                try {
                    registry(store).review("orders", 2, digest, d);
                    return 1;
                } catch (IllegalStateException conflict) { return 0; }
            })).toList();
            assertEquals(1, results.getFirst().get() + results.getLast().get());
            var saved = registry(store).history("orders", 2).review();
            if (saved.decision() == REJECT)
                assertThrows(IllegalStateException.class, () -> registry(store).resolve("orders", digest));
            else assertEquals(2, registry(store).resolve("orders", digest).revision());
        }
    }
}
