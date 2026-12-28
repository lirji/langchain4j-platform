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
import java.util.concurrent.atomic.AtomicReference;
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
        String recovery = System.getenv("V9_RECOVERY_PREFIX");
        if (recovery != null) assertTrue(recovery.matches("v9-restart-[0-9a-f]{32}:"));
        String prefix = recovery == null ? "v9-templates-" + UUID.randomUUID() + ":" : recovery;
        try {
            exercise(new CatalogStore.Redis(redis, prefix, "A"));
            var restarted = registry(new CatalogStore.Redis(redis, prefix, "A"));
            assertNotNull(restarted.history("orders", 1).revocation());
            assertThrows(IllegalStateException.class, () -> registry(new CatalogStore.Redis(redis, prefix, "B"))
                    .history("orders", 1));
        } finally {
            if (recovery == null) redis.delete(prefix + "rag:v9:{QQ}:catalog");
            factory.destroy();
        }
    }

    @Test void lostReplyDoesNotDuplicateOrReplaceApproval() {
        var state = new CatalogStore.Memory();
        var uncertain = new CatalogStore() {
            @Override public String read(String field) { return state.read(field); }
            @Override public String commit(Change change) {
                state.commit(change);
                throw new IllegalStateException("INDEX_RESULT_UNKNOWN");
            }
        };
        var first = registry(state).submit("orders", 1, definition(1));
        assertThrows(IllegalStateException.class,
                () -> registry(uncertain).review("orders", 1, first.digest(), APPROVE));
        var stored = registry(state).history("orders", 1);
        assertEquals(stored.review(), registry(state).review("orders", 1, first.digest(), APPROVE));
        assertThrows(IllegalStateException.class, () -> registry(state).review("orders", 1, first.digest(), REJECT));
        var approved = registry(state).resolve("orders", first.digest());
        registry(state).revoke("orders", 1, first.digest());
        // 使用撤销前取得的条件提交必须失败，不能先查后直接落任务。
        var expected = new HashMap<>(approved.conditions());
        expected.put("route", "");
        expected.put("templates:job:late", "");
        var late = new CatalogStore.Change("late", H, expected, Map.of("templates:job:late", H), H);
        assertThrows(IllegalStateException.class, () -> state.commit(late));
        assertNull(state.read("templates:job:late"));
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
        var sourceType = new AtomicReference<>("orders");
        try (var worker = new TemplateIngestion(store,"A",ACCESS, job -> sourceType.get(),
                jobs,sources,splitter,limits,artifacts)) {
            var pin = worker.bind("job");
            sourceType.set("untrusted");
            assertThrows(SecurityException.class, () -> worker.bind("job"));
            sourceType.set(null);
            assertThrows(SecurityException.class, () -> worker.bind("job"));
            sourceType.set("orders");
            var third = registry.submit("orders", 3, definition(3));
            registry.review("orders", 3, third.digest(), APPROVE);
            assertEquals(pin, worker.bind("job"));
            var work = new IngestionModelWork(new IngestionResourceProperties(), () -> {});
            var plan = worker.prepare(pin, work);
            assertEquals(BusinessKeyPlan.Mode.DECLARED, plan.tableKeys().get(0).mode());
            if (Boolean.getBoolean("v9.export.synthetic") && store instanceof CatalogStore.Redis)
                new tools.jackson.databind.ObjectMapper().writeValue(java.nio.file.Path.of(
                        "target","v9-template-pin.json").toFile(), Map.of("pin",pin,"history",registry.history("orders",1),
                        "next",third.digest(),"key",plan.tableKeys().get(0),"spec",route.spec()));
            var denied = new IngestionModelWork(new IngestionResourceProperties(), new Runnable() {
                int checks;
                @Override public void run() { if (++checks == 2) sourceType.set(null); }
            });
            assertThrows(SecurityException.class, () -> worker.prepare(pin, denied));
            sourceType.set("orders");
            var catalog = new ProjectionCatalog(store, "A");
            var draining = route.transition(GenerationRoute.Gate.DRAINING);
            catalog.move(route, draining, "drain", H);
            assertEquals(pin, worker.bind("job"));
            var frozen = draining.transition(GenerationRoute.Gate.FROZEN);
            catalog.move(draining, frozen, "freeze", H);
            assertThrows(IllegalStateException.class, () -> worker.bind("job"));
            catalog.move(frozen, route, "open", H);
            bytes[bytes.length-2] = '8';
            sources.put(new DocumentSourceStore.PutSource("A","doc",1,"text/csv",bytes.length,hash,
                    new ByteArrayInputStream(bytes)));
            assertThrows(IllegalStateException.class, () -> worker.prepare(pin, work));
            var stopped = route.transition(GenerationRoute.Gate.SUSPENDED);
            catalog.move(route, stopped, "stop", H);
            catalog.resume(new ProjectionCatalog.ReadApproval(stopped,"reviewer",H,System.currentTimeMillis()+60000),
                "operator","resume",readApproval->true);
            assertThrows(IllegalStateException.class, () -> worker.bind("job"));
            registry.revoke("orders", 1, digest);
            assertThrows(IllegalStateException.class, () -> registry.resolve("orders", digest));
            assertThrows(IllegalStateException.class, () -> worker.bind("job"));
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
