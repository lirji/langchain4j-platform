package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.evidence.EvidenceArchive;
import com.lrj.platform.knowledge.evidence.S3EvidenceObjects;
import com.lrj.platform.knowledge.ingest.job.IngestionModelWork;
import com.lrj.platform.knowledge.ingest.job.IngestionResourceProperties;
import com.lrj.platform.knowledge.lifecycle.ChunkingPreview;
import com.lrj.platform.knowledge.lifecycle.DocumentParsingProperties;
import org.junit.jupiter.api.Test;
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
        exercise(new CatalogStore.Memory(),(s,r,b)->data.put(r,b),(s,r)->data.get(r));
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
                        S3EvidenceObjects.reader(client,bucket));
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

    private void exercise(CatalogStore store,EvidenceArchive.Writer writer,EvidenceArchive.Reader reader) throws Exception {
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
        try (var preview = new ChunkingPreview(limits)) {
            var input = new ByteArrayInputStream("七天内可退。定制品除外。".getBytes(StandardCharsets.UTF_8));
            var plan = factory.plan(preview.inspect(input,"rules.txt"),Map.of(),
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
