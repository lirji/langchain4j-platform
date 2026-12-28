package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.evidence.EvidenceArchive;
import com.lrj.platform.knowledge.evidence.S3EvidenceObjects;
import com.lrj.platform.knowledge.ingest.job.IngestionModelWork;
import com.lrj.platform.knowledge.ingest.job.IngestionResourceProperties;
import com.lrj.platform.knowledge.lifecycle.ChunkingPreview;
import com.lrj.platform.knowledge.lifecycle.DocumentParsingProperties;
import org.junit.jupiter.api.Test;
import com.lrj.platform.knowledge.KnowledgeQueryService;
import com.lrj.platform.protocol.knowledge.KnowledgeQueryRequest;
import com.lrj.platform.knowledge.lifecycle.InMemoryDocumentRegistry;
import com.lrj.platform.knowledge.lifecycle.DocumentInfo;
import com.lrj.platform.knowledge.authz.*;
import com.lrj.platform.protocol.knowledge.SentenceEvidence;
import com.lrj.platform.security.TenantContext;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/** 从隔离子进程到投影登记，再按命中编号读取。授权替身可在远端返回过程中撤权。 */
class PublishedEvidenceV9Test {
    @TempDir Path root;

    @Test void memory() throws Exception {
        var data = new HashMap<EvidenceArchive.Ref,byte[]>();
        exercise(new CatalogStore.Memory(),(s,r,b)->data.put(r,b),(s,r)->data.get(r),null,"");
    }

    @Test
    @EnabledIfEnvironmentVariable(named="V9_MINIO_PORT",matches="[0-9]+")
    @EnabledIfEnvironmentVariable(named="V9_REDIS_PORT",matches="[0-9]+")
    void redisAndObjects() throws Exception {
        var conn = new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("V9_REDIS_PORT")));
        conn.afterPropertiesSet();
        conn.start();
        String prefix = "evidence-it-" + UUID.randomUUID() + ":";
        var redis = new StringRedisTemplate(conn);
        var credentials = AwsBasicCredentials.create(System.getenv("V9_MINIO_USER"),System.getenv("V9_MINIO_PASSWORD"));
        try (var client = S3Client.builder().forcePathStyle(true).region(Region.US_EAST_1)
                .endpointOverride(URI.create("http://127.0.0.1:"+System.getenv("V9_MINIO_PORT")))
                .credentialsProvider(StaticCredentialsProvider.create(credentials)).build()) {
            String bucket = "v9-it-" + UUID.randomUUID();
            client.createBucket(r -> r.bucket(bucket));
            try {
                exercise(new CatalogStore.Redis(redis,prefix,"A"),S3EvidenceObjects.writer(client,bucket),
                        S3EvidenceObjects.reader(client,bucket),redis,prefix);
            } finally {
                for (var item : client.listObjectsV2(r->r.bucket(bucket)).contents())
                    client.deleteObject(r -> r.bucket(bucket).key(item.key()));
                client.deleteBucket(r->r.bucket(bucket));
            }
        } finally {
            try { redis.delete(prefix+"rag:v9:{QQ}:catalog"); }
            finally { conn.destroy(); }
        }
    }

    private void exercise(CatalogStore store,EvidenceArchive.Writer writer,EvidenceArchive.Reader reader, StringRedisTemplate redis, String prefix) throws Exception {
        var limits = new DocumentParsingProperties();
        limits.setTempRoot(root);
        var factory = new DocumentSplitterFactory("parent-child","chars",5,1,0,null,
                "recursive",10,2,0,50,5,0,null);
        String digest = "2".repeat(64);
        var space = new GenerationSpec.Space("fixture",digest,digest,digest,"q","d",16,true,"cosine");
        var spec = GenerationSpec.from(factory,limits,new GenerationSpec.Artifacts(digest,digest,digest,
                digest,digest,digest,digest,space));
        var catalog = new ProjectionCatalog(store,"A");
        var start = new GenerationRoute("A","G1",9,0,0,GenerationRoute.Gate.OPEN,false,spec);
        catalog.initialize(start,"start",digest);
        var doc = new ProjectionCatalog.Document("policy",1,"r1",1,false);
        var candidate = new ProjectionCatalog.Projection("A","G1",spec.fingerprint(),"policy",1,"r1","a1",1,1);
        assertThrows(IllegalStateException.class, () -> catalog.publish(start,null,doc,candidate,"bare",digest));
        var identity = candidate.identity();
        var stale = new EvidenceArchive.Identity("A","G0","policy",1,"r1",spec.fingerprint(),"a1");
        EvidenceArchive.Published manifest;
        com.lrj.platform.knowledge.EvidencePlan plan;
        try (var preview = new ChunkingPreview(limits)) {
            var input = new ByteArrayInputStream("七天内可退。定制品除外。".getBytes(StandardCharsets.UTF_8));
            plan = factory.plan(preview.inspect(input,"rules.txt"),Map.of(),
                    new IngestionModelWork(new IngestionResourceProperties(),()->{}));
            manifest = EvidenceArchive.write(identity,plan,writer,()->{});
        }
        assertThrows(IllegalStateException.class,() -> candidate.bind(new EvidenceArchive.Published(stale,manifest.root())));
        var reads = new AtomicInteger();
        EvidenceArchive.Reader counted = (s,r)->{reads.incrementAndGet(); return reader.get(s,r);};
        var view = start.view();
        var hits = List.of(0,1);
        assertThrows(SecurityException.class,()->catalog.evidence(view,identity,hits,counted,x->true,100,10));
        catalog.publish(start,null,doc,candidate.bind(manifest),"publish",digest);
        assertThrows(SecurityException.class,()->catalog.evidence(view,stale,hits,counted,x->true,100,10));
        assertThrows(SecurityException.class,()->catalog.evidence(view,identity,hits,counted,x->false,100,10));
        assertEquals(0,reads.get());
        var result = catalog.evidence(view,identity,hits,counted,x->true,100,10);
        assertEquals(3,reads.get());
        // 仅导出本测试内固定的合成样本，供独立仓库核对真实序列化协议。
        if (Boolean.getBoolean("v9.export.synthetic") && store instanceof CatalogStore.Redis) {
            var path = Path.of("target","v9-synthetic-selection.json");
            var output = Map.of("identity",identity,"selection",result);
            new tools.jackson.databind.ObjectMapper().writeValue(path.toFile(),output);
        }
        assertEquals("定制品除外。",result.groups().getFirst().entries().getLast().text());
        assertThrows(SecurityException.class,()->catalog.evidence(view,identity,hits,counted,x->reads.get()<4,100,10));
        assertEquals(4,reads.get());
        var receipts = redis == null ? new LocalReceipts() : new EvidenceReceipts.Redis(redis,prefix);
        var authz = new TestAccess();
        var query = new VerifiedEvidenceQuery(catalog,authz,reader,receipts);
        var original = TenantContext.captureRaw();
        try {
            TenantContext.set(new TenantContext.Tenant("A","alice",Set.of("read")));
            var hit = new VerifiedEvidenceQuery.Hit(identity,0);
            authz.mode = AuthzMode.SHADOW;
            assertThrows(SecurityException.class, () -> query.select(view,List.of(hit),()->{}));
            authz.mode = AuthzMode.ENFORCE;
            var evidence = query.select(view,List.of(hit,hit,new VerifiedEvidenceQuery.Hit(identity,1)),()->{});
            assertEquals(1,evidence.groups().size());
            assertEquals(2,evidence.groups().getFirst().entries().size());
            assertFalse(evidence.toString().contains(evidence.receipt()));
            if (System.getenv("V9_AUTH_URL")!=null) {
                String url=System.getenv("V9_AUTH_URL");
                assertTrue(url.matches("http://127[.]0[.]0[.]1:[0-9]+"));
                var remote=new RealKnowledgeAuthz(new com.lrj.authz.sdk.RemoteAuthzEngine(
                        url,System.getenv("AUTHZ_SERVER_TOKEN")),AuthzMode.ENFORCE);
                var managed=new VerifiedEvidenceQuery(catalog,remote,reader,new LocalReceipts());
                assertThrows(SecurityException.class,()->managed.select(view,List.of(hit),()->{}));
                remote.grantDocumentViewer("A","policy","alice");
                var granted=managed.select(view,List.of(hit),()->{}).proof();
                managed.verify(granted,()->{});
                if (redis!=null) {
                    var search=org.mockito.Mockito.mock(KnowledgeQueryService.class);
                    var h=new KnowledgeQueryService.Hit("k",1d,"policy","example",null,"0","1","x","vector",false,
                            Map.of("v9_artifact",identity.artifact()));
                    org.mockito.Mockito.when(search.query("退货",null,null,null,null))
                            .thenReturn(new KnowledgeQueryService.QueryResult("退货","A",List.of(h)));
                    var documents=new InMemoryDocumentRegistry();
                    documents.put(new DocumentInfo("policy","A","test","text/plain",12,2,1,java.time.Instant.now(),null));
                    var secret="s".repeat(40);
                    var api=new EvidenceReadController(search,remote,documents,redis,reader,prefix,secret);
                    var request=new KnowledgeQueryRequest("退货",null,null,null,null,null,true);
                    assertEquals(403,api.query(secret,request).getStatusCode().value());
                    var previous=TenantContext.current();
                    try {
                        TenantContext.set(new TenantContext.Tenant("A","alice",Set.of("chat")));
                        assertEquals(403,api.query("invalid",request).getStatusCode().value());
                        var reply=api.query(secret,request);
                        assertEquals(200,reply.getStatusCode().value());
                        var rpcProof=Objects.requireNonNull(reply.getBody()).proof();
                        assertEquals(403,api.verify(null,rpcProof).getStatusCode().value());
                        assertEquals(204,api.verify(secret,rpcProof).getStatusCode().value());
                        remote.revokeDocumentViewer("A","policy","alice");
                        assertEquals(409,api.verify(secret,rpcProof).getStatusCode().value());
                    } finally { TenantContext.set(previous); }
                } else remote.revokeDocumentViewer("A","policy","alice");
                assertThrows(SecurityException.class,()->managed.verify(granted,()->{}));
                assertThrows(SecurityException.class,()->managed.select(view,List.of(hit),()->{}));
            }
            var proof = evidence.proof();
            query.verify(proof,()->{});
            assertThrows(SecurityException.class, () -> query.verify(
                    new SentenceEvidence.Proof(evidence.receipt(),Map.of("g1",digest)),()->{}));
            assertThrows(SecurityException.class, () -> query.verify(
                    new SentenceEvidence.Proof(evidence.receipt(),Map.of("g2",digest)),()->{}));
            for (var wrong : List.of(new TenantContext.Tenant("B","alice",Set.of("read")),
                    new TenantContext.Tenant("A","bob",Set.of("read")),
                    new TenantContext.Tenant("A","alice",Set.of()))) {
                TenantContext.set(wrong);
                assertThrows(SecurityException.class, () -> query.verify(proof,()->{}));
            }
            TenantContext.set(new TenantContext.Tenant("A","alice",Set.of("read")));
            authz.readable = false;
            assertThrows(SecurityException.class, () -> query.verify(proof,()->{}));
            authz.readable = true;
            if (redis != null) {
                String owner = GenerationSpec.hash(List.of("A","alice"));
                String base = prefix+"rag:v9:receipts:{"+owner+"}:";
                String key = base+GenerationSpec.hash(List.of(evidence.receipt()));
                assertTrue(redis.getExpire(key)>0 && redis.getExpire(key)<=180);
                String raw = redis.opsForValue().get(key);
                assertFalse(raw.contains("七天") || raw.contains(evidence.receipt()));
                if (Boolean.getBoolean("v9.export.synthetic")) {
                    // 跨仓库联验只导出合成证据和固定占位符，不导出真实回执。
                    var safe = new SentenceEvidence("0".repeat(64),evidence.groups(),false);
                    new tools.jackson.databind.ObjectMapper().writeValue(Path.of("target","v9-stream.json").toFile(),
                            Map.of("evidence",safe,"proof",safe.proof()));
                }
                var saved = receipts.lookup(owner,evidence.receipt());
                for (long i=redis.opsForZSet().zCard(base+"live");i<32;i++) receipts.issue(owner,saved);
                assertThrows(IllegalStateException.class, () -> receipts.issue(owner,saved));
                redis.expire(key,java.time.Duration.ZERO);
                assertThrows(SecurityException.class, () -> query.verify(proof,()->{}));
                var keys = redis.opsForZSet().range(base+"live",0,-1);
                redis.delete(keys);
                redis.delete(base+"live");
            }
            var fresh = query.select(view,List.of(hit),()->{}).proof();
            var active = catalog.current();
            var stopped = active.transition(GenerationRoute.Gate.SUSPENDED);
            catalog.move(active,stopped,"suspend",digest);
            assertThrows(IllegalStateException.class, () -> query.verify(fresh,()->{}));
            catalog.resume(new ProjectionCatalog.ReadApproval(stopped,"reviewer",digest,System.currentTimeMillis()+60000),
                "operator","resume",approval->true);
            assertThrows(IllegalStateException.class, () -> query.verify(fresh,()->{}));
            var restored = roundTrip(catalog, query, doc, plan, writer, hit, digest);
            var beforeDelete = query.select(restored,List.of(hit),()->{}).proof();
            verifyDeletion(catalog,doc,reader,digest,restored,identity,hits);
            assertThrows(SecurityException.class, () -> query.verify(beforeDelete,()->{}));
        } finally {
            if (original == null) TenantContext.clear(); else TenantContext.set(original);
        }
    }

    /** 同一文档、同一规格回切至原代后，回切前的两个回执都不能继续输出。 */
    private GenerationRoute.ReadView roundTrip(ProjectionCatalog catalog, VerifiedEvidenceQuery query,
            ProjectionCatalog.Document doc, com.lrj.platform.knowledge.EvidencePlan plan,
            EvidenceArchive.Writer writer, VerifiedEvidenceQuery.Hit hit, String digest) throws Exception {
        var start = catalog.current();
        var originalRoot = catalog.visible(start.view(),doc.id()).evidenceRoot().hash();
        var before = query.select(start.view(), List.of(hit), () -> {}).proof();
        var candidate = new GenerationRoute("A","G2",start.epoch()+1,start.readFence(),start.sequence(),
                GenerationRoute.Gate.OPEN,false,start.spec());
        var projected = new ProjectionCatalog.Projection("A","G2",start.spec().fingerprint(),
                doc.id(),doc.version(),doc.revision(),"a2",1,1);
        var root = EvidenceArchive.write(projected.identity(),plan,writer,()->{});
        catalog.register(start,candidate,doc,projected.bind(root),"registerG2",digest);
        var switches = new AtomicInteger();
        // 在权限校验启动后、最终复核完成前切换，旧视图必须失败。
        var stale = assertThrows(SecurityException.class, () -> query.verify(before, () -> {
            if (switches.incrementAndGet() == 3) switchTo(catalog,"G2",root.root().hash());
        }));
        assertEquals("EVIDENCE_STALE",stale.getMessage());
        assertEquals(candidate,catalog.current());
        var activeHit = new VerifiedEvidenceQuery.Hit(projected.identity(),0);
        var during = query.select(candidate.view(), List.of(activeHit), () -> {}).proof();
        query.verify(during,()->{});
        assertThrows(SecurityException.class, () -> query.select(candidate.view(),List.of(hit),()->{}));
        switchTo(catalog,"G1",originalRoot);
        var restored = catalog.current();
        assertEquals(start.epoch()+2,restored.epoch());
        assertEquals(start.generation(),restored.generation());
        assertThrows(IllegalStateException.class, () -> query.verify(before,()->{}));
        assertThrows(IllegalStateException.class, () -> query.verify(during,()->{}));
        return restored.view();
    }

    private void switchTo(ProjectionCatalog catalog, String target, String manifest) {
        var route = catalog.current();
        var draining = route.transition(GenerationRoute.Gate.DRAINING);
        var frozen = draining.transition(GenerationRoute.Gate.FROZEN);
        catalog.move(route,draining,"drain"+target,manifest);
        catalog.move(draining,frozen,"freeze"+target,manifest);
        var next = frozen.activate(frozen,frozen.sequence(),target,frozen.spec());
        var proof = new ProjectionCatalog.Seal(frozen,next,frozen.sequence(),manifest,catalog.builds(target),System.currentTimeMillis()+60000,catalog.freezeId());
        catalog.seal(proof,"seal"+target,manifest);
        var result = catalog.activate(proof,"activate"+target,manifest);
        assertEquals(result,catalog.activate(proof,"activate"+target,manifest));
    }

    private static class TestAccess extends NoopKnowledgeAuthz {
        AuthzMode mode = AuthzMode.ENFORCE;
        boolean readable = true;
        @Override public AuthzMode mode() { return mode; }
        @Override public boolean checkDocument(String tenant, String user, String doc, String permission) {
            return readable && tenant.equals("A") && user.equals("alice") && doc.equals("policy") && permission.equals("view");
        }
    }

    private static class LocalReceipts implements EvidenceReceipts {
        private final Map<String, Snapshot> issued = new HashMap<>();
        @Override public String issue(String owner, Snapshot saved) {
            String id = GenerationSpec.hash(List.of(UUID.randomUUID().toString()));
            issued.put(owner+id,saved);
            return id;
        }
        @Override public Snapshot lookup(String owner, String id) { return issued.get(owner+id); }
    }

    private void verifyDeletion(ProjectionCatalog catalog, ProjectionCatalog.Document doc, EvidenceArchive.Reader reader,
                                String digest, GenerationRoute.ReadView view, EvidenceArchive.Identity identity,
                                List<Integer> hits) {
        EvidenceArchive.Reader deleting = (s,r) -> {
            var data = reader.get(s,r);
            catalog.publish(catalog.current(),doc,new ProjectionCatalog.Document("policy",1,"r1",2,true),
                    null,"delete",digest);
            return data;
        };
        assertThrows(SecurityException.class,()->catalog.evidence(view,identity,hits,deleting,x->true,100,10));
        assertNull(catalog.visible(view,"policy"));
    }
}
