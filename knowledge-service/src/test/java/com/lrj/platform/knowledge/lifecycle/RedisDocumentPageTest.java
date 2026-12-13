package com.lrj.platform.knowledge.lifecycle;

import com.lrj.platform.knowledge.authz.AuthzMode;
import com.lrj.platform.knowledge.authz.KnowledgeAuthz;
import com.lrj.platform.knowledge.store.EmbeddingStoreRouter;
import com.lrj.platform.security.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "PERF_REDIS_PORT", matches = "[0-9]+")
class RedisDocumentPageTest {
    private final String tenant = UUID.randomUUID().toString();
    private final Instant time = Instant.parse("2026-01-01T00:00:00.000000001Z");

    private DocumentInfo doc(String id, int version, Instant timestamp) {
        return new DocumentInfo(id, tenant, id, "text/plain", 1, 1, version, timestamp, null);
    }

    @Test
    void versionReadsCrossBatchBoundaryWithoutExposingDeletedOrForeignRows() {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("PERF_REDIS_PORT")));
        factory.afterPropertiesSet();
        try {
            var redis = new StringRedisTemplate(factory);
            var mapper = JsonMapper.builder().build();
            var registry = new RedisDocumentRegistry(redis, mapper);
            var ids = new java.util.LinkedHashSet<String>();
            var expected = new java.util.HashMap<String, Integer>();
            var fields = new java.util.HashMap<String, String>();
            for (int i = 1; i <= 130; i++) {
                String id = "doc-" + i;
                ids.add(id);
                if (i == 64) continue;
                var info = doc(id, i, time);
                if (i == 65) info = info.tombstone();
                else expected.put(id, i);
                fields.put(id, mapper.writeValueAsString(info));
            }
            redis.opsForHash().putAll("rag:docs:" + tenant, fields);
            assertThat(registry.committedVersions(tenant, ids)).isEqualTo(expected);
            assertThat(registry.committedVersions(tenant + "-other", ids)).isEmpty();
            redis.opsForHash().put("rag:docs:" + tenant, "doc-1", fields.get("doc-2"));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> registry.committedVersions(tenant, ids))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("identity mismatch");
        } finally {
            factory.destroy();
        }
    }

    @Test
    void existingHashAndMutationsRespectVisibleOrderAndTotals() {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("PERF_REDIS_PORT")));
        factory.afterPropertiesSet();
        TenantContext.set(new TenantContext.Tenant(tenant, "alice", Set.of("rag")));
        try {
            var redis = new StringRedisTemplate(factory);
            var mapper = JsonMapper.builder().build();
            var registry = spy(new RedisDocumentRegistry(redis, mapper));
            registry.setPageIndexGeneration("test");
            var service = new DocumentService((EmbeddingStoreRouter) null, null, null, null, registry, null, null, null);
            for (var row : java.util.List.of(doc("z", 1, null), doc("b", 1, time), doc("a", 1, time),
                    doc("c", 1, time.plusNanos(1)), doc("old", 1, time).tombstone())) {
                redis.opsForHash().put("rag:docs:" + tenant, row.docId(), mapper.writeValueAsString(row));
            }
            assertThat(service.listPaged(false, 0, 2).items()).extracting(DocumentInfo::docId).containsExactly("c", "a");
            var last = service.listPaged(false, Integer.MAX_VALUE, 2);
            assertThat(last.items()).extracting(DocumentInfo::docId).containsExactly("b", "z");
            assertThat(last.total()).isEqualTo(4);
            assertThat(last.page()).isEqualTo(2);
            verify(registry, times(1)).list(tenant);
            assertThat(registry.commitVersion(doc("b", 2, time.plusSeconds(1)))).isTrue();
            assertThat(service.listPaged(false, 1, 1).items().getFirst().docId()).isEqualTo("b");
            assertThat(registry.retireVersion(tenant, "b", 2)).isTrue();
            assertThat(service.listPaged(false, 1, 1).total()).isEqualTo(3);
            registry.remove(tenant, "c");
            assertThat(service.listPaged(false, 1, 1).total()).isEqualTo(2);
            registry.put(doc("d", 1, time));
            assertThat(service.listPaged(false, 1, 10).items()).extracting(DocumentInfo::docId).containsExactly("a", "d", "z");

            // 模拟实例 A 读完 Hash、实例 B 写入、A 才尝试发布旧快照。
            var writer = new RedisDocumentRegistry(redis, mapper);
            writer.setPageIndexGeneration("test");
            writer.put(doc("z", 1, null));
            doAnswer(invocation -> {
                Object snapshot = invocation.callRealMethod();
                writer.put(doc("d", 1, time.plusSeconds(3)));
                return snapshot;
            }).doCallRealMethod().when(registry).list(tenant);
            service.listPaged(false, 1, 1);
            assertThat(service.listPaged(false, 1, 1).items().getFirst().docId()).isEqualTo("d");
            assertThat(service.listPaged(false, 1, 1).items().getFirst().docId()).isEqualTo("d");

            String other = UUID.randomUUID().toString();
            var empty = writer.indexedPage(other, 100, 2).orElseThrow();
            assertThat(empty.items()).isEmpty();
            assertThat(empty.page()).isOne();
            assertThat(writer.indexedPage(other, 2, 2)).contains(empty);
            assertThat(writer.indexedPage(tenant, 1, 10).orElseThrow().total()).isEqualTo(3);

            var auth = mock(KnowledgeAuthz.class);
            when(auth.enabled()).thenReturn(true);
            when(auth.mode()).thenReturn(AuthzMode.ENFORCE, AuthzMode.SHADOW);
            when(auth.filterReadable(tenant, "alice", Set.of("a", "d", "z"))).thenReturn(Set.of("z"));
            service.setKnowledgeAuthz(auth);
            var visible = service.listPaged(false, 1, 1);
            assertThat(visible.total()).isOne();
            assertThat(visible.items().getFirst().docId()).isEqualTo("z");
            assertThat(service.listPaged(false, 1, 1).total()).isEqualTo(3);
            verify(auth, times(2)).filterReadable(tenant, "alice", Set.of("a", "d", "z"));

            // 模拟残留的旧索引指向墓碑，必须丢弃该索引并从原始 Hash 恢复。
            redis.opsForHash().put("rag:docs:" + tenant, "d", mapper.writeValueAsString(doc("d", 1, time).tombstone()));
            var rebuilt = writer.indexedPage(tenant, 1, 10).orElseThrow();
            assertThat(rebuilt.items()).extracting(DocumentInfo::docId).containsExactly("a", "z");
            writer.setPageIndexGeneration("");
            assertThat(writer.indexedPage(tenant, 1, 10)).isEmpty();
        } finally {
            TenantContext.clear();
            factory.destroy();
        }
    }
}
