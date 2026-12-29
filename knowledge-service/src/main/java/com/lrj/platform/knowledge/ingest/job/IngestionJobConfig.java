package com.lrj.platform.knowledge.ingest.job;

import tools.jackson.databind.ObjectMapper;
import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.DocumentMirror;
import com.lrj.platform.knowledge.authz.KnowledgeAuthz;
import com.lrj.platform.knowledge.authz.NoopKnowledgeAuthz;
import com.lrj.platform.knowledge.es.NoopSegmentIndexer;
import com.lrj.platform.knowledge.es.SegmentIndexer;
import com.lrj.platform.knowledge.graph.GraphIngestor;
import com.lrj.platform.knowledge.ingest.ContextualEnricher;
import com.lrj.platform.knowledge.ingest.NoopContextualEnricher;
import com.lrj.platform.knowledge.lifecycle.DocumentTextExtractor;
import com.lrj.platform.knowledge.lifecycle.DocumentRegistry;
import com.lrj.platform.knowledge.observability.ChunkMetrics;
import com.lrj.platform.knowledge.store.EmbeddingStoreRouter;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.langchain4j.model.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import javax.sql.DataSource;
import java.time.Clock;
import java.util.Set;

@Configuration
@EnableScheduling
@ConditionalOnExpression(
        "'${app.rag.runtime.role:combined}' != 'query'")
@EnableConfigurationProperties(IngestionJobProperties.class)
public class IngestionJobConfig {

    /** 显式要求执行复核时，缺组织接口或内存模式均不能退回旧路径。 */
    @Bean
    @ConditionalOnProperty(name="app.rag.v9.execution-identity-required",havingValue="true")
    org.springframework.beans.factory.SmartInitializingSingleton requireExecutionIdentity(
            IngestionJobStore store, IngestionExecutionAuthority authority, KnowledgeAuthz authorization) {
        return () -> {
            if (!(store instanceof JdbcIngestionJobStore)
                    || authorization.mode()!=com.lrj.platform.knowledge.authz.AuthzMode.ENFORCE)
                throw new IllegalStateException("EXECUTION_AUTHORITY_REQUIRED");
        };
    }

    /** 抓取时从权威任务库读取积压，重启后指标仍能反映未完成任务。 */
    @Bean
    io.micrometer.core.instrument.binder.MeterBinder ingestionMetrics(IngestionJobStore store) {
        return registry -> {
            for (IngestionStatus status : IngestionStatus.values()) {
                io.micrometer.core.instrument.Gauge.builder("knowledge.ingestion.jobs", store,
                        value -> value.countsByStatus().getOrDefault(status, 0L).doubleValue())
                        .tag("status", status.name()).register(registry);
            }
            io.micrometer.core.instrument.Gauge.builder("knowledge.ingestion.oldest.pending.seconds", store,
                    value -> value.oldestPending().map(time -> (double) Math.max(0,
                            java.time.Duration.between(time, java.time.Instant.now()).getSeconds())).orElse(0.0))
                    .register(registry);
        };
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.rag.ingestion", name = "store",
            havingValue = "memory", matchIfMissing = true)
    IngestionJobStore inMemoryIngestionJobStore() {
        return new InMemoryIngestionJobStore();
    }

    @Bean(name = "ingestionJobDataSource", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "app.rag.ingestion", name = "store", havingValue = "jdbc")
    DataSource ingestionJobDataSource(IngestionJobProperties properties) {
        IngestionJobProperties.Datasource source = properties.getDatasource();
        if (source.getConnectionTimeout().toMillis() < 250 || source.getValidationTimeout().toMillis() < 250)
            throw new IngestionResourceException(IngestionResourceError.ADMISSION_CONFIG);
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(source.getUrl());
        config.setUsername(source.getUsername());
        config.setPassword(source.getPassword());
        config.setDriverClassName(source.getDriverClassName());
        config.setMaximumPoolSize(source.getMaximumPoolSize());
        config.setConnectionTimeout(source.getConnectionTimeout().toMillis());
        config.setValidationTimeout(source.getValidationTimeout().toMillis());
        if ("com.mysql.cj.jdbc.Driver".equals(source.getDriverClassName())) {
            int connectMillis = Math.toIntExact(source.getConnectTimeout().toMillis());
            int socketMillis = Math.toIntExact(source.getSocketTimeout().toMillis());
            if (connectMillis < 1 || socketMillis < 1)
                throw new IngestionResourceException(IngestionResourceError.ADMISSION_CONFIG);
            // HikariCP 6 保留属性原始类型，JDBC 驱动按字符串读取毫秒数，整数会使超时配置失效。
            config.addDataSourceProperty("connectTimeout", Integer.toString(connectMillis));
            config.addDataSourceProperty("socketTimeout", Integer.toString(socketMillis));
        }
        config.setPoolName("knowledge-ingestion-job");
        return new HikariDataSource(config);
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.rag.ingestion", name = "store", havingValue = "jdbc")
    IngestionJobStore jdbcIngestionJobStore(
            @Qualifier("ingestionJobDataSource") DataSource dataSource,
            ObjectMapper objectMapper,
            IngestionJobProperties properties,
            ObjectProvider<IngestionExecutionAuthority> authorities,
            @org.springframework.beans.factory.annotation.Value("${app.rag.v9.execution-identity-required:false}")
            boolean required
    ) {
        return new JdbcIngestionJobStore(dataSource, objectMapper,
                Math.toIntExact(properties.getDatasource().getQueryTimeout().toSeconds()),
                required ? authorities.getObject() : null,Clock.systemUTC());
    }

    @Bean
    IngestionReconciler ingestionReconciler(
            IngestionJobStore store,
            IngestionJobProperties properties
    ) {
        return new IngestionReconciler(
                store, Clock.systemUTC(), properties);
    }

    @Bean
    IngestionSubmissionService ingestionSubmissionService(
            DocumentSourceStore sources,
            IngestionJobStore jobs,
            DocumentRegistry registry,
            ObjectProvider<KnowledgeAuthz> authorization,
            IngestionResourceProperties resources
    ) {
        return new IngestionSubmissionService(
                sources,
                jobs,
                registry,
                authorization.getIfAvailable(NoopKnowledgeAuthz::new),
                Clock.systemUTC(),
                Set.of(
                        IngestionSink.VECTOR,
                        IngestionSink.ELASTICSEARCH,
                        IngestionSink.GRAPH,
                        IngestionSink.REGISTRY,
                        IngestionSink.AUTHORIZATION), resources);
    }

    @Bean
    @ConditionalOnExpression(
            "'${app.rag.runtime.role:combined}' == 'combined'"
                    + " || '${app.rag.runtime.role:combined}' == 'ingest-worker'")
    IngestionDocumentPreparer ingestionDocumentPreparer(
            DocumentSourceStore sources,
            DocumentTextExtractor textExtractor,
            DocumentSplitterFactory splitterFactory,
            ObjectProvider<ContextualEnricher> contextualEnricher,
            EmbeddingModel embeddingModel,
            ObjectProvider<ChunkMetrics> chunkMetrics,
            IngestionResourceProperties resources
    ) {
        return new DefaultIngestionDocumentPreparer(
                sources,
                textExtractor,
                splitterFactory,
                contextualEnricher.getIfAvailable(NoopContextualEnricher::new),
                embeddingModel,
                chunkMetrics.getIfAvailable(),
                Clock.systemUTC(), resources);
    }

    @Bean
    @ConditionalOnExpression(
            "'${app.rag.runtime.role:combined}' == 'combined'"
                    + " || '${app.rag.runtime.role:combined}' == 'ingest-worker'")
    IngestionSinkProcessor ingestionSinkProcessor(
            EmbeddingStoreRouter storeRouter,
            EmbeddingModel embeddingModel,
            ObjectProvider<SegmentIndexer> segmentIndexer,
            ObjectProvider<GraphIngestor> graphIngestor,
            ObjectProvider<KnowledgeAuthz> authorization,
            DocumentRegistry registry,
            IngestionResourceProperties resources
    ) {
        return new DefaultIngestionSinkProcessor(
                storeRouter,
                embeddingModel,
                segmentIndexer.getIfAvailable(NoopSegmentIndexer::new),
                graphIngestor.getIfAvailable(),
                authorization.getIfAvailable(NoopKnowledgeAuthz::new),
                registry, resources);
    }

    @Bean
    @ConditionalOnExpression(
            "'${app.rag.runtime.role:combined}' == 'combined'"
                    + " || '${app.rag.runtime.role:combined}' == 'ingest-worker'")
    IngestionJobWorker ingestionJobWorker(
            IngestionJobStore store,
            IngestionDocumentPreparer preparer,
            IngestionSinkProcessor processor,
            IngestionTaskLifecycle lifecycle,
            IngestionJobProperties properties,
            IngestionPreparedStore preparedStore
    ) {
        return new IngestionJobWorker(
                store, preparer, processor, lifecycle, Clock.systemUTC(), properties, preparedStore);
    }

    @Bean
    @ConditionalOnExpression(
            "'${app.rag.runtime.role:combined}' == 'combined'"
                    + " || '${app.rag.runtime.role:combined}' == 'ingest-worker'")
    @ConditionalOnProperty(prefix="app.rag.v9",name="admin-enabled",havingValue="false",matchIfMissing=true)
    IngestionWorkerLoop ingestionWorkerLoop(
            IngestionJobStore store,
            IngestionJobWorker worker,
            IngestionReconciler reconciler,
            IngestionJobProperties properties
    ) {
        return new IngestionWorkerLoop(
                store, worker, reconciler, properties.getWorkerBatchSize(), properties);
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "app.rag.ingestion.version-gc", name = "enabled", havingValue = "true")
    @ConditionalOnExpression(
            "'${app.rag.runtime.role:combined}' == 'combined'"
                    + " || '${app.rag.runtime.role:combined}' == 'ingest-worker'")
    KnowledgeVersionGarbageCollector knowledgeVersionGarbageCollector(
            DocumentRegistry registry,
            EmbeddingStoreRouter storeRouter,
            EmbeddingModel embeddingModel,
            DocumentMirror mirror,
            ObjectProvider<SegmentIndexer> segmentIndexer,
            ObjectProvider<GraphIngestor> graphIngestor,
            IngestionJobProperties properties
    ) {
        return new KnowledgeVersionGarbageCollector(
                registry, storeRouter, embeddingModel, mirror,
                segmentIndexer.getIfAvailable(NoopSegmentIndexer::new),
                graphIngestor.getIfAvailable(), Clock.systemUTC(), properties.getVersionGc());
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "app.rag.ingestion.version-gc", name = "enabled", havingValue = "true")
    @ConditionalOnExpression(
            "'${app.rag.runtime.role:combined}' == 'combined'"
                    + " || '${app.rag.runtime.role:combined}' == 'ingest-worker'")
    KnowledgeVersionGcLoop knowledgeVersionGcLoop(KnowledgeVersionGarbageCollector collector) {
        return new KnowledgeVersionGcLoop(collector);
    }
}
