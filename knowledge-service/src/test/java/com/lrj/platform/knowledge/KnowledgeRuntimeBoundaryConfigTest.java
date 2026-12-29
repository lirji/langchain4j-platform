package com.lrj.platform.knowledge;

import com.lrj.platform.knowledge.ingest.job.DocumentSourceProperties;
import com.lrj.platform.knowledge.ingest.job.IngestionJobProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KnowledgeRuntimeBoundaryConfigTest {

    private final KnowledgeRuntimeBoundaryConfig config = new KnowledgeRuntimeBoundaryConfig();

    @Test
    void combinedRoleKeepsZeroDependencyDevelopmentMode() {
        assertThatCode(() -> validator(KnowledgeRuntimeProperties.Role.COMBINED,
                "memory", "memory", new MockEnvironment()).afterPropertiesSet())
                .doesNotThrowAnyException();
    }

    @Test
    void queryRoleRequiresPersistentQueryStoresButNotIngestionCredentials() {
        MockEnvironment persistent = new MockEnvironment()
                .withProperty("app.rag.vector-store.provider", "qdrant")
                .withProperty("app.rag.registry.store", "redis")
                .withProperty("app.rag.hybrid.enabled", "true")
                .withProperty("app.rag.es.enabled", "true")
                .withProperty("app.rag.es.query-enabled", "true")
                .withProperty("app.rag.graph.enabled", "false");
        assertThatCode(() -> validator(KnowledgeRuntimeProperties.Role.QUERY,
                "memory", "memory", persistent).afterPropertiesSet()).doesNotThrowAnyException();
        // 图检索不再整体禁用，但必须显式要求版本 provenance：否则无归属的历史三元组会绕过
        // 「按 Registry 当前版本过滤」与「文档级判权」两道过滤。
        persistent.withProperty("app.rag.graph.enabled", "true");
        assertThatThrownBy(() -> validator(KnowledgeRuntimeProperties.Role.QUERY,
                "memory", "memory", persistent).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.rag.graph.require-provenance=true");
        persistent.withProperty("app.rag.graph.require-provenance", "true");
        assertThatCode(() -> validator(KnowledgeRuntimeProperties.Role.QUERY,
                "memory", "memory", persistent).afterPropertiesSet()).doesNotThrowAnyException();
        assertThatThrownBy(() -> validator(KnowledgeRuntimeProperties.Role.QUERY,
                "memory", "memory", new MockEnvironment()).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("persistent vector and registry");
    }

    @Test
    void ingestRolesRequireJdbcAndS3() {
        MockEnvironment persistentRegistry = new MockEnvironment()
                .withProperty("app.rag.registry.store", "redis");
        assertThatThrownBy(() -> validator(KnowledgeRuntimeProperties.Role.INGEST_WORKER,
                "memory", "jdbc", persistentRegistry).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("source.store=s3");
        assertThatCode(() -> validator(KnowledgeRuntimeProperties.Role.INGEST_API,
                "s3", "jdbc", persistentRegistry).afterPropertiesSet())
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> validator(KnowledgeRuntimeProperties.Role.INGEST_API,
                "s3", "jdbc", new MockEnvironment()).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("persistent document registry");
    }

    @Test
    void productionCombinedRequiresDurableStoresAndStrictEsWrites() throws Exception {
        var runtime = new KnowledgeRuntimeProperties();
        runtime.setProduction(true);
        var source = new DocumentSourceProperties();
        var ingestion = new IngestionJobProperties();
        var env = new MockEnvironment().withProperty("app.rag.vector-store.provider", "qdrant")
                .withProperty("app.rag.registry.store", "redis")
                .withProperty("app.rag.es.enabled", "true")
                .withProperty("app.rag.es.query-enabled", "true")
                .withProperty("app.rag.es.index-enabled", "true");
        var check = config.knowledgeRuntimeBoundaryValidator(runtime, source, ingestion, env);
        assertThatThrownBy(check::afterPropertiesSet).hasMessageContaining("legacy-write-enabled=false");
        runtime.setLegacyWriteEnabled(false);
        assertThatThrownBy(check::afterPropertiesSet).hasMessageContaining("store=jdbc");
        ingestion.setStore("jdbc");
        assertThatThrownBy(check::afterPropertiesSet).hasMessageContaining("store=s3");
        source.setStore("s3");
        assertThatThrownBy(check::afterPropertiesSet).hasMessageContaining("fail-fast=true");
        env.withProperty("app.rag.es.fail-fast", "true");
        assertThatCode(check::afterPropertiesSet).doesNotThrowAnyException();
        env.withProperty("app.rag.parsing.execution-mode", "in-process");
        assertThatThrownBy(check::afterPropertiesSet).hasMessageContaining("execution-mode=forked");
        env.withProperty("app.rag.parsing.execution-mode", "forked");
        assertThatCode(check::afterPropertiesSet).doesNotThrowAnyException();
    }

    @Test
    void productionQueryChecksVectorProviderAndSharedGraphStorage() {
        var runtime = new KnowledgeRuntimeProperties();
        runtime.setRole(KnowledgeRuntimeProperties.Role.QUERY);
        runtime.setProduction(true);
        runtime.setLegacyWriteEnabled(false);
        var env = new MockEnvironment().withProperty("app.rag.registry.store", "redis")
                .withProperty("app.rag.hybrid.enabled", "false");
        var check = config.knowledgeRuntimeBoundaryValidator(runtime, new DocumentSourceProperties(),
                new IngestionJobProperties(), env);
        for (String provider : java.util.List.of("", "unknown")) {
            env.withProperty("app.rag.vector-store.provider", provider);
            assertThatThrownBy(check::afterPropertiesSet).hasMessageContaining("vector-store.provider");
        }
        env.withProperty("app.rag.vector-store.provider", "pgvector")
                .withProperty("app.rag.graph.enabled", "true")
                .withProperty("app.rag.graph.require-provenance", "true");
        assertThatThrownBy(check::afterPropertiesSet).hasMessageContaining("graph.store=jdbc");
        env.withProperty("app.rag.graph.store", "in-memory");
        assertThatThrownBy(check::afterPropertiesSet).hasMessageContaining("graph.store=jdbc");
        env.withProperty("app.rag.graph.store", "jdbc");
        assertThatCode(check::afterPropertiesSet).doesNotThrowAnyException();
    }

    private InitializingBean validator(
            KnowledgeRuntimeProperties.Role role,
            String sourceStore,
            String ingestionStore,
            MockEnvironment environment
    ) {
        KnowledgeRuntimeProperties runtime = new KnowledgeRuntimeProperties();
        runtime.setRole(role);
        DocumentSourceProperties source = new DocumentSourceProperties();
        source.setStore(sourceStore);
        IngestionJobProperties ingestion = new IngestionJobProperties();
        ingestion.setStore(ingestionStore);
        return config.knowledgeRuntimeBoundaryValidator(runtime, source, ingestion, environment);
    }

    @Test void managedPartitionMustHaveAnUnambiguousAuthorizationPrefix() {
        var env=new MockEnvironment().withProperty("app.rag.v9.enabled","true")
                .withProperty("app.rag.registry.store","redis").withProperty("app.rag.v9.partition","unit_a");
        var runtime=new KnowledgeRuntimeProperties();
        runtime.setLegacyWriteEnabled(false);
        var check=config.knowledgeRuntimeBoundaryValidator(runtime,new DocumentSourceProperties(),new IngestionJobProperties(),env);
        assertThatThrownBy(check::afterPropertiesSet).hasMessage("KNOWLEDGE_AUTHZ_TENANT_INVALID");
    }

    @Test void managedModeRejectsLegacyWriterAndProduction() {
        var env=new MockEnvironment().withProperty("app.rag.v9.enabled","true")
                .withProperty("app.rag.registry.store","redis");
        var runtime=new KnowledgeRuntimeProperties();
        var check=config.knowledgeRuntimeBoundaryValidator(runtime,new DocumentSourceProperties(),new IngestionJobProperties(),env);
        assertThatThrownBy(check::afterPropertiesSet).hasMessageContaining("isolated runtime");
        runtime.setLegacyWriteEnabled(false);
        runtime.setProduction(true);
        assertThatThrownBy(check::afterPropertiesSet).hasMessageContaining("isolated runtime");
    }

    @Test
    void unconfiguredCatalogCannotServeNewModes() {
        for (String key : java.util.List.of("generation.mode","evidence.mode","chunking.v9.table-policy","chunking.v9.key-policy")) {
            var env = new MockEnvironment().withProperty("app.rag." + key,"MANAGED");
            assertThatThrownBy(() -> validator(KnowledgeRuntimeProperties.Role.COMBINED,
                    "memory", "memory", env).afterPropertiesSet()).hasMessageContaining("catalog");
        }
    }

    @Test void onlineIdentityRequiresSeparateNonProductionRoles() {
        var env=new MockEnvironment().withProperty("app.rag.v9.execution-identity-required","true")
                .withProperty("app.rag.registry.store","redis").withProperty("app.rag.runtime.role","ingest-api");
        var runtime=new KnowledgeRuntimeProperties();
        var source=new DocumentSourceProperties();
        source.setStore("s3");
        var ingestion=new IngestionJobProperties();
        ingestion.setStore("jdbc");
        var check=config.knowledgeRuntimeBoundaryValidator(runtime,source,ingestion,env);
        assertThatThrownBy(check::afterPropertiesSet).hasMessageContaining("isolated ingest role");
        runtime.setRole(KnowledgeRuntimeProperties.Role.INGEST_API);
        assertThatThrownBy(check::afterPropertiesSet).hasMessageContaining("isolated ingest role");
        runtime.setLegacyWriteEnabled(false);
        assertThatCode(check::afterPropertiesSet).doesNotThrowAnyException();
        runtime.setRole(KnowledgeRuntimeProperties.Role.INGEST_WORKER);
        assertThatThrownBy(check::afterPropertiesSet).hasMessageContaining("isolated ingest role");
        env.withProperty("app.rag.runtime.role","ingest-worker");
        assertThatCode(check::afterPropertiesSet).doesNotThrowAnyException();
        runtime.setProduction(true);
        assertThatThrownBy(check::afterPropertiesSet).hasMessageContaining("isolated ingest role");
    }
}
