package com.lrj.platform.knowledge.search;

import com.lrj.platform.knowledge.KnowledgeEmbeddingConfig.HashEmbeddingModel;
import com.lrj.platform.security.RequestDeadlineContext;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class VectorRetrievalSourceTest {
    @Test
    void expiryDuringEmbeddingSkipsStoreAndPublicPartition() {
        var model = new HashEmbeddingModel() {
            @Override
            public Response<Embedding> embed(String text) {
                RequestDeadlineContext.set(1L);
                return super.embed(text);
            }
        };
        var source = new VectorRetrievalSource((tenant, dimension) -> {
            throw new AssertionError("expired vector search");
        }, model, 1.0);
        try {
            var request = new RetrievalRequest("q", List.of("q"), "demo", null, 5, 0.0, "__public__");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> source.retrieve(request))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        } finally {
            RequestDeadlineContext.clear();
        }
    }

    @Test
    void embedsEachDistinctQueryOncePerRequestAndKeepsBothPartitions() {
        List<String> calls = new ArrayList<>();
        var model = new HashEmbeddingModel() {
            @Override
            public Response<Embedding> embed(String text) {
                calls.add(text);
                return super.embed(text);
            }
        };
        List<String> partitions = new ArrayList<>();
        var source = new VectorRetrievalSource((tenant, dimension) -> {
            partitions.add(tenant);
            return new InMemoryEmbeddingStore<>();
        }, model, 1.0);
        var request = new RetrievalRequest("退款", List.of("退款", "售后", "退款", " "),
                "demo", "policy", 5, 0.0, "__public__");
        source.retrieve(request);
        assertThat(calls).containsExactly("退款", "售后");
        assertThat(partitions).containsExactly("demo", "demo", "demo", "__public__", "__public__", "__public__");
        source.retrieve(request);
        assertThat(calls).containsExactly("退款", "售后", "退款", "售后");
    }
}
