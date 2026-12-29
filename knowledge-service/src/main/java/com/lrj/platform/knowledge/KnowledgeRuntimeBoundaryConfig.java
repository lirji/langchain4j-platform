package com.lrj.platform.knowledge;

import com.lrj.platform.knowledge.ingest.job.DocumentSourceProperties;
import com.lrj.platform.knowledge.ingest.job.IngestionJobProperties;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;

/**
 * 独立角色必须依赖共享权威存储。combined 保留现有本地开发与兼容 façade 行为。
 */
@Configuration
@EnableConfigurationProperties({
        KnowledgeRuntimeProperties.class,
        DocumentSourceProperties.class,
        IngestionJobProperties.class
})
public class KnowledgeRuntimeBoundaryConfig {

    @Bean
    InitializingBean knowledgeRuntimeBoundaryValidator(
            KnowledgeRuntimeProperties runtime,
            DocumentSourceProperties source,
            IngestionJobProperties ingestion,
            Environment environment
    ) {
        return () -> {
            // 分离签发者与执行者，禁止借旧同步入口或宽松角色绕过在线身份。
            if (environment.getProperty("app.rag.v9.execution-identity-required",Boolean.class,false)) {
                String role = runtime.getRole().name().toLowerCase(java.util.Locale.ROOT).replace('_','-');
                if (runtime.isProduction() || runtime.isLegacyWriteEnabled()
                        || !java.util.Set.of("ingest-api","ingest-worker").contains(role)
                        || !role.equals(environment.getProperty("app.rag.runtime.role"))) {
                    throw new IllegalStateException("execution authority requires isolated ingest role");
                }
            }
            boolean admin=environment.getProperty("app.rag.v9.admin-enabled",Boolean.class,false);
            boolean managed=environment.getProperty("app.rag.v9.enabled",Boolean.class,false);
            boolean routing=environment.getProperty("app.rag.v9.routing",Boolean.class,false);
            if (routing && (!managed || !"qdrant".equals(environment.getProperty("app.rag.vector-store.provider"))
                    || !environment.getProperty("app.rag.es.enabled",Boolean.class,false)))
                throw new IllegalStateException("v9 routing requires managed Qdrant and ES");
            if (admin && (!"jdbc".equals(ingestion.getStore()) || !"s3".equals(source.getStore())))
                throw new IllegalStateException("v9 inventory requires durable stores");
            // 物理索引和模型放行前只允许隔离环境。阻止宽松绑定角色与条件装配不一致。
            if (admin || managed) {
                String partition = environment.getProperty("app.rag.v9.partition");
                if (partition != null) com.lrj.platform.knowledge.authz.KnowledgeResourceIds.requireTenant(partition);
                String role=runtime.getRole().name().toLowerCase(java.util.Locale.ROOT).replace('_','-');
                if (runtime.isProduction() || runtime.isLegacyWriteEnabled()
                        || !role.equals(environment.getProperty("app.rag.runtime.role","combined"))
                        || admin && (managed || !"combined".equals(role))
                        || environment.getProperty("app.rag.ingestion.version-gc.enabled",Boolean.class,false)
                        || environment.getProperty("app.rag.graph.enabled",Boolean.class,false)
                        || !"redis".equals(environment.getProperty("app.rag.registry.store")))
                    throw new IllegalStateException("v9 requires isolated runtime");
            }
            // 未装配受管目录的版本不能静默忽略代次或逐句服务配置。
            if (!"LEGACY".equalsIgnoreCase(environment.getProperty("app.rag.generation.mode", "LEGACY"))
                    || !"OFF".equalsIgnoreCase(environment.getProperty("app.rag.evidence.mode", "OFF"))
                    || !"OFF".equalsIgnoreCase(environment.getProperty("app.rag.chunking.v9.table-policy", "OFF"))
                    || !"OFF".equalsIgnoreCase(environment.getProperty("app.rag.chunking.v9.key-policy", "OFF"))) {
                throw new IllegalStateException("managed knowledge catalog required for v9");
            }
            if (runtime.isProduction() && runtime.isLegacyWriteEnabled()) {
                throw new IllegalStateException("production requires legacy-write-enabled=false");
            }
            if (runtime.getRole() == KnowledgeRuntimeProperties.Role.COMBINED && !runtime.isProduction()) {
                return;
            }
            if (runtime.getRole() == KnowledgeRuntimeProperties.Role.QUERY) {
                validateQueryDataPlane(environment, runtime.isProduction());
                return;
            }
            if (!"jdbc".equalsIgnoreCase(ingestion.getStore())) {
                throw new IllegalStateException(
                        "ingest roles require app.rag.ingestion.store=jdbc");
            }
            if (!"s3".equalsIgnoreCase(source.getStore())) {
                throw new IllegalStateException(
                        "ingest roles require app.rag.source.store=s3");
            }
            if (runtime.isProduction() && runtime.getRole() != KnowledgeRuntimeProperties.Role.INGEST_API) {
                validateQueryDataPlane(environment, runtime.isProduction());
                if (environment.getProperty("app.rag.es.enabled", Boolean.class, false)
                        && (!environment.getProperty("app.rag.es.index-enabled", Boolean.class, false)
                        || !environment.getProperty("app.rag.es.fail-fast", Boolean.class, false))) {
                    throw new IllegalStateException("production ingestion requires ES index-enabled=true and fail-fast=true");
                }
                if (!"forked".equals(environment.getProperty("app.rag.parsing.execution-mode", "forked"))) {
                    throw new IllegalStateException("production ingestion requires parsing.execution-mode=forked");
                }
            }
            String registryStore = environment.getProperty(
                    "app.rag.registry.store", "in-memory");
            if (!"redis".equalsIgnoreCase(registryStore)) {
                throw new IllegalStateException(
                        "ingest roles require a shared persistent document registry");
            }
        };
    }

    private static void validateQueryDataPlane(Environment environment, boolean production) {
        String vectorStore = environment.getProperty(
                "app.rag.vector-store.provider", "in-memory");
        String registryStore = environment.getProperty(
                "app.rag.registry.store", "in-memory");
        boolean hybrid = environment.getProperty(
                "app.rag.hybrid.enabled", Boolean.class, true);
        boolean esEnabled = environment.getProperty(
                "app.rag.es.enabled", Boolean.class, false);
        boolean esQueryEnabled = environment.getProperty(
                "app.rag.es.query-enabled", Boolean.class, false);
        boolean graphEnabled = environment.getProperty(
                "app.rag.graph.enabled", Boolean.class, false);
        if ("in-memory".equalsIgnoreCase(vectorStore)
                || !"redis".equalsIgnoreCase(registryStore)) {
            throw new IllegalStateException(
                    "query role requires persistent vector and registry stores");
        }
        // 生产只接受 KnowledgeEmbeddingConfig 中已经装配的持久化实现。
        if (production && java.util.stream.Stream.of("qdrant", "pgvector", "milvus", "chroma", "doris")
                .noneMatch(vectorStore::equalsIgnoreCase)) {
            throw new IllegalStateException("production requires a supported persistent app.rag.vector-store.provider");
        }
        if (production && graphEnabled && !"jdbc".equalsIgnoreCase(environment.getProperty("app.rag.graph.store"))) {
            throw new IllegalStateException("production graph retrieval requires app.rag.graph.store=jdbc");
        }
        if (hybrid && (!esEnabled || !esQueryEnabled)) {
            throw new IllegalStateException(
                    "query role with hybrid retrieval requires persistent Elasticsearch query");
        }
        // 图检索曾在 query 角色整体禁用：图命中不带版本 provenance，既无法按 Registry 当前版本判新鲜度，
        // 也无法做文档级判权。现在 sourceId 里的 <docId>/v<version>/ 会还原进命中，因此改为要求显式开启
        // require-provenance —— 该开关下无 provenance 的历史三元组被丢弃，剩下的和向量/ES 命中走同两道过滤。
        boolean graphRequireProvenance = environment.getProperty(
                "app.rag.graph.require-provenance", Boolean.class, false);
        if (graphEnabled && !graphRequireProvenance) {
            throw new IllegalStateException(
                    "query role with graph retrieval requires app.rag.graph.require-provenance=true");
        }
    }

    @Bean
    FilterRegistrationBean<KnowledgeRoleRequestFilter> knowledgeRoleRequestFilter(
            KnowledgeRuntimeProperties runtime,Environment environment
    ) {
        FilterRegistrationBean<KnowledgeRoleRequestFilter> registration =
                new FilterRegistrationBean<>(
                        new KnowledgeRoleRequestFilter(runtime.getRole(), runtime.isLegacyWriteEnabled(),
                                environment.getProperty("app.rag.v9.admin-enabled",Boolean.class,false)));
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 30);
        return registration;
    }
}
