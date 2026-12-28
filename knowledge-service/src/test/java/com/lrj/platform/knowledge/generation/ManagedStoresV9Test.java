package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.*;
import com.lrj.platform.knowledge.authz.*;
import com.lrj.platform.knowledge.es.*;
import com.lrj.platform.knowledge.evidence.*;
import com.lrj.platform.knowledge.hybrid.*;
import com.lrj.platform.knowledge.ingest.NoopContextualEnricher;
import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.*;
import com.lrj.platform.knowledge.store.QdrantClientCollectionManager;
import com.lrj.platform.migrations.*;
import com.lrj.platform.protocol.knowledge.*;
import com.lrj.platform.security.TenantContext;
import io.qdrant.client.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import software.amazon.awssdk.auth.credentials.*;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 仅使用演练脚本创建的回环服务，原件、索引和授权均不指向共享环境。 */
class ManagedStoresV9Test {
    private static int port(String key) { return Integer.parseInt(System.getenv(key)); }

    @Test @EnabledIfEnvironmentVariable(named="V9_QDRANT_PORT",matches="[0-9]+")
    void submitIndexRetrieveAndRevoke() throws Exception {
        String url=System.getenv("MP_INGEST_TEST_DB_URL");
        assertTrue(url.startsWith("jdbc:mysql://127.0.0.1:") && url.contains("/lc4j_mp_it_"));
        assertTrue(System.getenv("V9_AUTH_URL").matches("http://127[.]0[.]0[.]1:[0-9]+"));
        var db=new DriverManagerDataSource(url,System.getenv("MP_TEST_DB_USER"),System.getenv("MP_TEST_DB_PASSWORD"));
        SchemaMigrationRunner.migrate(db,SchemaName.KNOWLEDGE_INGESTION);
        var jobs=new JdbcIngestionJobStore(db,new ObjectMapper());
        var authz=new RealKnowledgeAuthz(new com.lrj.authz.sdk.RemoteAuthzEngine(
                System.getenv("V9_AUTH_URL"),System.getenv("AUTHZ_SERVER_TOKEN")),AuthzMode.ENFORCE);
        var conn=new LettuceConnectionFactory("127.0.0.1",port("V9_REDIS_PORT"));
        conn.afterPropertiesSet();
        var redis=new StringRedisTemplate(conn);
        var docs=new RedisDocumentRegistry(redis,new ObjectMapper());
        var props=new EsRagProperties();
        props.setEnabled(true);
        props.setFailFast(true);
        props.setUris("http://127.0.0.1:"+port("V9_ES_PORT"));
        String bucket="managed-"+UUID.randomUUID(), prefix=bucket+":", h="1".repeat(64);
        props.setIndexName(bucket);
        var creds=AwsBasicCredentials.create(System.getenv("V9_MINIO_USER"),System.getenv("V9_MINIO_PASSWORD"));
        try (var es=new ElasticsearchEsGateway(props);
             var q=new QdrantClient(QdrantGrpcClient.newBuilder("127.0.0.1",port("V9_QDRANT_PORT"),false).build());
             var s3=S3Client.builder().forcePathStyle(true).region(Region.US_EAST_1)
                     .endpointOverride(URI.create("http://127.0.0.1:"+port("V9_MINIO_PORT")))
                     .credentialsProvider(StaticCredentialsProvider.create(creds)).build()) {
            s3.createBucket(r->r.bucket(bucket));
            es.ensureIndex();
            var manager=new QdrantClientCollectionManager(q,"text",Duration.ofSeconds(10),true);
            manager.ensureCollection(bucket,64);
            var vectors=manager.buildStore(bucket);
            var model=new KnowledgeEmbeddingConfig.HashEmbeddingModel();
            var objects=new S3DocumentSourceStore(s3,bucket,"sources");
            var clock=Clock.systemUTC();
            var store=new CatalogStore.Redis(redis,prefix,"A");
            var registry=new TableTemplateRegistry(store,"A",(p,t,a)->
                    a==TableTemplateRegistry.Action.SUBMIT?"writer":"reviewer",clock);
            String digest=registry.submit("policy",1,new TableTemplateRegistry.Definition(List.of(),List.of())).digest();
            registry.review("policy",1,digest,TableTemplateRegistry.Decision.APPROVE);
            var splitter=new DocumentSplitterFactory("recursive","chars",120,2,0,null,"recursive",120,0,1,95,120,0,null);
            var limits=new DocumentParsingProperties();
            var artifacts=new GenerationSpec.Artifacts(h,h,h,h,digest,h,h,
                    new GenerationSpec.Space("hash",h,h,h,"q","d",64,true,"cosine"));
            var route=new GenerationRoute("A","G1",1,0,0,GenerationRoute.Gate.OPEN,false,
                    GenerationSpec.from(splitter,limits,artifacts));
            var catalog=new ProjectionCatalog(store,"A");
            catalog.initialize(route,"init",h);
            var api=new IngestionSubmissionService(objects,jobs,docs,authz,clock,Set.of(IngestionSink.VECTOR,
                    IngestionSink.ELASTICSEARCH,IngestionSink.REGISTRY,IngestionSink.AUTHORIZATION));
            api.setAdmission(new ManagedAdmission(store,"A"));
            var request=new IngestionSubmissionService.SubmitRequest("managed","A","owner",Set.of("ingest"),
                    "sales","trace","managed","policy.txt",null,1,"text/plain");
            String text="退货期限为七天。";
            byte[] bytes=text.getBytes(StandardCharsets.UTF_8);
            var job=api.submitStream(request,new ByteArrayInputStream(bytes),bytes.length);
            var snapshots=new ObjectStorageIngestionPreparedStore(new S3DocumentSourceStore(s3,bucket,"prepared"),
                    new ObjectMapper(),new IngestionPreparedProperties(),Map.of("mode","managed"));
            try (var evidence=new ManagedEvidenceWorker(store,"A","policy",artifacts,jobs,objects,splitter,limits,
                    docs,authz,S3EvidenceObjects.writer(s3,bucket),clock);
                 var extractor=new DocumentTextExtractor(limits)) {
                var prepare=new DefaultIngestionDocumentPreparer(objects,extractor,splitter,
                        new NoopContextualEnricher(),model,null,clock);
                prepare.setEvidenceWorker(evidence);
                var sinks=new DefaultIngestionSinkProcessor((tenant,dim)->vectors,model,
                        new ElasticsearchSegmentIndexer(es,props),null,authz,docs);
                sinks.setEvidenceWorker(evidence);
                try(var worker=new IngestionJobWorker(jobs,prepare,sinks,new NoopIngestionTaskLifecycle(),
                        clock,new IngestionJobProperties(),snapshots)) {
                    assertTrue(worker.process("A",job.jobId()));
                }
            }
            var saved=jobs.find("A",job.jobId()).orElseThrow();
            assertEquals(IngestionStatus.READY,saved.status(),()->saved.sinks()+" "+saved.error());
            assertEquals(job.jobId(),api.submitStream(request,new ByteArrayInputStream(bytes),bytes.length).jobId());
            var projection=catalog.visible(route.view(),"managed");
            assertEquals(projection.artifact(),es.search("A",null,"退货",5).getFirst().sourceMetadata().get("v9_artifact"));
            assertTrue(es.search("B",null,"退货",5).isEmpty());
            var search=new KnowledgeQueryService(vectors,model,new KeywordSearchService(
                    new DocumentMirror(),new SimpleKeywordTokenizer()),5,0,false,5);
            search.setKnowledgeAuthz(authz);
            search.setDocumentRegistry(docs);
            var controller=new EvidenceReadController(search,authz,docs,redis,S3EvidenceObjects.reader(s3,bucket),prefix,h);
            TenantContext.set(new TenantContext.Tenant("A","reader",Set.of("chat")));
            var input=new KnowledgeQueryRequest(text,null,null,null,null,null,true);
            assertEquals(422,controller.query(h,input).getStatusCode().value());
            authz.grantDocumentViewer("A","managed","reader");
            var response=controller.query(h,input);
            assertEquals(200,response.getStatusCode().value());
            var result=Objects.requireNonNull(response.getBody());
            assertEquals(text,result.groups().getFirst().entries().getFirst().text());
            assertEquals(204,controller.verify(h,result.proof()).getStatusCode().value());
            authz.revokeDocumentViewer("A","managed","reader");
            assertEquals(409,controller.verify(h,result.proof()).getStatusCode().value());
            assertEquals(422,controller.query(h,input).getStatusCode().value());
        } finally {
            TenantContext.clear();
            conn.destroy();
        }
    }
}
