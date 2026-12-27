package com.lrj.platform.knowledge.lifecycle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RegistryDeleteGuardTest {
    private final String tenant = UUID.randomUUID().toString();
    private final DocumentInfo original = document("doc", 1, 1);
    private final DocumentInfo next = document("doc", 2, 2);

    private DocumentInfo document(String id, int version, int nanos) {
        return new DocumentInfo(id, tenant, id, "text/plain", 1, 1, version,
                Instant.ofEpochSecond(1700000000, nanos), null);
    }

    @Test
    void localCleanupExcludesOnlyTheTarget() {
        var registry = new InMemoryDocumentRegistry();
        exercise(registry, registry);
    }

    private void exercise(DocumentRegistry first, DocumentRegistry second) {
        var create = new DocumentRegistry.Change(null, original);
        var update = new DocumentRegistry.Change(original, next);
        assertTrue(first.stageIfCurrent(create, check -> {
            check.run();
            assertFalse(second.applyIfCurrent(create, ignored -> fail("staging")));
        }));
        assertTrue(second.get(tenant, "doc").isEmpty());
        assertTrue(first.applyIfCurrent(create, check -> {
            check.run();
            assertFalse(second.applyIfCurrent(create, ignored -> fail("duplicate create")));
            assertFalse(second.commitVersion(original));
            assertThrows(IllegalStateException.class, () -> second.put(original));
            assertTrue(second.get(tenant, "doc").isEmpty());
        }));
        assertTrue(second.commitVersion(original));
        assertFalse(second.commitVersion(document("doc", 1, 2)));
        assertTrue(first.stageIfCurrent(update, check -> {
            check.run();
            assertFalse(second.commitVersion(next));
            assertTrue(second.remove(tenant, "doc").isEmpty());
            assertFalse(second.stageIfCurrent(update, ignored -> fail("duplicate stage")));
        }));
        assertEquals(original, second.get(tenant, "doc").orElseThrow());
        assertFalse(second.applyIfCurrent(create, ignored -> fail("already created")));
        assertFalse(first.removeIfCurrent(document("doc", 1, 2), check -> fail("stale snapshot")));
        var failure = new IllegalStateException("cleanup failed");
        assertSame(failure, assertThrows(IllegalStateException.class, () ->
                first.removeIfCurrent(original, check -> {
                    check.run();
                    assertFalse(second.applyIfCurrent(update, ignored -> fail("deleting")));
                    assertFalse(second.commitVersion(next));
                    assertThrows(IllegalStateException.class, () -> second.put(next));
                    assertFalse(second.retireVersion(tenant, "doc", 1));
                    assertTrue(second.remove(tenant, "doc").isEmpty());
                    assertTrue(second.commitVersion(document("other", 1, 1)));
                    throw failure;
                })));
        assertEquals(original, second.get(tenant, "doc").orElseThrow());
        assertSame(failure, assertThrows(IllegalStateException.class, () ->
                second.applyIfCurrent(update, check -> { throw failure; })));
        assertTrue(second.applyIfCurrent(update, check -> {
            check.run();
            assertEquals(original, first.get(tenant, "doc").orElseThrow());
            assertTrue(first.remove(tenant, "doc").isEmpty());
            assertFalse(first.applyIfCurrent(update, ignored -> fail("duplicate update")));
        }));
        assertFalse(first.applyIfCurrent(update, ignored -> fail("stale retry")));
        assertEquals(next, first.get(tenant, "doc").orElseThrow());
        assertTrue(second.markCleaned(next, 0, 1));
        assertTrue(first.removeIfCurrent(next, Runnable::run));
        assertTrue(second.get(tenant, "doc").isEmpty());
        assertEquals(0, second.cleanedThrough(tenant, "doc"));
        assertTrue(second.remove(tenant, "other").isPresent());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "PERF_REDIS_PORT", matches = "[0-9]+")
    void independentClientsRespectLeaseAndCannotReleaseAnotherOwnersToken() {
        int port = Integer.parseInt(System.getenv("PERF_REDIS_PORT"));
        var a = new LettuceConnectionFactory("127.0.0.1", port);
        var b = new LettuceConnectionFactory("127.0.0.1", port);
        try {
            a.afterPropertiesSet();
            b.afterPropertiesSet();
            var mapper = JsonMapper.builder().build();
            var client = new StringRedisTemplate(b);
            var first = new RedisDocumentRegistry(new StringRedisTemplate(a), mapper);
            var second = new RedisDocumentRegistry(client, mapper);
            first.setPageIndexGeneration("test");
            second.setPageIndexGeneration("test");
            String guard = "rag:deleting:" + tenant.length() + ":" + tenant + ":doc";
            try {
                exercise(first, second);
                var create = new DocumentRegistry.Change(null, original);
                assertThrows(IllegalStateException.class, () -> first.applyIfCurrent(create, check ->
                        client.opsForValue().set(guard, "replacement", Duration.ofSeconds(30))));
                assertEquals("replacement", client.opsForValue().get(guard));
                assertTrue(second.get(tenant, "doc").isEmpty());
                client.delete(guard);
                first.put(original);
                for (boolean renew : new boolean[]{true, false}) {
                    assertThrows(IllegalStateException.class, () -> first.removeIfCurrent(original, check -> {
                        client.opsForValue().set(guard, "replacement", Duration.ofSeconds(30));
                        if (renew) {
                            check.run();
                            fail("stale lease renewed");
                        }
                    }));
                    assertEquals("replacement", client.opsForValue().get(guard));
                    assertEquals(original, second.get(tenant, "doc").orElseThrow());
                    client.delete(guard);
                }
                // 模拟尚未升级的写入方绕过租约，最终提交仍需比对原始快照。
                String updated = mapper.writeValueAsString(next);
                assertThrows(IllegalStateException.class, () -> first.removeIfCurrent(original, check ->
                        client.opsForHash().put("rag:docs:" + tenant, "doc", updated)));
                assertEquals(next, second.get(tenant, "doc").orElseThrow());
                assertTrue(second.remove(tenant, "doc").isPresent());
            } finally {
                client.delete(guard);
                client.delete("rag:docs:" + tenant);
                client.delete("rag:gc:" + tenant);
                client.delete("rag:doc-pages:test:" + tenant);
            }
        } finally {
            a.destroy();
            b.destroy();
        }
    }
}
