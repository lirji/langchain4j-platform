package com.lrj.platform.knowledge.generation;

import com.lrj.authz.protocol.RelationshipUpdate;
import com.lrj.platform.knowledge.KnowledgeEmbeddingConfig;
import com.lrj.platform.knowledge.authz.*;
import com.lrj.platform.knowledge.es.EsRagProperties;
import com.lrj.platform.knowledge.evidence.S3EvidenceObjects;
import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.RedisDocumentRegistry;
import com.lrj.platform.knowledge.store.QdrantClientCollectionManager;
import com.lrj.platform.security.TenantContext;
import io.qdrant.client.*;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import software.amazon.awssdk.auth.credentials.*;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.ObjectMapper;
import static com.lrj.platform.knowledge.generation.ColdDrillSnapshot.*;
import static com.lrj.platform.knowledge.generation.GenerationRecovery.*;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;
import static org.junit.jupiter.api.Assertions.*;

/** 仅由迁移脚本在源业务存储退出后显式运行。重建授权、原件、证据及登记，保留原两路检索制品。 */
class ColdRestoreDrillIT {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static int port(String key) { return Integer.parseInt(System.getenv(key)); }

    @Test void restoreAfterSourceShutdown() throws Exception {
        var snapshot=ColdDrillSnapshot.load();
        String url=System.getenv("MP_INGEST_TEST_DB_URL");
        assertTrue(url.startsWith("jdbc:mysql://127.0.0.1:") && url.contains("/lc4j_mp_it_"));
        // 恢复库必须自身完整，禁止在此补迁移、创建测试任务或重新计算墓碑。
        var db=new DriverManagerDataSource(url,System.getenv("MP_TEST_DB_USER"),System.getenv("MP_TEST_DB_PASSWORD"));
        var jobs=new JdbcIngestionJobStore(db,JSON);
        jobs.verifyAdmissionFence();
        assertEquals(8,jobs.inventory(TENANT,1000).size());
        assertEquals(snapshot.original(),jobs.findByDocumentVersion(TENANT,"d1",3).orElseThrow().source());
        assertEquals(IngestionStatus.DELETED,jobs.findByDocumentVersion(TENANT,"d4",1).orElseThrow().status());
        var conn=new LettuceConnectionFactory("127.0.0.1",port("V9_REDIS_PORT"));
        conn.afterPropertiesSet();
        var previous=TenantContext.captureRaw();
        var credentials=AwsBasicCredentials.create(System.getenv("V9_MINIO_USER"),System.getenv("V9_MINIO_PASSWORD"));
        try (var vectors=new QdrantClient(QdrantGrpcClient.newBuilder("127.0.0.1",port("V9_QDRANT_PORT"),false).build());
             var s3=S3Client.builder().forcePathStyle(true).region(Region.US_EAST_1)
                     .endpointOverride(URI.create("http://127.0.0.1:"+port("V9_MINIO_PORT")))
                     .credentialsProvider(StaticCredentialsProvider.create(credentials)).build()) {
            TenantContext.set(new TenantContext.Tenant(TENANT,"reader",Set.of("chat")));
            run(snapshot,jobs,new StringRedisTemplate(conn),s3,vectors);
        } finally { TenantContext.set(previous); conn.destroy(); }
    }

    private void run(ColdDrillSnapshot snap,JdbcIngestionJobStore jobs,StringRedisTemplate redis,
                     S3Client s3,QdrantClient vectors) throws Exception {
        var remote=engine();
        assertEquals(snap.schema(),schema(remote));
        assertEquals(List.of(),relations(remote));
        assertFalse(redis.hasKey(REGISTRY));
        assertTrue(s3.listBuckets().buckets().isEmpty());
        var auth=new RealKnowledgeAuthz(remote);
        redis.restore(REGISTRY,snap.registry(),0,TimeUnit.MILLISECONDS,false);
        var docs=new RedisDocumentRegistry(redis,JSON);
        assertEquals(4,docs.inventory(TENANT,1000).size());
        String bucket=snap.original().bucket();
        s3.createBucket(b->b.bucket(bucket));
        var originals=new S3DocumentSourceStore(s3,bucket,"sources");
        var reader=S3EvidenceObjects.reader(s3,bucket);
        var model=new KnowledgeEmbeddingConfig.HashEmbeddingModel();
        var spec=snap.image().checkpoint().source().spec();
        String index=bucket+"-g0";
        var binding=new GenerationStores.Binding("G0",spec.fingerprint(),spec.space().id(),64,index,index);
        var manager=new QdrantClientCollectionManager(vectors,"text",Duration.ofSeconds(10),true);
        var props=new EsRagProperties();
        props.setEnabled(true);
        props.setFailFast(true);
        props.setUris("http://127.0.0.1:"+port("V9_ES_PORT"));
        props.setIndexName(index);
        var permit=new Permit(snap.image().checkpoint(),"cold",snap.maxEpoch(),snap.maxFence(),
                System.currentTimeMillis()+120000);
        var blank=new CatalogStore.Redis(redis,"cold:",TENANT);
        assertNull(blank.read("route"));
        // 仅创建内部核验客户端。恢复前禁止从外部路由取得视图。
        try (var stores=new GenerationStores(blank,TENANT,manager,props,auth,1.0,binding)) {
            var target=stores.resolve(new GenerationRoute.ReadView(TENANT,"G0",permit.maxEpoch()+1,permit.maxFence()+1,
                    binding.profile(),binding.space()),64);
            var blocked=new ArrayList<String>();
            var authority=new Authority() {
                public Permit current() { return permit; }
                public boolean valid(Document doc,Projection projection) {
                    var current=relations(remote);
                    if (!snap.latest().equals(current)) {
                        blocked.add(snap.stale().equals(current) ? "old-permissions" : "new-grant");
                        return false;
                    }
                    boolean viewer=auth.checkDocument(TENANT,"reader",doc.id(),"view");
                    boolean owner=auth.checkDocument(TENANT,"owner",doc.id(),"edit");
                    if (doc.deleted()) return projection==null && !viewer && !owner;
                    if (!viewer || !owner || auth.checkDocument(TENANT,"earlier",doc.id(),"view")) return false;
                    try { PhysicalDrillV9Test.verifyStores(target,doc,projection,TEXT,model,reader); }
                    catch (Exception failure) {
                        if (s3.listObjectsV2(b->b.bucket(bucket).prefix(S3EvidenceObjects.prefix(
                                projection.identity()))).contents().isEmpty()) blocked.add("missing-evidence");
                        return false;
                    }
                    return true;
                }
                public boolean claim(Permit expected,String approval) {
                    return permit.equals(expected) && Boolean.TRUE.equals(redis.opsForValue().setIfAbsent("cold:claim",approval));
                }
            };
            var restored=new GenerationRecovery(redis,snap.image(),authority,docs,jobs,originals);
            var inventory=new LegacyInventory(TENANT,restored.isolated(),docs,jobs,originals);
            assertEquals(1,inventory.inspect().brokenSources());
            assertThrows(IllegalStateException.class,restored::review);
            assertTrue(restored.status().blocked());
            blocked.add("missing-original");
            s3.putObject(b->b.bucket(bucket).key(snap.original().objectKey()).ifNoneMatch("*"),
                    RequestBody.fromBytes(snap.source()));
            assertEquals(1,inventory.inspect().verifiedSources());

            // 故意恢复到删除前的权限。即使目录和任务均为 107，也必须拒绝 d4 尚有授权的副本。
            remote.writeRelationships(snap.stale().stream().map(r->RelationshipUpdate.create(
                    r.resource(),r.relation(),r.subject())).toList());
            assertEquals(snap.stale(),relations(remote));
            assertTrue(auth.checkDocument(TENANT,"reader","d4","view"));
            assertThrows(IllegalStateException.class,restored::review);
            assertTrue(restored.status().blocked());
            var obsolete=snap.stale().stream().filter(r->!snap.latest().contains(r)).toList();
            assertFalse(obsolete.isEmpty());
            assertTrue(obsolete.stream().allMatch(row->row.resource().id().equals(KnowledgeResourceIds.document(TENANT,"d4"))));
            remote.writeRelationships(obsolete.stream().map(r->RelationshipUpdate.delete(
                    r.resource(),r.relation(),r.subject())).toList());
            assertEquals(snap.latest(),relations(remote));
            assertFalse(auth.checkDocument(TENANT,"reader","d4","view"));
            assertThrows(IllegalStateException.class,restored::review);
            var staging=new ProjectionCatalog(restored.isolated(),TENANT);
            var current=staging.checked(restored.status(),new ChangeReplay(restored.isolated()).current("d1"));
            String prefix=S3EvidenceObjects.prefix(current.identity());
            snap.evidence().forEach((name,bytes)->{
                assertTrue(name.startsWith(prefix) && name.substring(prefix.length()).matches("[a-f0-9]{64}"));
                s3.putObject(b->b.bucket(bucket).key(name).ifNoneMatch("*"),RequestBody.fromBytes(bytes));
            });
            // 在全部实时依赖均可用时单独验证旧目录，不能靠缺少原件或 IAM 不可用让反例通过。
            var proof=restored.review();
            var stale=new GenerationRecovery(redis,snap.oldImage(),authority,docs,jobs,originals);
            assertThrows(IllegalStateException.class,stale::review);
            assertTrue(stale.status().blocked());
            blocked.add("old-directory");
            // 正反例用户均未改变，授予第三人仍使整份审批失效。
            auth.grantDocumentViewer(TENANT,"d1","extra");
            assertThrows(IllegalStateException.class,()->restored.resume(proof,"auditor","owner"));
            assertTrue(restored.status().blocked());
            assertFalse(redis.hasKey("cold:claim"));
            auth.revokeDocumentViewer(TENANT,"d1","extra");
            assertEquals(proof,restored.review());
            String receipt=restored.resume(proof,"auditor","owner");
            assertEquals(receipt,restored.resume(proof,"auditor","owner"));
            var route=restored.status();
            assertEquals(107,route.sequence());
            assertEquals(14,route.epoch());
            assertEquals(8,route.readFence());
            assertNull(blank.read("route"));
            for (String id:List.of("d2","d3","d4")) assertNull(staging.visible(route.view(),id));
            var hit=staging.visible(route.view(),"d1");
            assertEquals(3,hit.version());
            var runtime=new VerifiedEvidenceQuery(staging,auth,reader,new EvidenceReceipts.Redis(redis,"cold:"),
                    id->docs.get(id.partition(),id.document()).filter(info->id.version()==info.version()).isPresent());
            var evidence=runtime.select(route.view(),List.of(new VerifiedEvidenceQuery.Hit(hit.identity(),0)),()->{});
            assertEquals(TEXT,evidence.groups().getFirst().entries().getFirst().text());
            runtime.verify(evidence.proof(),()->{});
            assertEquals(List.of("missing-original","old-permissions","missing-evidence","old-directory","new-grant"),blocked);
            var report=inventory.inspect();
            assertEquals(3,report.tombstones());
            assertEquals(1,report.verifiedSources());
            assertEquals(0,report.unsettled()+report.inconsistent()+report.unmatchedReservations()+report.brokenSources());
            if (Boolean.getBoolean("v9.export.synthetic")) {
                var result=Map.of("sequence",route.sequence(),"epoch",route.epoch(),"fence",route.readFence(),
                        "tasks",report.tasks(),"deleted",report.tombstones(),"verified",report.verifiedSources(),
                        "liveVersion",hit.version(),"oldSequence",stale.status().sequence(),
                        "blocked",blocked,
                        "production","HOLD");
                JSON.writeValue(Path.of("target","v9-cold.json").toFile(),result);
            }
        }
    }
}
