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

    /** 只初始化脚本生成的本轮临时库，不依赖测试类执行顺序。 */
    static JdbcIngestionJobStore isolatedJobs() {
        String url=System.getenv("MP_INGEST_TEST_DB_URL");
        assertTrue(url.startsWith("jdbc:mysql://127.0.0.1:") && url.contains("/lc4j_mp_it_"));
        assertTrue(System.getenv("V9_AUTH_URL").matches("http://127[.]0[.]0[.]1:[0-9]+"));
        var db=new DriverManagerDataSource(url,System.getenv("MP_TEST_DB_USER"),System.getenv("MP_TEST_DB_PASSWORD"));
        SchemaMigrationRunner.migrate(db,SchemaName.KNOWLEDGE_INGESTION);
        var jobs=new JdbcIngestionJobStore(db,new ObjectMapper());
        // 隔离库由脚本按次生成，其他准入测试可能已绑定不同配额。
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(db);
        jdbc.update("UPDATE KNOWLEDGE_INGESTION_ADMISSION SET GLOBAL_LIMIT=NULL,TENANT_LIMIT=NULL WHERE GUARD_ID=1");
        return jobs;
    }

    @Test @EnabledIfEnvironmentVariable(named="V9_QDRANT_PORT",matches="[0-9]+")
    void submitIndexRetrieveAndRevoke() throws Exception {
        var jobs=isolatedJobs();
        var quota = new IngestionJobProperties();
        quota.setTenantConcurrency(2);
        var authz=new RealKnowledgeAuthz(new com.lrj.authz.sdk.RemoteAuthzEngine(
                System.getenv("V9_AUTH_URL"),System.getenv("AUTHZ_SERVER_TOKEN")),AuthzMode.ENFORCE);
        // 实际 IAM 中先建立带下划线的局部编号，另一种拆分不得读、分享或清除该关系。
        authz.onDocumentCreated("unit","a_manual","staff","sales");
        assertTrue(authz.checkDocument("unit","staff","a_manual","edit"));
        assertThrows(IllegalArgumentException.class,()->authz.checkDocument("unit_a","staff","manual","view"));
        assertThrows(IllegalArgumentException.class,()->authz.grantDocumentViewer("unit_a","manual","unrelated"));
        assertThrows(IllegalArgumentException.class,()->authz.onDocumentDeleted("unit_a","manual"));
        assertFalse(authz.checkDocument("unit","unrelated","a_manual","view"));
        assertEquals(Set.of("a_manual"),authz.filterReadable("unit","staff",Set.of("a_manual")));
        authz.onDocumentDeleted("unit","a_manual");
        assertFalse(authz.checkDocument("unit","staff","a_manual","edit"));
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
        GenerationStores routed=null;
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
            String second=bucket+"-g2";
            manager.ensureCollection(second,64);
            var bindings=List.of(new GenerationStores.Binding("G1",route.spec().fingerprint(),
                    route.spec().space().id(),64,bucket,bucket),new GenerationStores.Binding("G2",route.spec().fingerprint(),
                    route.spec().space().id(),64,second,second));
            routed=new GenerationStores(redis,manager,props,authz,"A",prefix,
                    new ObjectMapper().writeValueAsString(bindings),new ObjectMapper().writeValueAsString(artifacts),1.0);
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
                var sinks=new DefaultIngestionSinkProcessor((tenant,dim)->{ throw new AssertionError("legacy vector write"); },model,
                        new ElasticsearchSegmentIndexer(es,props),null,authz,docs);
                sinks.setEvidenceWorker(evidence);
                sinks.setGenerationStores(routed);
                try(var worker=new IngestionJobWorker(jobs,prepare,sinks,new NoopIngestionTaskLifecycle(),
                        clock,quota,snapshots)) {
                    assertTrue(worker.process("A",job.jobId()));
                }
            }
            var saved=jobs.find("A",job.jobId()).orElseThrow();
            assertEquals(IngestionStatus.READY,saved.status(),()->saved.sinks()+" "+saved.error());
            var audit=new LegacyInventory("A",store,docs,jobs,objects);
            var report=audit.inspect();
            assertEquals(1,report.verifiedSources());
            assertEquals(0,report.inconsistent());
            assertEquals(0,report.status().pending());
            assertEquals(report,audit.inspect());
            if (Boolean.getBoolean("v9.export.synthetic"))
                new ObjectMapper().writeValue(java.nio.file.Path.of("target","v9-inventory.json").toFile(),report);
            assertEquals(job.jobId(),api.submitStream(request,new ByteArrayInputStream(bytes),bytes.length).jobId());
            var projection=catalog.visible(route.view(),"managed");
            assertEquals(projection.artifact(),es.search("A",null,"退货",5).getFirst().sourceMetadata().get("v9_artifact"));
            assertTrue(es.search("B",null,"退货",5).isEmpty());
            var search=new KnowledgeQueryService(vectors,model,new KeywordSearchService(
                    new DocumentMirror(),new SimpleKeywordTokenizer()),5,0,false,5);
            search.setKnowledgeAuthz(authz);
            search.setGenerationStores(routed);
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
            // 第二套物理索引从已校验的原件和绑定快照重建。不给读者授权写入权，也不重发所有者关系。
            TenantContext.set(new TenantContext.Tenant("A","owner",Set.of("ingest")));
            assertTrue(authz.checkDocument("A","owner","managed","edit"));
            var frozenCopy=snapshots.load(saved,saved.preparation());
            EvidencePlan plan;
            try (var parser=new ChunkingPreview(limits);var original=objects.open("A",saved.source())) {
                var raw=original.readNBytes(bytes.length+1);
                assertArrayEquals(bytes,raw);
                var policy=registry.resolve("policy",digest).policy();
                plan=splitter.planTables(parser.inspect(new ByteArrayInputStream(raw),saved.displayName()),
                        policy,route.spec(),new IngestionModelWork(new IngestionResourceProperties(),()->{}));
            }
            assertEquals(frozenCopy.segments().stream().map(segment->segment.text()).toList(),
                    plan.chunks().stream().map(chunk->chunk.text()).toList());
            // 复用真实 MySQL、登记和 S3 原件，在独立的无路由目录模拟待接管分区。
            String legacyPrefix = prefix + "legacy:";
            var legacy = new CatalogStore.Redis(redis, legacyPrefix, "A");
            var templates = new TableTemplateRegistry(legacy, "A", (p,t,a) ->
                    a == TableTemplateRegistry.Action.SUBMIT ? "writer" : "reviewer", clock);
            templates.submit("policy", 1, new TableTemplateRegistry.Definition(List.of(), List.of()));
            templates.review("policy", 1, digest, TableTemplateRegistry.Decision.APPROVE);
            var env = new org.springframework.mock.env.MockEnvironment()
                    .withProperty("app.rag.v9.partition", "A").withProperty("app.rag.v9.source-type", "policy")
                    .withProperty("app.rag.v9.admin-token", h).withProperty("app.rag.v9.prefix", legacyPrefix)
                    .withProperty("app.rag.v9.artifacts", new ObjectMapper().writeValueAsString(artifacts))
                    .withProperty("app.rag.registry.store", "redis")
                    .withProperty("app.rag.runtime.legacy-write-enabled", "false");
            var admin = new EvidenceAdminController(redis, env, docs, splitter, limits, jobs, objects);
            var preview = new EvidenceAdminController.StageRequest(false, null);
            var prior = TenantContext.captureRaw();
            assertEquals(403, admin.stage(h, preview).getStatusCode().value());
            TenantContext.set(new TenantContext.Tenant("A", "maintainer",
                    Set.of("ingest", "v9.generation.inventory", "v9.generation.bootstrap")));
            try {
                var dry = (LegacyBootstrap.Plan) admin.stage(h, preview).getBody();
                assertNotNull(dry);
                assertNull(legacy.read(LegacyBootstrap.MARKER));
                var apply = new EvidenceAdminController.StageRequest(true, dry.digest());
                assertEquals(403, admin.stage(h, apply).getStatusCode().value());
                env.setProperty("app.rag.v9.bootstrap-ticket", "integration");
                env.setProperty("app.rag.v9.bootstrap-approved-digest", dry.digest());
                var staged = (LegacyBootstrap.Plan) admin.stage(h, apply).getBody();
                assertNotNull(staged);
                assertEquals("STAGED", staged.state());
                assertEquals(staged, admin.stage(h, apply).getBody());
                var builder = new LegacyBootstrap(legacy, new LegacyInventory("A",legacy,docs,jobs,objects),
                        "A", route.spec(), templates.resolve("policy", digest).conditions());
                String zero=bucket+"-g0";
                manager.ensureCollection(zero,64);
                var zeroProps=new EsRagProperties();
                zeroProps.setEnabled(true);
                zeroProps.setFailFast(true);
                zeroProps.setIndexName(zero);
                zeroProps.setUris(props.getUris());
                var binding=new GenerationStores.Binding("G0",route.spec().fingerprint(),
                        route.spec().space().id(),64,zero,zero);
                try (var index=new ElasticsearchEsGateway(zeroProps)) {
                    index.ensureIndex();
                    try (var initial=new GenerationStores(legacy,"A",manager,zeroProps,authz,1.0,binding)) {
                        var projector=new SourceProjector(jobs,objects,docs,authz,templates,"policy",artifacts,
                                splitter,limits,new IngestionResourceProperties(),model,initial,S3EvidenceObjects.writer(s3,bucket));
                        builder.build(staged.digest(),projector);
                        assertNull(legacy.read("route"));
                        assertTrue(legacy.documents().isEmpty());
                        var vectorStore=manager.buildStore(zero);
                        var query=dev.langchain4j.store.embedding.EmbeddingSearchRequest.builder()
                                .queryEmbedding(model.embed(text).content()).maxResults(1).build();
                        java.util.function.Predicate<ProjectionCatalog.Projection> verify=item->{
                            var match=vectorStore.search(query).matches().getFirst().embedded();
                            return authz.checkDocument("A","reader",item.document(),"view")
                                    && text.equals(match.text()) && item.artifact().equals(match.metadata().getString("v9_artifact"))
                                    && item.artifact().equals(index.search("A",null,"退货",1).getFirst().sourceMetadata().get("v9_artifact"));
                        };
                        String checked=builder.inspect(dry.digest(),verify);
                        var acceptance=new LegacyBootstrap.Acceptance(dry.digest(),checked,
                                GenerationSpec.hash(List.of(checked,text,"reader")),"reviewer",legacy.nowMillis()+60000);
                        String activated=builder.activate(acceptance,"activateG0",verify);
                        assertEquals(activated,builder.activate(acceptance,"activateG0",verify));
                        var view=initial.capture("A");
                        assertEquals(1,view.epoch());
                        var firstCatalog=new ProjectionCatalog(legacy,"A");
                        var hit=firstCatalog.visible(view,"managed");
                        var selection=firstCatalog.evidence(view,hit.identity(),List.of(0),
                                S3EvidenceObjects.reader(s3,bucket),id->authz.checkDocument("A","reader","managed","view"),16384,128);
                        assertEquals(text,selection.groups().getFirst().entries().getFirst().text());
                    }
                }
                if (Boolean.getBoolean("v9.export.synthetic"))
                    new ObjectMapper().writeValue(java.nio.file.Path.of("target","v9-bootstrap.json").toFile(),
                            List.of(dry, staged));
            } finally {
                TenantContext.set(prior);
            }
            var active=catalog.current();
            var doc=new ProjectionCatalog.Document("managed",1,projection.revision(),active.sequence(),false);
            var candidate=new GenerationRoute("A","G2",2,0,active.sequence(),GenerationRoute.Gate.OPEN,false,route.spec());
            env.setProperty("app.rag.v9.prefix",prefix);
            env.setProperty("app.rag.v9.bucket",bucket);
            env.setProperty("app.rag.v9.rebuild.run","roundtrip");
            env.setProperty("app.rag.v9.rebuild.epoch","1");
            env.setProperty("app.rag.v9.rebuild.source","G1");
            env.setProperty("app.rag.v9.rebuild.target","G2");
            env.setProperty("app.rag.v9.rebuild.profile",route.spec().fingerprint());
            var background = new GenerationRebuildPage(redis,jobs,quota,objects,splitter,limits,docs,authz,
                    new IngestionResourceProperties(),model,routed,s3,env);
            var targetVectors=manager.buildStore(second);
            var targetProps=new EsRagProperties();
            targetProps.setEnabled(true);
            targetProps.setFailFast(true);
            targetProps.setIndexName(second);
            targetProps.setUris(props.getUris());
            try (var targetEs=new ElasticsearchEsGateway(targetProps)) {
                targetEs.ensureIndex();
                // 超长 keyword 值只拒绝第二项，真实部分成功不能变成可见投影。
                var valid=new EsSegmentDocument("A","managed","policy.txt",null,"0","1",text,1,Map.of("v9_artifact","partial"));
                var invalid=new EsSegmentDocument("A","invalid","x".repeat(40000),null,"0","1",text,1,Map.of("v9_artifact","partial"));
                assertThrows(IllegalStateException.class,()->targetEs.bulkUpsert(List.of(valid,invalid)));
                assertEquals(0,catalog.builds("G2"));
                assertEquals(projection,catalog.visible(route.view(),"managed"));
                assertEquals(1,targetEs.search("A",null,"退货",5).size());
                var resumed = new GenerationBuildService(new CatalogStore.Redis(redis,prefix,"A"),"A","G2",route.spec());
                var metrics = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
                background.observe(metrics,io.micrometer.observation.ObservationRegistry.create());
                var occupied = jobs.acquireBuild("A",quota).orElseThrow();
                try {
                    background.run();
                    assertEquals(0,resumed.status().fence());
                    assertEquals(1d,metrics.get("rag.generation.scanning").gauge().value());
                    assertEquals(1,metrics.get("rag.projection.stage").tag("outcome","waiting").timer().count());
                } finally { assertTrue(jobs.releaseBuild(occupied)); }
                background.run();
                var progress = resumed.status();
                assertEquals(0d,metrics.get("rag.generation.scanning").gauge().value());
                assertEquals(0d,metrics.get("rag.generation.lag").gauge().value());
                assertEquals(1,metrics.get("rag.projection.stage").tag("outcome","built").timer().count());
                background.run();
                assertEquals(progress,resumed.status());
                assertEquals(GenerationBuildService.Phase.REPLAY,progress.phase());
                assertTrue(progress.idle());
                assertEquals(active.sequence(),progress.applied());
                String replica = catalog.checked(candidate,doc).artifact();
                assertNotEquals(projection.artifact(),replica);
                assertEquals(active,catalog.current());
                var targetSearch=new KnowledgeQueryService(targetVectors,model,new KeywordSearchService(
                        new DocumentMirror(),new SimpleKeywordTokenizer()),5,0,false,5);
                targetSearch.setKnowledgeAuthz(authz);
                targetSearch.setDocumentRegistry(docs);
                var targetController=new EvidenceReadController(targetSearch,authz,docs,redis,
                        S3EvidenceObjects.reader(s3,bucket),prefix,h);
                assertEquals(replica,targetEs.search("A",null,"退货",5).getFirst().sourceMetadata().get("v9_artifact"));
                assertEquals(replica,targetSearch.query(text,5,0d,null,null).hits().getFirst().sourceMetadata().get("v9_artifact"));
                assertEquals(1,catalog.builds("G2"));
                TenantContext.set(new TenantContext.Tenant("A","reader",Set.of("chat")));
                assertEquals(422,targetController.query(h,input).getStatusCode().value());
                // 期望位置由固定原件独立指定，不用任一检索结果生成标注。
                var vector=new ArrayList<Float>();
                for (float value:model.embed(text).content().vector()) vector.add(value);
                var line=new ParsedDocument.Location(null,null,null,null,null,null,null,1,1);
                var gold=new EvidenceArchive.Entry(0,0,text.length(),line,null,null,text);
                var sample=new GenerationComparison.Sample(vector,"managed",List.of(gold));
                var manifest=new GenerationComparison.Manifest("A","reader","roundtrip","G1","G2",1,1,
                        route.spec().fingerprint(),candidate.spec().fingerprint(),Map.of("managed",doc),List.of(sample));
                var meters=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
                var compare=new GenerationComparison(resumed,routed,authz,docs,S3EvidenceObjects.reader(s3,bucket),
                        meters,manifest.digest(),clock);
                var deadline=clock.instant().plusSeconds(30);
                assertThrows(IllegalStateException.class,()->compare.shadow(manifest,deadline));
                TenantContext.set(new TenantContext.Tenant("A","reader",Set.of("chat","v9.generation.shadow")));
                assertThrows(IllegalStateException.class,()->compare.shadow(manifest,Instant.EPOCH));
                var reportShadow=compare.shadow(manifest,deadline);
                assertEquals(1d,reportShadow.active().evidenceRecall3());
                assertEquals(reportShadow.active(),reportShadow.candidate());
                assertEquals(0,reportShadow.missing());
                assertEquals("HOLD",reportShadow.productionDecision());
                assertEquals(reportShadow,compare.shadow(manifest,deadline));
                var wrong=new EvidenceArchive.Entry(0,0,text.length(),
                        new ParsedDocument.Location(2,null,null,null,null,null,null,1,1),null,null,text);
                var wrongPlan=new GenerationComparison.Manifest("A","reader","roundtrip","G1","G2",1,1,
                        route.spec().fingerprint(),candidate.spec().fingerprint(),Map.of("managed",doc),
                        List.of(new GenerationComparison.Sample(vector,"managed",List.of(wrong))));
                assertThrows(IllegalStateException.class,()->compare.shadow(wrongPlan,deadline));
                var negative=new GenerationComparison(resumed,routed,authz,docs,S3EvidenceObjects.reader(s3,bucket),
                        meters,wrongPlan.digest(),clock).shadow(wrongPlan,deadline);
                assertEquals(1,negative.missing());
                assertEquals(0d,negative.candidate().evidenceRecall3());
                assertEquals(1d,negative.candidate().documentRecall3());
                if (Boolean.getBoolean("v9.export.synthetic"))
                    new ObjectMapper().writeValue(java.nio.file.Path.of("target","v9-shadow.json").toFile(),reportShadow);
                authz.revokeDocumentViewer("A","managed","reader");
                assertThrows(IllegalStateException.class,()->compare.shadow(manifest,deadline));
                authz.grantDocumentViewer("A","managed","reader");
                assertEquals(active,catalog.current());
                assertEquals(progress,resumed.status());
                TenantContext.set(new TenantContext.Tenant("A","reader",Set.of("chat")));
                switchGeneration(store,catalog,doc,"G2",replica,authz,h);
                assertThrows(IllegalStateException.class,()->compare.shadow(manifest,deadline));
                assertThrows(IllegalStateException.class,() ->
                        new GenerationBuildService(store,"A","G1",route.spec()).create("reuse"));
                assertEquals(409,controller.verify(h,result.proof()).getStatusCode().value());
                assertEquals(replica,search.query(text,5,0d,null,null).hits().getFirst().sourceMetadata().get("v9_artifact"));
                var secondRead=Objects.requireNonNull(controller.query(h,input).getBody());
                assertEquals(text,secondRead.groups().getFirst().entries().getFirst().text());
                env.setProperty("app.rag.v9.rebuild.reverse","true");
                env.setProperty("app.rag.v9.rebuild.run","return");
                env.setProperty("app.rag.v9.rebuild.source","G2");
                env.setProperty("app.rag.v9.rebuild.target","G1");
                env.setProperty("app.rag.v9.rebuild.epoch","2");
                new GenerationRebuildPage(redis,jobs,quota,objects,splitter,limits,docs,authz,
                        new IngestionResourceProperties(),model,routed,s3,env).run();
                assertEquals(1,new GenerationBuildService(store,"A","G1",route.spec()).status().base());
                switchGeneration(store,catalog,doc,"G1",projection.artifact(),authz,h);
                assertEquals(409,controller.verify(h,secondRead.proof()).getStatusCode().value());
                assertEquals(projection.artifact(),search.query(text,5,0d,null,null).hits().getFirst().sourceMetadata().get("v9_artifact"));
                assertEquals(422,targetController.query(h,input).getStatusCode().value());
                assertEquals(409,controller.verify(h,result.proof()).getStatusCode().value());
                assertEquals(3,catalog.current().epoch());
                assertEquals(1,catalog.current().sequence());
                assertEquals(saved.revision(),jobs.find("A",job.jobId()).orElseThrow().revision());
            }
            var restored=Objects.requireNonNull(controller.query(h,input).getBody());
            assertEquals(204,controller.verify(h,restored.proof()).getStatusCode().value());
            authz.revokeDocumentViewer("A","managed","reader");
            assertEquals(409,controller.verify(h,restored.proof()).getStatusCode().value());
            assertEquals(409,controller.verify(h,result.proof()).getStatusCode().value());
            assertEquals(422,controller.query(h,input).getStatusCode().value());
        } finally {
            if (routed!=null) routed.close();
            TenantContext.clear();
            conn.destroy();
        }
    }

    private void switchGeneration(CatalogStore store,ProjectionCatalog catalog,ProjectionCatalog.Document doc,
                                  String target,String artifact,KnowledgeAuthz authz,String digest) {
        var active=catalog.current();
        var draining=active.transition(GenerationRoute.Gate.DRAINING);
        var frozen=draining.transition(GenerationRoute.Gate.FROZEN);
        catalog.move(active,draining,"drain"+target,digest);
        catalog.move(draining,frozen,"freeze"+target,digest);
        var next=frozen.activate(frozen,doc.sequence(),target,frozen.spec());
        var proof=MigrationAudit.verify(store,frozen,next,0,List.of(),List.of(doc),Map.of(doc.id(),artifact),
                item->authz.checkDocument("A","reader",item.document(),"view"),
                Clock.systemUTC(),Instant.now().plusSeconds(60));
        catalog.seal(proof,"seal"+target,digest);
        catalog.activate(proof,"activate"+target,digest);
    }
}
