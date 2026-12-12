package com.lrj.platform.knowledge.store;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static org.assertj.core.api.Assertions.assertThat;

/** 仅由 deploy/test-pgvector.sh 在一次性数据库上执行，验证真实驱动、过滤和租户表隔离。 */
@EnabledIfEnvironmentVariable(named = "HARNESS_PGVECTOR_PORT", matches = "[0-9]+")
class PgVectorCompatibilityTest {

    @Test
    void reopensTenantTablesAndFiltersQuotedMetadata() {
        var router = newRouter();
        var vector = Embedding.from(new float[]{1, 0, 0});
        var author = Metadata.from("author", "O'Brien");
        var first = router.forTenant("alpha", 3);
        first.add(vector, TextSegment.from("target", author));
        first.add(vector, TextSegment.from("other author", Metadata.from("author", "Lee")));
        router.forTenant("beta", 3).add(vector, TextSegment.from("other tenant", author));

        // 更换客户端后重新打开同一张表，避免仅验证内存缓存。
        var query = EmbeddingSearchRequest.builder()
                .queryEmbedding(vector)
                .maxResults(5)
                .filter(metadataKey("author").isEqualTo("O'Brien"))
                .build();
        var reopened = newRouter();
        assertThat(reopened.forTenant("alpha", 3).search(query).matches())
                .extracting(match -> match.embedded().text()).containsExactly("target");
        assertThat(reopened.forTenant("beta", 3).search(query).matches())
                .extracting(match -> match.embedded().text()).containsExactly("other tenant");
    }

    private ManagedEmbeddingStoreRouter newRouter() {
        var manager = new PgVectorCollectionManager("127.0.0.1",
                Integer.parseInt(System.getenv("HARNESS_PGVECTOR_PORT")), "postgres", "postgres",
                System.getenv("HARNESS_PGVECTOR_PASSWORD"), false, 100, "VECTOR", "english", 60);
        return new ManagedEmbeddingStoreRouter(manager, "harness");
    }
}
