package com.lrj.platform.knowledge.lifecycle;

import com.lrj.platform.knowledge.EvidencePlan;
import com.lrj.platform.knowledge.evidence.EvidenceArchive;
import com.lrj.platform.knowledge.evidence.S3EvidenceObjects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import java.io.IOException;
import java.net.URI;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static com.lrj.platform.knowledge.lifecycle.EvidencePlanV9Test.*;

class EvidenceArchiveV9Test {
    private final EvidenceArchive.Identity id = new EvidenceArchive.Identity("p","g0","d",1,"r","1".repeat(64),"a");
    private final Map<EvidenceArchive.Ref,byte[]> stored = new HashMap<>();
    private final EvidenceArchive.Writer writer = (scope,ref,bytes) -> stored.put(ref,bytes);
    private final EvidenceArchive.Reader reader = (scope,ref) -> stored.get(ref);
    private final EvidenceArchive.Guard guard = target -> {
        if (!target.identity().equals(id)) throw new SecurityException();
    };

    private EvidencePlan plan(int count) {
        return factory("recursive",6,MODEL).plan(preview(ParsedDocument.plain(
                "七天内可退。定制品除外。".repeat(count))),Map.of(),work());
    }

    @Test void deduplicatesAcrossPagesAndRechecksAuthority() throws Exception {
        var plan = plan(150);
        var published = EvidenceArchive.write(id,plan,writer,()->{});
        var reads = new AtomicInteger();
        EvidenceArchive.Reader counted = (scope,ref) -> {
            reads.incrementAndGet();
            return reader.get(scope,ref);
        };
        var selected = EvidenceArchive.read(published,List.of(0,1,1,plan.chunks().size()-1),counted,guard,100,10);
        assertEquals(2,selected.groups().size());
        assertEquals(5,reads.get());
        assertEquals("定制品除外。",selected.groups().getFirst().entries().getLast().text());
        assertEquals(6,selected.groups().getFirst().entries().getLast().from());
        assertNotEquals(selected.groups().getFirst().id(),selected.groups().getLast().id());
        assertEquals(149,selected.groups().getLast().id());
        assertEquals(1788,selected.groups().getLast().entries().getFirst().from());
        assertTrue(EvidenceArchive.read(published,List.of(0),reader,guard,12,10).partial());
        assertTrue(EvidenceArchive.read(published,List.of(0),reader,guard,13,1).groups().isEmpty());
        assertThrows(SecurityException.class, () -> EvidenceArchive.read(published,List.of(0),counted,
                target -> {throw new SecurityException();},100,10));
        assertEquals(5,reads.get());
        var calls = new AtomicInteger();
        assertThrows(SecurityException.class, () -> EvidenceArchive.read(published,List.of(0),reader,
                target -> { if (calls.incrementAndGet()==8) throw new SecurityException(); },100,10));
        assertEquals(8,calls.get());
    }

    @Test void codeLocationsUseRealLinesNotWholeBlock() throws Exception {
        var location = new ParsedDocument.Location(null,null,null,null,null,null,null,12,14);
        var block = new ParsedDocument.Block(ParsedDocument.CODE,"alpha\r\nbeta\ngamma",location,List.of(),List.of());
        var input = preview(new ParsedDocument(1,"md",List.of(block),List.of()));
        var plan = factory("recursive",30,MODEL).plan(input,Map.of(),work());
        var published = EvidenceArchive.write(id,plan,writer,()->{});
        var result = EvidenceArchive.read(published,List.of(0),reader,guard,100,10);
        assertEquals(3,result.groups().size());
        for (int i=0; i<3; i++) {
            var actual = result.groups().get(i).entries().getFirst().location();
            assertEquals(12+i,actual.lineStart());
            assertEquals(12+i,actual.lineEnd());
        }
    }

    @Test void unverifiedOcrIsNotExactEvidence() throws Exception {
        var location = new ParsedDocument.Location(1,0,null,null,null,null,null,null,null)
                .withExtraction(PdfPageOcr.OCR,0,3,82.0);
        var page = new ParsedDocument.Block(ParsedDocument.PAGE,"120",location,List.of(),List.of());
        var input = preview(new ParsedDocument(1,"pdf",List.of(page),List.of()));
        var plan = factory("recursive",6,MODEL).plan(input,Map.of(),work());
        var published = EvidenceArchive.write(id,plan,writer,()->{});
        var result = EvidenceArchive.read(published,List.of(0),reader,guard,100,10);
        assertTrue(result.partial());
        assertTrue(result.groups().isEmpty());
    }

    @Test void damagedOrForeignRootNeverResolves() throws Exception {
        var published = EvidenceArchive.write(id,plan(1),writer,()->{});
        var other = new EvidenceArchive.Identity("p","g1","d",1,"r","1".repeat(64),"a");
        assertThrows(IOException.class, () -> EvidenceArchive.read(new EvidenceArchive.Published(other,published.root()),
                List.of(0),reader,p -> {},100,10));
        assertThrows(IOException.class, () -> EvidenceArchive.read(published,List.of(-1),reader,guard,100,10));
        for (var obj : stored.values()) {
            obj[0] ^= 1;
            assertThrows(IOException.class, () -> EvidenceArchive.read(published,List.of(0),reader,guard,100,10));
            obj[0] ^= 1;
        }
    }

    @Test void blockedWriteAndObjectBudgetFailClosed() throws Exception {
        var plan = plan(1200);
        assertThrows(IOException.class, () -> EvidenceArchive.write(id,plan,(s,r,b)->{
            throw new IOException("write unavailable"); },()->{}));
        var published = EvidenceArchive.write(id,plan,writer,()->{});
        var hits = new ArrayList<Integer>();
        for (int i=0; i<plan.chunks().size(); i+=128) hits.add(i);
        assertThrows(IOException.class, () -> EvidenceArchive.read(published,hits,reader,guard,16384,128));
    }

    @Test @EnabledIfEnvironmentVariable(named="V9_MINIO_PORT",matches="[0-9]+")
    void isolatedS3ConditionalCreation() throws Exception {
        var credentials = AwsBasicCredentials.create(System.getenv("V9_MINIO_USER"),System.getenv("V9_MINIO_PASSWORD"));
        try (var client = S3Client.builder().forcePathStyle(true).region(Region.US_EAST_1)
                .endpointOverride(URI.create("http://127.0.0.1:"+System.getenv("V9_MINIO_PORT")))
                .credentialsProvider(StaticCredentialsProvider.create(credentials)).build()) {
            String bucket = "v9-it-" + UUID.randomUUID();
            client.createBucket(r -> r.bucket(bucket));
            try {
                var put = S3EvidenceObjects.writer(client,bucket);
                var get = S3EvidenceObjects.reader(client,bucket);
                var plan = plan(5);
                var first = EvidenceArchive.write(id,plan,put,()->{});
                assertEquals(first,EvidenceArchive.write(id,plan,put,()->{}));
                var selected = EvidenceArchive.read(first,List.of(0,1),get,guard,100,10);
                assertEquals(1,selected.groups().size());
                assertEquals("定制品除外。",selected.groups().getFirst().entries().getLast().text());
                assertThrows(IllegalArgumentException.class, () -> get.get("../source",first.root()));
            } finally {
                for (var item : client.listObjectsV2(r -> r.bucket(bucket)).contents())
                    client.deleteObject(r -> r.bucket(bucket).key(item.key()));
                client.deleteBucket(r -> r.bucket(bucket));
            }
        }
    }
}
