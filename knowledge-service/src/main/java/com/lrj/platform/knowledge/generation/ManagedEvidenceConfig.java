package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.*;
import com.lrj.platform.knowledge.authz.KnowledgeAuthz;
import com.lrj.platform.knowledge.evidence.S3EvidenceObjects;
import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.ObjectMapper;
import java.time.Clock;

/** 仅在专用异步分区注入，禁止本地临时注册表或同步写入绕开审批。 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnExpression("${app.rag.v9.enabled:false} && ('${app.rag.runtime.role:combined}' == 'ingest-worker' || '${app.rag.runtime.role:combined}' == 'combined')")
class ManagedEvidenceConfig {
    @Bean(destroyMethod="close")
    ManagedEvidenceWorker managedEvidenceWorker(StringRedisTemplate redis, IngestionJobStore jobs,
            DocumentSourceStore sources, DocumentSplitterFactory splitter, DocumentParsingProperties limits,
            DocumentRegistry documents, KnowledgeAuthz authz, KnowledgeRuntimeProperties runtime,
            @Qualifier("documentSourceS3Client") S3Client client, Environment env) {
        if (runtime.isLegacyWriteEnabled() || !"redis".equals(env.getProperty("app.rag.registry.store"))
                || !"jdbc".equals(env.getProperty("app.rag.ingestion.store"))
                || !env.getProperty("app.rag.es.enabled",Boolean.class,false)
                || !env.getProperty("app.rag.es.index-enabled",Boolean.class,false)
                || !env.getProperty("app.rag.es.fail-fast",Boolean.class,false))
            throw new IllegalStateException("INDEX_STORAGE_CONFIG");
        String partition=env.getRequiredProperty("app.rag.v9.partition");
        var store=new CatalogStore.Redis(redis,env.getProperty("app.rag.v9.prefix","v9:"),partition);
        var artifacts=new ObjectMapper().readValue(env.getRequiredProperty("app.rag.v9.artifacts"),GenerationSpec.Artifacts.class);
        GenerationSpec.from(splitter,limits,artifacts);
        return new ManagedEvidenceWorker(store,partition,env.getRequiredProperty("app.rag.v9.source-type"),
                artifacts,jobs,sources,splitter,limits,documents,authz,
                S3EvidenceObjects.writer(client,env.getRequiredProperty("app.rag.v9.bucket")),Clock.systemUTC());
    }
}
