package com.lrj.platform.knowledge;

import com.lrj.platform.knowledge.ingest.job.IngestionPreparedProperties;
import com.lrj.platform.knowledge.ingest.job.IngestionResourceProperties;
import com.lrj.platform.knowledge.lifecycle.DocumentParsingProperties;
import com.lrj.platform.knowledge.lifecycle.ParsedDocument;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.model.embedding.EmbeddingModel;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 使用应用实际配置，验证未指定版本、回退及生产保护，不访问模型。 */
class DefaultChunkingVersionTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(IngestionPreparedProperties.class)
    static class Binding {}

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withPropertyValues("spring.cloud.config.enabled=false")
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(Binding.class, DocumentSplitterFactory.class)
            .withBean(EmbeddingModel.class, () -> mock(EmbeddingModel.class))
            .withBean(IngestionResourceProperties.class)
            .withBean(DocumentParsingProperties.class);

    @Test
    void newTextAndFilesUseV9WithoutFlags() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(IngestionPreparedProperties.class).getProcessingVersion())
                    .isEqualTo("knowledge-structured-v9");
            var splitter = context.getBean(DocumentSplitterFactory.class);
            var raw = Document.from("可在七天内退货。但定制商品除外。");
            var text = splitter.create().split(raw);
            var file = splitter.split(ParsedDocument.plain(raw.text()), new Metadata());
            assertThat(text).isNotEmpty().hasSameSizeAs(file);
            for (var parts : java.util.List.of(text, file)) {
                assertThat(parts).allSatisfy(part -> {
                    assertThat(part.metadata().getString("chunking_version")).isEqualTo("v9");
                    assertThat(part.metadata().getString("v9_artifact")).isNull();
                    int start = Integer.parseInt(part.metadata().getString("source_start"));
                    int end = Integer.parseInt(part.metadata().getString("source_end"));
                    assertThat(part.text()).isEqualTo(raw.text().substring(start, end));
                });
            }
        });
    }

    @Test
    void rollbackAndProductionKeepLegacySplitter() {
        for (String setting : java.util.List.of("RAG_INGESTION_PROCESSING_VERSION=knowledge-structured-v8",
                "RAG_PRODUCTION=true")) {
            runner.withPropertyValues(setting).run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(context.getBean(IngestionPreparedProperties.class).getProcessingVersion())
                        .isEqualTo("knowledge-structured-v8");
                var splitter = context.getBean(DocumentSplitterFactory.class);
                assertThat(splitter.create().split(Document.from("历史版本")).getFirst().metadata()
                        .getString("chunking_version")).isNull();
            });
        }
    }

    @Test
    void explicitVersionCannotBypassProductionGate() {
        runner.withPropertyValues("RAG_PRODUCTION=true", "RAG_INGESTION_PROCESSING_VERSION=knowledge-structured-v9")
                .run(context -> assertThat(context.getStartupFailure()).hasRootCauseMessage("v9 requires isolated runtime"));
    }
}
