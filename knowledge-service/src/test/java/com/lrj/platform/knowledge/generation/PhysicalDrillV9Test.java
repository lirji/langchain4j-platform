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

import com.lrj.platform.knowledge.search.RetrievalRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.filter.Filter;
import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static com.lrj.platform.knowledge.generation.GenerationRoute.Gate.*;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;

/** 真实外部存储的闭环。仅使用脚本独享的回环服务和合成原件。 */
@EnabledIfEnvironmentVariable(named="V9_QDRANT_PORT",matches="[0-9]+")
class PhysicalDrillV9Test {
    private static final String TENANT="drill";
    private static final String H="1".repeat(64);
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String POLICY="售后服务期限为三十天。";
    private final List<Document> events=new ArrayList<>();
    private final Map<String,String> live=new TreeMap<>();
    private final List<Long> applied=new ArrayList<>();
    private final List<Map<String,Object>> hybrid=new ArrayList<>();
    private final Map<String,GenerationRoute> untouched=new TreeMap<>();
    private final Clock clock=Clock.systemUTC();
    private final String bucket="physical-"+UUID.randomUUID();
    private final String prefix=bucket+":";
    private final IngestionResourceProperties resources=new IngestionResourceProperties();
    private final IngestionJobProperties quota=new IngestionJobProperties();
    private final DocumentParsingProperties parsing=new DocumentParsingProperties();
    private final DocumentSplitterFactory splitter=new DocumentSplitterFactory("recursive","chars",120,2,0,null,"recursive",120,0,1,95,120,0,null);
    private final KnowledgeEmbeddingConfig.HashEmbeddingModel model=new KnowledgeEmbeddingConfig.HashEmbeddingModel();
    private JdbcIngestionJobStore jobs;
    private CatalogStore store;
    private ProjectionCatalog catalog;
    private DocumentRegistry docs;
    private S3DocumentSourceStore sources;
    private KnowledgeAuthz auth;
    private GenerationSpec spec;
    private GenerationSpec.Artifacts artifacts;
    private GenerationStores routes;
    private SourceProjector projector;
    private IngestionSubmissionService api;
    private IngestionJobWorker worker;
    private ManagedRetirement retirement;
    private EvidenceReadController evidence;
    private EvidenceArchive.Reader reader;
    private StringRedisTemplate redis;
    private S3Client s3;
    private RecoveryExercise recovery;

    private static int port(String key) { return Integer.parseInt(System.getenv(key)); }

    @Test void realDeltasRollbackAndRecovery() throws Exception {
        jobs=ManagedStoresV9Test.isolatedJobs();
        quota.setTenantConcurrency(2);
        var conn=new LettuceConnectionFactory("127.0.0.1",port("V9_REDIS_PORT"));
        conn.afterPropertiesSet();
        var previous=TenantContext.captureRaw();
        var creds=AwsBasicCredentials.create(System.getenv("V9_MINIO_USER"),System.getenv("V9_MINIO_PASSWORD"));
        try (var q=new QdrantClient(QdrantGrpcClient.newBuilder("127.0.0.1",port("V9_QDRANT_PORT"),false).build());
             var client=S3Client.builder().forcePathStyle(true).region(Region.US_EAST_1)
                     .endpointOverride(URI.create("http://127.0.0.1:"+port("V9_MINIO_PORT")))
                     .credentialsProvider(StaticCredentialsProvider.create(creds)).build()) {
            s3=client;
            redis=new StringRedisTemplate(conn);
            docs=new RedisDocumentRegistry(redis,JSON);
            store=new CatalogStore.Redis(redis,prefix,TENANT);
            catalog=new ProjectionCatalog(store,TENANT);
            auth=new RealKnowledgeAuthz(new com.lrj.authz.sdk.RemoteAuthzEngine(
                    System.getenv("V9_AUTH_URL"),System.getenv("AUTHZ_SERVER_TOKEN")));
            retirement=new ManagedRetirement(store,TENANT,docs,jobs,auth,clock);
            s3.createBucket(r->r.bucket(bucket));
            sources=new S3DocumentSourceStore(s3,bucket,"sources");
            reader=S3EvidenceObjects.reader(s3,bucket);
            var templates=new TableTemplateRegistry(store,TENANT,(p,t,a)->
                    a==TableTemplateRegistry.Action.SUBMIT ? "writer":"reviewer",clock);
            String digest=templates.submit("policy",1,new TableTemplateRegistry.Definition(List.of(),List.of())).digest();
            templates.review("policy",1,digest,TableTemplateRegistry.Decision.APPROVE);
            artifacts=new GenerationSpec.Artifacts(H,H,H,H,digest,H,H,
                    new GenerationSpec.Space("hash",H,H,H,"q","d",64,true,"cosine"));
            spec=GenerationSpec.from(splitter,parsing,artifacts);
            catalog.initialize(new GenerationRoute(TENANT,"G0",7,0,96,OPEN,false,spec),"init",H);
            for (String other:List.of("neighbor",PublicKb.TENANT_ID)) {
                var isolated=new ProjectionCatalog(new CatalogStore.Redis(redis,prefix,other),other);
                var route=new GenerationRoute(other,"own",3,2,0,OPEN,false,spec);
                isolated.initialize(route,"init",H);
                untouched.put(other,route);
            }
            var manager=new QdrantClientCollectionManager(q,"text",Duration.ofSeconds(10),true);
            var props=new EsRagProperties();
            props.setEnabled(true);
            props.setFailFast(true);
            props.setUris("http://127.0.0.1:"+port("V9_ES_PORT"));
            var bindings=new ArrayList<GenerationStores.Binding>();
            for (String name:List.of("G0","G1")) {
                String index=bucket+"-"+name.toLowerCase(Locale.ROOT);
                manager.ensureCollection(index,64);
                props.setIndexName(index);
                try (var es=new ElasticsearchEsGateway(props)) {
                    es.ensureIndex();
                    // 故意把邻租户和公共库的同编号反例放入本轮专用测试索引，查证两路都实际下推分区。
                    for (String other:untouched.keySet()) {
                        String text="隔离反例"+other+"售后服务期限为三十天。";
                        var meta=new dev.langchain4j.data.document.Metadata().put("tenantId",other).put("docId","d1")
                                .put("index","0").put("version","3").put("v9_artifact",H);
                        manager.buildStore(index).add(model.embed(text).content(),
                                dev.langchain4j.data.segment.TextSegment.from(text,meta));
                        es.bulkUpsert(List.of(new EsSegmentDocument(other,"d1","other",null,"0","3",text,
                                clock.millis(),Map.of("v9_artifact",H))));
                    }
                }
                bindings.add(new GenerationStores.Binding(name,spec.fingerprint(),spec.space().id(),64,index,index));
            }
            try (var stores=new GenerationStores(store,TENANT,manager,props,auth,1.0,bindings.toArray(GenerationStores.Binding[]::new));
                 var publisher=new ManagedEvidenceWorker(store,TENANT,"policy",artifacts,jobs,sources,splitter,parsing,
                         docs,auth,S3EvidenceObjects.writer(s3,bucket),clock);
                 var extractor=new DocumentTextExtractor(parsing)) {
                routes=stores;
                projector=new SourceProjector(jobs,sources,docs,auth,templates,"policy",artifacts,splitter,parsing,
                        resources,model,routes,S3EvidenceObjects.writer(s3,bucket));
                api=new IngestionSubmissionService(sources,jobs,docs,auth,clock,Set.of(IngestionSink.VECTOR,
                        IngestionSink.ELASTICSEARCH,IngestionSink.REGISTRY,IngestionSink.AUTHORIZATION));
                api.setAdmission(new ManagedAdmission(store,TENANT));
                var prepare=new DefaultIngestionDocumentPreparer(sources,extractor,splitter,new NoopContextualEnricher(),model,null,clock);
                prepare.setEvidenceWorker(publisher);
                var sinks=new DefaultIngestionSinkProcessor((tenant,dim)->{ throw new AssertionError("legacy vector write"); },
                        model,new NoopSegmentIndexer(),null,auth,docs);
                sinks.setEvidenceWorker(publisher);
                sinks.setGenerationStores(stores);
                var snapshots=new ObjectStorageIngestionPreparedStore(new S3DocumentSourceStore(s3,bucket,"prepared"),
                        JSON,new IngestionPreparedProperties(),Map.of("mode","managed"));
                try (var loop=new IngestionJobWorker(jobs,prepare,sinks,new NoopIngestionTaskLifecycle(),clock,quota,snapshots)) {
                    worker=loop;
                    var search=new KnowledgeQueryService(manager.buildStore(bindings.getFirst().collection()),model,
                            new KeywordSearchService(new DocumentMirror(),new SimpleKeywordTokenizer()),5,0,false,5);
                    search.setKnowledgeAuthz(auth);
                    search.setGenerationStores(stores);
                    search.setDocumentRegistry(docs);
                    evidence=new EvidenceReadController(search,auth,docs,redis,reader,prefix,H);
                    recovery=new RecoveryExercise(TENANT,(CatalogStore.Redis)store,redis,catalog,jobs,docs,sources,
                            auth,reader,s3,bucket,prefix,manager,props,bindings,model);
                    roundTrip();
                }
            }
        } finally { TenantContext.set(previous); conn.destroy(); }
    }

    private void actor(String user) {
        TenantContext.set(new TenantContext.Tenant(TENANT,user,"owner".equals(user)
                ? Set.of("ingest","chat") : Set.of("chat","v9.generation.shadow")));
    }

    private IngestionJob upload(String id,int version,String text) throws Exception {
        actor("owner");
        byte[] bytes=text.getBytes(StandardCharsets.UTF_8);
        var request=new IngestionSubmissionService.SubmitRequest(id+"-"+version,TENANT,"owner",Set.of("ingest"),
                "sales","trace",id,id+".txt",null,version,"text/plain");
        var job=api.submitStream(request,new ByteArrayInputStream(bytes),bytes.length);
        assertTrue(worker.process(TENANT,job.jobId()));
        var saved=jobs.find(TENANT,job.jobId()).orElseThrow();
        assertEquals(IngestionStatus.READY,saved.status(),()->saved.sinks()+" "+saved.error());
        var doc=new Document(id,version,TemplateIngestion.revisionOf(saved),97L+events.size(),false);
        assertEquals(doc,new ChangeReplay(store).current(id));
        events.add(doc);
        live.put(id,text);
        if (version==1) auth.grantDocumentViewer(TENANT,id,"reader");
        return saved;
    }

    private void delete(String id,int version) {
        actor("owner");
        var before=docs.get(TENANT,id).orElseThrow();
        var job=jobs.findByDocumentVersion(TENANT,id,version).orElseThrow();
        assertTrue(retirement.retire(TENANT,id,(long)version,before.uploadedAt()));
        assertTrue(retirement.retire(TENANT,id,(long)version,before.uploadedAt()));
        assertTrue(docs.get(TENANT,id).isEmpty());
        assertFalse(auth.checkDocument(TENANT,"reader",id,"view"));
        assertEquals(IngestionStatus.DELETED,jobs.find(TENANT,job.jobId()).orElseThrow().status());
        var tombstone=new Document(id,version,TemplateIngestion.revisionOf(job),97L+events.size(),true);
        assertEquals(tombstone,new ChangeReplay(store).current(id));
        events.add(tombstone);
        live.remove(id);
    }

    private SentenceEvidence cited(String id,String query) {
        actor("reader");
        var result=evidence.query(H,new KnowledgeQueryRequest(query,5,0d,null,List.of(id),null,true));
        assertEquals(200,result.getStatusCode().value());
        var body=Objects.requireNonNull(result.getBody());
        assertEquals(live.get(id),body.groups().getFirst().entries().getFirst().text());
        assertEquals(204,evidence.verify(H,body.proof()).getStatusCode().value());
        return body;
    }

    private void freeze() {
        var active=catalog.current();
        var drain=active.transition(DRAINING);
        catalog.move(active,drain,"drain"+active.epoch()+"_"+active.readFence(),H);
        catalog.move(drain,drain.transition(FROZEN),"freeze"+active.epoch()+"_"+active.readFence(),H);
    }

    /** 从固定文本和版本核验向量、全文、证据及权限；每个源必须实际命中。 */
    private Seal seal(String target) throws Exception {
        var frozen=catalog.current();
        var next=frozen.activate(frozen,frozen.sequence(),target,spec);
        // 维护核对不获取用户读视图，停读期间只允许按候选物理身份读取。
        var backend=routes.resolve(new GenerationRoute.ReadView(next.partition(),next.generation(),next.epoch(),
                next.readFence(),next.spec().fingerprint(),next.spec().space().id()),64);
        var inventory=new TreeMap<String,String>();
        for (var entry:live.entrySet()) {
            String id=entry.getKey(), text=entry.getValue();
            var doc=new ChangeReplay(store).current(id);
            var projection=catalog.checked(next,doc);
            assertPhysical(backend,doc,projection,text);
            inventory.put(id,projection.artifact());
        }
        var audit=MigrationAudit.verify(store,frozen,next,96,List.of(),events,inventory,
                p->auth.checkDocument(TENANT,"reader",p.document(),"view"),clock,clock.instant().plusSeconds(60));
        catalog.seal(audit,"seal"+next.sequence(),audit.manifest());
        return audit;
    }

    private void assertPhysical(GenerationStores.Target backend,Document doc,Projection projection,String text)
            throws Exception {
        verifyStores(backend,doc,projection,text,model,reader);
    }

    /** 恢复前后分别重查物理索引与逐句证据。 */
    static void verifyStores(GenerationStores.Target backend,Document doc,Projection projection,String text,
                             KnowledgeEmbeddingConfig.HashEmbeddingModel model,EvidenceArchive.Reader reader) throws Exception {
        String id=doc.id();
        String version=Long.toString(doc.version());
        var request=EmbeddingSearchRequest.builder().queryEmbedding(model.embed(text).content())
                .filter(Filter.and(metadataKey("tenantId").isEqualTo(TENANT),
                        Filter.and(metadataKey("docId").isEqualTo(id),metadataKey("version").isEqualTo(version))))
                .maxResults(4).minScore(0d).build();
        var matches=backend.vectors().search(request).matches();
        assertEquals(1,matches.size());
        assertEquals(text,matches.getFirst().embedded().text());
        String artifact=matches.getFirst().embedded().metadata().getString("v9_artifact");
        assertEquals(projection.artifact(),artifact);
        var keywords=backend.keyword().retrieve(new RetrievalRequest(text,List.of(text),TENANT,null,10,0d,null,Set.of(id)));
        assertEquals(1,keywords.stream().filter(hit->version.equals(hit.version())
                && artifact.equals(hit.sourceMetadata().get("v9_artifact")) && text.equals(hit.text())).count());
        var selection=EvidenceArchive.read(new EvidenceArchive.Published(projection.identity(),projection.evidenceRoot()),
                List.of(0),reader,ignored->{},16384,128);
        assertEquals(text,selection.groups().getFirst().entries().getFirst().text());
    }

    /** 固定检索真值来自原始输入。两路都走真实存储并执行原业务融合，不能复用任一路返回的排名。 */
    private void shadow(GenerationBuildService build,com.lrj.platform.knowledge.search.FusionStrategy strategy) throws Exception {
        actor("reader");
        var state=build.status();
        var route=catalog.current();
        var scope=new TreeMap<String,Document>();
        var samples=new ArrayList<GenerationComparison.Sample>();
        var queries=new ArrayList<String>();
        live.forEach((id,text)->{
            var vector=new ArrayList<Float>();
            for (float value:model.embed(text).content().vector()) vector.add(value);
            var line=new ParsedDocument.Location(null,null,null,null,null,null,null,1,1);
            var gold=new EvidenceArchive.Entry(0,0,text.length(),line,null,null,text);
            scope.put(id,new ChangeReplay(store).current(id));
            samples.add(new GenerationComparison.Sample(vector,id,List.of(gold)));
            queries.add(text);
        });
        var manifest=new GenerationComparison.Manifest(TENANT,"reader",state.run(),state.source(),state.target(),
                state.epoch(),state.applied(),state.sourceProfile(),state.profile(),scope,samples);
        var plan=new GenerationComparison.HybridPlan(manifest,queries,strategy,60,8);
        var meters=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try {
            var comparison=new GenerationComparison(build,routes,auth,docs,reader,meters,plan.digest(),clock);
            var until=clock.instant().plusSeconds(60);
            assertThrows(IllegalStateException.class,()->comparison.shadow(manifest,until));
            var report=comparison.shadow(plan,until);
            assertEquals(1d,report.candidate().evidenceRecall3());
            assertEquals(1d,report.active().documentMrr());
            assertEquals(1d,report.candidate().evidenceMrr());
            assertEquals(report.active(),report.candidate());
            assertEquals(0,report.regressions());
            assertEquals(0,report.missing());
            assertEquals("HOLD",report.productionDecision());
            var coverage=new TreeMap<String,Integer>();
            for (String side:List.of("active","candidate")) {
                for (String channel:List.of("vector","es")) {
                    var count=meters.get("rag.generation.shadow.source").tags("side",side,
                            "source",channel,"outcome","gold").counter().count();
                    assertEquals((double)samples.size(),count);
                    coverage.put(side+"_"+channel,(int)count);
                }
            }
            assertEquals(state,build.status());
            assertEquals(route,catalog.current());
            if (route.sequence()==103) {
                auth.revokeDocumentViewer(TENANT,"d1","reader");
                assertThrows(IllegalStateException.class,()->comparison.shadow(plan,until));
                auth.grantDocumentViewer(TENANT,"d1","reader");
            }
            hybrid.add(Map.of("sequence",route.sequence(),"strategy",strategy.name(),"coverage",coverage,"result",report));
        } finally { meters.close(); }
    }

    private void roundTrip() throws Exception {
        upload("d1",1,"售后服务期限为七天。");
        upload("d2",1,"旧采购方式为公开招标。");
        upload("d2",2,"旧采购方式为询价。");
        upload("d2",3,"采购方式为竞争性谈判。");
        var original=catalog.current();
        assertEquals(100,original.sequence());
        auth.grantDocumentViewer(TENANT,"d1","earlier");
        var first=cited("d1","售后服务");
        var forward=new GenerationBuildService(store,TENANT,"G1",spec);
        forward.create("forward");
        // 外部已写入旧版本。登记前让活动代覆盖同文档并删除另一份文档。
        var lease=forward.claim("early",120000);
        var old=new ChangeReplay(store).current("d1");
        var early=projector.prepare(old,new GenerationRoute.WriteTarget(TENANT,"G1",8,spec.fingerprint(),
                "forward",lease.fence(),GenerationRoute.Purpose.BUILD),()->forward.checkpoint(lease));
        upload("d1",2,"售后服务期限为十四天。");
        delete("d2",3);
        assertThrows(IllegalStateException.class,()->forward.advance(lease,old,null,early,projector.conditions()));
        assertEquals(100,forward.release(lease).applied());
        var scan=new ProjectionWorker(forward,projector);
        assertEquals(100,scan.page("scan",120000,8).applied());
        var outOfOrder=forward.claim("skip",120000);
        var later=new ChangeReplay(store).current("d2");
        assertThrows(IllegalStateException.class,()->forward.advance(outOfOrder,later,later,null,projector.conditions()));
        assertEquals(100,forward.release(outOfOrder).applied());
        assertEquals(102,scan.page("delta",120000,8).applied());
        upload("d3",1,"技术支持提供现场服务。");
        assertEquals(103,scan.page("new",120000,8).applied());
        actor("reader");
        assertEquals(409,evidence.verify(H,first.proof()).getStatusCode().value());
        auth.revokeDocumentViewer(TENANT,"d1","earlier");
        shadow(forward,com.lrj.platform.knowledge.search.FusionStrategy.RRF);
        var second=cited("d1","售后服务");
        freeze();
        var outbound=seal("G1");
        String activated=catalog.activate(outbound,"forwardCut",outbound.manifest());
        catalog=new ProjectionCatalog(new CatalogStore.Redis(redis,prefix,TENANT),TENANT);
        assertEquals(activated,catalog.activate(outbound,"forwardCut",outbound.manifest()));
        assertEquals(8,catalog.current().epoch());
        assertEquals(409,evidence.verify(H,second.proof()).getStatusCode().value());
        var third=cited("d1","售后服务");
        var reverse=new GenerationBuildService(store,TENANT,"G0",spec);
        applied.add(reverse.reverse("return","G1",8).applied());
        upload("d1",3,POLICY);
        delete("d3",1);
        String last="付款方式为银行转账。";
        var added=upload("d4",1,last);
        var back=new ProjectionWorker(reverse,projector);
        applied.add(back.page("two",120000,2).applied());
        // 只删除本轮测试桶内新建的合成原件。重建失败后必须保留原水位和可读活动代。
        sources.delete(TENANT,added.source());
        var failure=assertThrows(IllegalStateException.class,()->back.page("lost",120000,1));
        assertEquals("INDEX_BUILD_SOURCE",failure.getMessage());
        var broken=reverse.status();
        assertEquals(105,broken.applied());
        assertEquals("lost",broken.owner());
        reverse.release(broken);
        freeze();
        assertThrows(IllegalStateException.class,()->seal("G0"));
        assertEquals("G1",catalog.current().generation());
        cited("d1","售后服务");
        byte[] bytes=last.getBytes(StandardCharsets.UTF_8);
        var restored=sources.put(new DocumentSourceStore.PutSource(TENANT,"d4",1,"text/plain",bytes.length,
                added.source().contentHash(),new ByteArrayInputStream(bytes)));
        assertEquals(added.source(),restored);
        var origin=catalog.current();
        var emergency=origin.transition(SUSPENDED);
        catalog.move(origin,emergency,"emergencyStop",H);
        assertThrows(GenerationStores.Unavailable.class,()->routes.capture(TENANT));
        assertThrows(IllegalStateException.class,()->reverse.reverse("return","G1",8));
        var grant=new EmergencyRebuild(emergency,"G0",spec.fingerprint(),"emergency",true,
                "operator","safety",store.nowMillis()+180000);
        var resumed=GenerationBuildService.maintain(new CatalogStore.Redis(redis,prefix,TENANT),spec,grant);
        assertEquals(105,resumed.status().applied());
        assertThrows(IllegalStateException.class,()->reverse.claim("stale",120000));
        freeze();
        applied.add(new ProjectionWorker(resumed,projector).page("recover",120000,1).applied());
        shadow(resumed,com.lrj.platform.knowledge.search.FusionStrategy.WEIGHTED_MAX);
        var obsolete=seal("G0");
        var beforeDelete=recovery.snapshot();
        var beforeGrants="capture".equals(System.getenv("V9_COLD_PHASE"))
                ? ColdDrillSnapshot.relations(ColdDrillSnapshot.engine()) : null;
        delete("d4",1);
        assertThrows(IllegalStateException.class,()->catalog.activate(obsolete,"obsolete",obsolete.manifest()));
        catalog.unseal(catalog.current(),obsolete,"invalidate",obsolete.manifest());
        applied.add(new ProjectionWorker(resumed,projector).page("retired",120000,1).applied());
        assertEquals(List.of(103L,105L,106L,107L),applied);
        shadow(resumed,com.lrj.platform.knowledge.search.FusionStrategy.RRF);
        var rollback=seal("G0");
        String result=catalog.activate(rollback,"rollback",rollback.manifest());
        catalog=new ProjectionCatalog(new CatalogStore.Redis(redis,prefix,TENANT),TENANT);
        assertEquals(result,catalog.activate(rollback,"rollback",rollback.manifest()));
        var paused=catalog.current();
        assertEquals(SUSPENDED,paused.gate());
        assertThrows(GenerationStores.Unavailable.class,()->routes.capture(TENANT));
        var recheck=new ReadApproval(paused,"safety",rollback.manifest(),store.nowMillis()+60000);
        assertThrows(IllegalStateException.class,()->catalog.resume(recheck,"operator","restore",p->false));
        catalog.resume(recheck,"operator","restore",p->auth.checkDocument(TENANT,"reader","d1","view")
                && !auth.checkDocument(TENANT,"earlier","d1","view")
                && List.of("d2","d3","d4").stream().noneMatch(id->auth.checkDocument(TENANT,"reader",id,"view")));
        var current=catalog.current();
        assertEquals(9,current.epoch());
        assertEquals(107,current.sequence());
        assertEquals("G0",current.generation());
        assertThrows(GenerationStores.StaleView.class,()->routes.verify(original.view()));
        assertThrows(IllegalStateException.class,()->forward.checkpoint(lease));
        assertThrows(IllegalStateException.class,()->reverse.checkpoint(broken));
        untouched.forEach((name,route)->assertEquals(route,new ProjectionCatalog(
                new CatalogStore.Redis(redis,prefix,name),name).current()));
        assertFalse(auth.checkDocument(TENANT,"earlier","d1","view"));
        actor("earlier");
        assertEquals(422,evidence.query(H,new KnowledgeQueryRequest("服务",5,0d,null,List.of("d1"),null,true))
                .getStatusCode().value());
        actor("reader");
        assertEquals(409,evidence.verify(H,third.proof()).getStatusCode().value());
        assertEquals(Map.of("d1",POLICY),live);
        var accepted=cited("d1","售后服务");
        for (String id:List.of("d2","d3","d4")) {
            assertNull(catalog.visible(current.view(),id));
            var hidden=evidence.query(H,new KnowledgeQueryRequest("服务",5,0d,null,List.of(id),null,true));
            assertEquals(422,hidden.getStatusCode().value());
        }
        auth.revokeDocumentViewer(TENANT,"d1","reader");
        assertEquals(409,evidence.verify(H,accepted.proof()).getStatusCode().value());
        auth.grantDocumentViewer(TENANT,"d1","reader");
        cited("d1","售后服务");
        var report=new LegacyInventory(TENANT,store,docs,jobs,sources).inspect();
        assertEquals(1,report.live());
        assertEquals(3,report.tombstones());
        assertEquals(0,report.unsettled());
        assertEquals(0,report.inconsistent());
        assertEquals(0,report.unmatchedReservations());
        assertEquals(0,report.brokenSources());
        assertEquals("0",store.read(ManagedRetirement.PENDING));
        long returnedVersion=catalog.visible(current.view(),"d1").version();
        var activeTarget=routes.resolve(current.view(),64);
        recovery.exercise(beforeDelete,beforeGrants,accepted,POLICY,(doc,item)->{
            if (!live.containsKey(doc.id()) || item==null) return false;
            try { assertPhysical(activeTarget,doc,item,live.get(doc.id())); return true; }
            catch (Exception problem) { throw new IllegalStateException(problem); }
        });
        assertThrows(IllegalStateException.class,()->catalog.visible(current.view(),"d1"));
        var timeline=new ArrayList<Map<String,Object>>();
        for (var doc:events) {
            var actual=new ChangeReplay(store).next(doc.sequence()-1).event();
            assertEquals(doc,actual);
            timeline.add(Map.of("id",actual.id(),"version",actual.version(),"sequence",actual.sequence(),"deleted",actual.deleted()));
        }
        if (Boolean.getBoolean("v9.export.synthetic")) {
            JSON.writeValue(java.nio.file.Path.of("target","v9-emergency.json").toFile(),Map.of(
                    "source",emergency.generation(),"before",emergency.gate().name(),"target",paused.generation(),
                    "after",paused.gate().name(),"resumed",current.gate().name(),"fence",current.readFence(),
                    "epoch",current.epoch(),"sequence",current.sequence(),"production","HOLD"));
            JSON.writeValue(java.nio.file.Path.of("target","v9-hybrid.json").toFile(),hybrid);
            JSON.writeValue(java.nio.file.Path.of("target","v9-physical.json").toFile(),
                    Map.of("applied",applied,"epoch",current.epoch(),"sequence",current.sequence(),
                            "target",current.generation(),"live",report.live(),"deleted",report.tombstones(),
                            "tasks",report.tasks(),"version",returnedVersion,
                            "production","HOLD","events",timeline));
        }
    }
}
