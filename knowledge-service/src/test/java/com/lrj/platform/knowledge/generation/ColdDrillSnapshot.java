package com.lrj.platform.knowledge.generation;

import com.lrj.authz.protocol.*;
import com.lrj.authz.sdk.RemoteAuthzEngine;
import com.lrj.platform.knowledge.authz.KnowledgeResourceIds;
import com.lrj.platform.knowledge.evidence.S3EvidenceObjects;
import com.lrj.platform.knowledge.ingest.job.DocumentSourceRef;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static com.lrj.platform.knowledge.generation.GenerationRecovery.*;

/** 两个 JVM 之间的一次性合成备份。只打包固定租户的登记、直接授权和当前可读版本，不导出服务凭据。 */
record ColdDrillSnapshot(Backup oldImage,Backup image,byte[] registry,List<Relationship> stale,
                         List<Relationship> latest,String schema,DocumentSourceRef original,byte[] source,
                         Map<String,byte[]> evidence,long maxEpoch,long maxFence) {
    static final String TENANT="drill";
    static final String REGISTRY="rag:docs:"+TENANT;
    static final String TEXT="售后服务期限为三十天。";
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final int LIMIT=1024*1024;

    static RemoteAuthzEngine engine() {
        String url=System.getenv("V9_AUTH_URL");
        assertTrue(url.matches("http://127[.]0[.]0[.]1:[0-9]+"));
        return new RemoteAuthzEngine(url,System.getenv("AUTHZ_SERVER_TOKEN"));
    }

    /** 固定四个文档，不枚举其他分区或授权服务中的其他关系。 */
    static List<Relationship> relations(RemoteAuthzEngine engine) {
        var result=new ArrayList<Relationship>();
        for (String id:List.of("d1","d2","d3","d4")) {
            var object=ResourceRef.of("document",KnowledgeResourceIds.document(TENANT,id));
            var grants=engine.readRelationships(RelationshipFilter.ofResource(object));
            assertTrue(grants.stream().allMatch(row->object.equals(row.resource())));
            result.addAll(grants);
        }
        assertEquals(result.size(),new HashSet<>(result).size());
        result.sort(Comparator.comparing(JSON::writeValueAsString));
        return List.copyOf(result);
    }

    static String schema(RemoteAuthzEngine engine) {
        String text=engine.readSchema();
        assertTrue(text.contains("definition document"));
        return GenerationSpec.hash(List.of(text));
    }

    private static Path dir() {
        var path=Path.of(System.getenv("V9_COLD_DIR"));
        assertTrue(path.isAbsolute() && Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS));
        return path;
    }

    /** 先保存删除前的权限，再保存最终检查点。两份目录都必须能校验自己的内容摘要。 */
    static void save(RecoveryExercise test,Backup oldImage,Backup image,List<Relationship> stale,
                     GenerationRoute latestIssued) throws Exception {
        assertEquals("capture",System.getenv("V9_COLD_PHASE"));
        assertEquals(TENANT,test.tenant());
        var engine=engine();
        var grants=relations(engine);
        assertFalse(grants.isEmpty());
        assertTrue(stale.size()>grants.size() && stale.containsAll(grants));
        var job=test.jobs().findByDocumentVersion(TENANT,"d1",3).orElseThrow();
        var source=job.source();
        byte[] content;
        try (var stream=test.sources().open(TENANT,source)) { content=stream.readNBytes(LIMIT); }
        assertEquals(source.size(),content.length);
        assertEquals(test.bucket(),source.bucket());
        var projection=test.catalog().checked(image.checkpoint().source(),new ChangeReplay(test.store()).current("d1"));
        var prefix=S3EvidenceObjects.prefix(projection.identity());
        var files=test.s3().listObjectsV2(b->b.bucket(test.bucket()).prefix(prefix).maxKeys(32));
        assertEquals(Boolean.FALSE,files.isTruncated());
        var blobs=new TreeMap<String,byte[]>();
        for (var entry:files.contents()) {
            assertTrue(entry.key().startsWith(prefix) && entry.size()<LIMIT);
            var bytes=test.s3().getObjectAsBytes(b->b.bucket(test.bucket()).key(entry.key())).asByteArray();
            assertEquals(prefix+digest(bytes),entry.key());
            blobs.put(entry.key(),bytes);
        }
        assertFalse(blobs.isEmpty());
        var snapshot=new ColdDrillSnapshot(oldImage,image,Objects.requireNonNull(test.redis().dump(REGISTRY)),
                stale,grants,schema(engine),source,content,blobs,latestIssued.epoch(),latestIssued.readFence());
        var bytes=JSON.writeValueAsBytes(snapshot);
        assertTrue(bytes.length<LIMIT);
        Files.write(dir().resolve("snapshot.json"),bytes,StandardOpenOption.CREATE_NEW);
        Files.writeString(dir().resolve("witness"),digest(bytes),StandardOpenOption.CREATE_NEW);
    }

    static ColdDrillSnapshot load() throws Exception {
        assertEquals("restore",System.getenv("V9_COLD_PHASE"));
        var path=dir().resolve("snapshot.json");
        assertTrue(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) && Files.size(path)<LIMIT);
        byte[] bytes=Files.readAllBytes(path);
        String witness=Files.readString(dir().resolve("witness"));
        assertEquals(witness,digest(bytes));
        var result=JSON.readValue(bytes,ColdDrillSnapshot.class);
        assertEquals(TENANT,result.image.checkpoint().source().partition());
        assertTrue(result.original.bucket().matches("physical-[a-f0-9-]{36}"));
        assertEquals("sha256:"+digest(result.source),result.original.contentHash());
        return result;
    }

    private static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
