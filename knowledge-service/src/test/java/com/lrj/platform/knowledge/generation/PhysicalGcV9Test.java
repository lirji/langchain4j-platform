package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.*;
import com.lrj.platform.knowledge.es.*;
import com.lrj.platform.knowledge.evidence.*;
import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.*;
import com.lrj.platform.knowledge.store.QdrantClientCollectionManager;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import io.qdrant.client.*;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import software.amazon.awssdk.auth.credentials.*;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import tools.jackson.databind.ObjectMapper;
import static com.lrj.platform.knowledge.generation.GenerationCleanup.*;
import static com.lrj.platform.knowledge.generation.GenerationRoute.Gate.*;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;
import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static org.junit.jupiter.api.Assertions.*;

/** 每次随机新建三套合成投影。全程只使用脚本所起的回环临时服务，不接受外部地址或资源名。 */
class PhysicalGcV9Test {
    @TempDir Path root;
    private static final String H="3".repeat(64), TENANT="gc-a", TEXT="设备保修期限为一年。";
    private final String bucket="gc-"+UUID.randomUUID();
    private final KnowledgeEmbeddingConfig.HashEmbeddingModel model=new KnowledgeEmbeddingConfig.HashEmbeddingModel();
    private final EsRagProperties properties=new EsRagProperties();
    private final Document document=new Document("policy",1,H,1,false);
    private final Map<String,Projection> projections=new TreeMap<>();
    private final List<GenerationStores.Binding> bindings=new ArrayList<>();
    private final AtomicBoolean released=new AtomicBoolean();
    private QdrantClientCollectionManager manager;
    private CatalogStore store;
    private ProjectionCatalog catalog;
    private GenerationSpec spec;

    private static int port(String key) { return Integer.parseInt(System.getenv(key)); }

    @Test @EnabledIfEnvironmentVariable(named="V9_QDRANT_PORT",matches="[0-9]+")
    void exactDeletionAndLostReplies() throws Exception {
        String host="127.0.0.1";
        var conn=new LettuceConnectionFactory(host,port("V9_REDIS_PORT"));
        conn.afterPropertiesSet();
        conn.start();
        var creds=AwsBasicCredentials.create(System.getenv("V9_MINIO_USER"),System.getenv("V9_MINIO_PASSWORD"));
        try (var q=new QdrantClient(QdrantGrpcClient.newBuilder(host,port("V9_QDRANT_PORT"),false).build());
             var client=RestClient.builder(new HttpHost(host,port("V9_ES_PORT"),"http")).build();
             var s3=S3Client.builder().forcePathStyle(true).region(Region.US_EAST_1)
                     .endpointOverride(URI.create("http://"+host+":"+port("V9_MINIO_PORT")))
                     .credentialsProvider(StaticCredentialsProvider.create(creds)).build()) {
            store=new CatalogStore.Redis(new StringRedisTemplate(conn),bucket+":",TENANT);
            catalog=new ProjectionCatalog(store,TENANT);
            manager=new QdrantClientCollectionManager(q,"text",Duration.ofSeconds(10),true);
            properties.setEnabled(true);
            properties.setFailFast(true);
            properties.setUris("http://"+host+":"+port("V9_ES_PORT"));
            s3.createBucket(b->b.bucket(bucket));
            s3.putBucketVersioning(b->b.bucket(bucket).versioningConfiguration(v->v.status(BucketVersioningStatus.ENABLED)));
            var sources=new S3DocumentSourceStore(s3,bucket,"sources");
            byte[] bytes=TEXT.getBytes(StandardCharsets.UTF_8);
            var original=sources.put(new DocumentSourceStore.PutSource(TENANT,"policy",1,"text/plain",bytes.length,
                    "sha256:"+HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)),
                    new ByteArrayInputStream(bytes)));
            seed(bytes,s3);
            var retired=new ObjectMapper().readValue(store.read("retired:G0"),GenerationRoute.class);
            var identity=projections.get("G0").identity();
            var real=new GenerationPhysicalInventory(store,retired,bindings,List.of(identity),q,client,s3,bucket,r->released.get());
            assertThrows(IllegalStateException.class,()->new GenerationPhysicalInventory(store,retired,bindings,
                    List.of(projections.get("G1").identity()),q,client,s3,bucket,r->true));
            var alias=new ArrayList<>(bindings);
            alias.add(bindings.getFirst());
            assertThrows(IllegalStateException.class,()->new GenerationPhysicalInventory(store,retired,alias,List.of(identity),
                    q,client,s3,bucket,r->true));
            var lost=EnumSet.noneOf(Kind.class);
            var calls=new HashSet<Resource>();
            var fault=new Inventory() {
                public boolean released(GenerationRoute target) { return real.released(target); }
                public List<Resource> scan(GenerationRoute target) { return real.scan(target); }
                public void deleteOwned(Deletion deletion) {
                    var resource=deletion.resource();
                    assertTrue(calls.add(resource),"不能重复执行已落地的物理删除");
                    real.deleteOwned(deletion);
                    if (lost.add(resource.kind())) throw new LostReply();
                }
            };
            var cleanup=new GenerationCleanup(store,TENANT,fault);
            assertThrows(IllegalStateException.class,()->cleanup.plan("G0"));
            released.set(true);
            assertThrows(IllegalStateException.class,()->cleanup.plan("G1"));
            assertThrows(IllegalStateException.class,()->cleanup.plan("G2"));
            var plan=cleanup.plan("G0");
            long expiry=store.nowMillis()+120000;
            assertThrows(IllegalStateException.class,()->cleanup.purge(plan,plan.digest(),"same","same",expiry));
            assertThrows(IllegalStateException.class,()->cleanup.purge(plan,H,"reviewer","operator",expiry));
            var counts=new TreeMap<String,Integer>();
            plan.resources().forEach(r->counts.merge(r.kind().name(),1,Math::addExact));
            assertEquals(1,counts.get("VECTOR"));
            assertEquals(1,counts.get("KEYWORD"));
            assertTrue(counts.get("EVIDENCE")>0);
            for (var kind:Kind.values()) {
                assertThrows(LostReply.class,()->new GenerationCleanup(store,TENANT,fault)
                        .purge(plan,plan.digest(),"reviewer","operator",expiry));
                assertTrue(lost.contains(kind));
                released.set(false);
                assertThrows(IllegalStateException.class,()->cleanup.purge(plan,plan.digest(),"reviewer","operator",expiry));
                released.set(true);
            }
            cleanup.purge(plan,plan.digest(),"reviewer","operator",expiry);
            cleanup.purge(plan,plan.digest(),"reviewer","operator",expiry);
            assertEquals(plan.resources().size(),calls.size());
            assertTrue(real.scan(retired).isEmpty());
            assertEquals("done:"+plan.digest(),store.read(GenerationCleanup.field("G0")));
            assertEquals("G2",catalog.current().generation());
            verify("G0",TENANT,false);
            verify("G0","neighbor",true);
            for (String generation:List.of("G1","G2")) {
                verify(generation,TENANT,true);
                var projection=projections.get(generation);
                var selection=EvidenceArchive.read(new EvidenceArchive.Published(projection.identity(),projection.evidenceRoot()),
                        List.of(0),S3EvidenceObjects.reader(s3,bucket),ignored->{},16384,128);
                assertEquals(TEXT,selection.groups().getFirst().entries().getFirst().text());
            }
            try (var input=sources.open(TENANT,original)) { assertArrayEquals(bytes,input.readAllBytes()); }
            if (Boolean.getBoolean("v9.export.synthetic"))
                new ObjectMapper().writeValue(Path.of("target","v9-cleanup.json").toFile(),Map.of(
                        "removed",counts,"calls",calls.size(),"lost",lost.size(),"active",catalog.current().generation(),
                        "retired",retired.generation(),"preserved",List.of("G1","G2","neighbor","source"),"production","HOLD"));
        } finally { conn.destroy(); }
    }

    private static final class LostReply extends RuntimeException {}

    private void seed(byte[] bytes,S3Client s3) throws Exception {
        var limits=new DocumentParsingProperties();
        limits.setTempRoot(root);
        var splitter=new DocumentSplitterFactory("recursive","chars",120,2,0,null,"recursive",120,0,1,95,120,0,null);
        spec=GenerationSpec.from(splitter,limits,new GenerationSpec.Artifacts(H,H,H,H,H,H,H,
                new GenerationSpec.Space("fixture",H,H,H,"q","d",64,true,"cosine")));
        catalog.initialize(new GenerationRoute(TENANT,"G0",1,0,0,OPEN,false,spec),"init",H);
        try (var preview=new ChunkingPreview(limits)) {
            var evidence=splitter.plan(preview.inspect(new ByteArrayInputStream(bytes),"policy.txt"),Map.of(),
                    new IngestionModelWork(new IngestionResourceProperties(),()->{}));
            for (String name:List.of("G0","G1","G2")) {
                String index=index(name), artifact=GenerationSpec.hash(List.of(name,TENANT,H));
                manager.ensureCollection(index,64);
                bindings.add(new GenerationStores.Binding(name,spec.fingerprint(),spec.space().id(),64,index,index));
                var item=new Projection(TENANT,name,spec.fingerprint(),"policy",1,H,artifact,3,3);
                var root=EvidenceArchive.write(item.identity(),evidence,S3EvidenceObjects.writer(s3,bucket),()->{});
                projections.put(name,item.bind(root));
                properties.setIndexName(index);
                try (var es=new ElasticsearchEsGateway(properties)) {
                    es.ensureIndex();
                    put(index,TENANT,artifact,es);
                    if ("G0".equals(name)) put(index,"neighbor",H,es);
                }
                verify(name,TENANT,true);
                if ("G0".equals(name)) catalog.publish(catalog.current(),null,document,item.bind(root),"publish",H);
                else activate(name,item.bind(root));
            }
        }
    }

    private String index(String name) { return bucket+"-"+name.toLowerCase(Locale.ROOT); }

    private void put(String index,String tenant,String artifact,ElasticsearchEsGateway es) {
        var metadata=new Metadata().put("tenantId",tenant).put("docId","policy").put("version","1")
                .put("index","0").put("v9_artifact",artifact);
        manager.buildStore(index).add(model.embed(TEXT).content(),TextSegment.from(TEXT,metadata));
        es.bulkUpsert(List.of(new EsSegmentDocument(tenant,"policy","policy",null,"0","1",TEXT,
                System.currentTimeMillis(),Map.of("v9_artifact",artifact))));
    }

    private void verify(String generation,String tenant,boolean exists) {
        String index=index(generation);
        properties.setIndexName(index);
        try (var es=new ElasticsearchEsGateway(properties)) {
            var hits=es.searchStrict(tenant,TEXT,3,Map.of("policy","1"));
            assertEquals(exists?1:0,hits.size());
            var query=EmbeddingSearchRequest.builder().queryEmbedding(model.embed(TEXT).content())
                    .filter(metadataKey("tenantId").isEqualTo(tenant)).maxResults(3).build();
            assertEquals(exists?1:0,manager.buildStore(index).search(query).matches().size());
        }
    }

    private void activate(String name,Projection item) {
        var active=catalog.current();
        var drain=active.transition(DRAINING);
        var frozen=drain.transition(FROZEN);
        var next=frozen.activate(frozen,document.sequence(),name,spec);
        catalog.register(active,next,document,item,"register"+name,H);
        catalog.move(active,drain,"drain"+name,H);
        catalog.move(drain,frozen,"freeze"+name,H);
        var proof=new Seal(frozen,next,document.sequence(),H,catalog.builds(name),store.nowMillis()+60000,catalog.freezeId());
        catalog.seal(proof,"seal"+name,H);
        catalog.activate(proof,"activate"+name,H);
    }
}
