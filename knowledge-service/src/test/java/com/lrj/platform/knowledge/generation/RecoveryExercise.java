package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.*;
import com.lrj.platform.knowledge.authz.KnowledgeAuthz;
import com.lrj.platform.knowledge.es.EsRagProperties;
import com.lrj.platform.knowledge.evidence.EvidenceArchive;
import com.lrj.platform.knowledge.hybrid.*;
import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.DocumentRegistry;
import com.lrj.platform.knowledge.store.QdrantClientCollectionManager;
import com.lrj.platform.protocol.knowledge.SentenceEvidence;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import org.springframework.data.redis.core.StringRedisTemplate;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.ObjectMapper;
import static com.lrj.platform.knowledge.generation.GenerationRecovery.*;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;
import static org.junit.jupiter.api.Assertions.*;

/** 使用本轮临时桶和隔离目录验证新旧两份 DUMP，SQL、注册表、IAM 和原件均独立读取。 */
record RecoveryExercise(String tenant,CatalogStore.Redis store,StringRedisTemplate redis,ProjectionCatalog catalog,
                        IngestionJobStore jobs,DocumentRegistry docs,DocumentSourceStore sources,
                        KnowledgeAuthz auth,EvidenceArchive.Reader reader,S3Client s3,String bucket,String prefix,
                        QdrantClientCollectionManager manager,EsRagProperties props,List<GenerationStores.Binding> bindings,
                        KnowledgeEmbeddingConfig.HashEmbeddingModel model) {
    Backup snapshot() {
        var backup=GenerationRecovery.capture(store,tenant,96,new LegacyInventory(tenant,store,docs,jobs,sources));
        String key="backup/"+backup.checkpoint().image();
        s3.putObject(b->b.bucket(bucket).key(key),software.amazon.awssdk.core.sync.RequestBody.fromBytes(backup.bytes()));
        return new Backup(backup.checkpoint(),s3.getObjectAsBytes(b->b.bucket(bucket).key(key)).asByteArray());
    }

    void exercise(Backup stale,List<com.lrj.authz.protocol.Relationship> grants,SentenceEvidence old,String text,BiPredicate<Document,Projection> readable) throws Exception {
        long start=System.nanoTime();
        var current=catalog.current();
        var stopped=current.transition(GenerationRoute.Gate.SUSPENDED);
        catalog.move(current,stopped,"recoveryPause",stale.checkpoint().manifest());
        var fresh=snapshot();
        assertEquals(106,stale.checkpoint().source().sequence());
        assertEquals(107,fresh.checkpoint().source().sequence());
        byte[] damaged=fresh.bytes();
        damaged[0]^=1;
        assertThrows(IllegalStateException.class,()->new Backup(fresh.checkpoint(),damaged));
        var permit=new Permit(fresh.checkpoint(),"recovery",12,6,store.nowMillis()+120000);
        String approvalKey=prefix+"isolated-review";
        var authority=new Authority() {
            public Permit current() { return permit; }
            public boolean valid(Document doc,Projection projection) {
                if (!catalog.current().equals(stopped)) return false;
                boolean viewer=auth.checkDocument(tenant,"reader",doc.id(),"view");
                if (doc.deleted()) return !viewer && projection==null;
                return viewer && !auth.checkDocument(tenant,"earlier",doc.id(),"view") && readable.test(doc,projection);
            }
            public boolean claim(Permit expected,String approval) {
                return permit.equals(expected) && (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(approvalKey,approval))
                        || approval.equals(redis.opsForValue().get(approvalKey)));
            }
        };
        var obsolete=new GenerationRecovery(redis,stale,authority,docs,jobs,sources);
        assertTrue(obsolete.status().blocked());
        assertThrows(IllegalStateException.class,obsolete::review);
        assertThrows(IllegalStateException.class,()->obsolete.status().view());
        var suspended=new ProjectionCatalog(obsolete.isolated(),tenant);
        var bypass=new ReadApproval(obsolete.status(),"reviewer",stale.checkpoint().manifest(),permit.expiresAt());
        assertThrows(IllegalStateException.class,()->suspended.resume(bypass,"operator","unsafe",p->true));
        assertTrue(obsolete.status().blocked());

        var restored=new GenerationRecovery(redis,fresh,authority,docs,jobs,sources);
        var staging=new ProjectionCatalog(restored.isolated(),tenant);
        var approved=restored.review();
        assertTrue(restored.status().blocked());
        assertEquals(13,restored.status().epoch());
        assertEquals(7,restored.status().readFence());
        assertThrows(IllegalStateException.class,()->restored.resume(approved,"reviewer","reviewer"));
        assertThrows(IllegalStateException.class,()->restored.resume(stale.checkpoint().manifest(),"reviewer","operator"));
        auth.revokeDocumentViewer(tenant,"d1","reader");
        assertThrows(IllegalStateException.class,()->restored.resume(approved,"reviewer","operator"));
        assertTrue(restored.status().blocked());
        assertNull(redis.opsForValue().get(approvalKey));
        auth.grantDocumentViewer(tenant,"d1","reader");
        String response=restored.resume(approved,"reviewer","operator");
        assertEquals(response,restored.resume(approved,"reviewer","operator"));
        var recovered=restored.status();
        assertEquals(107,recovered.sequence());
        assertEquals("G0",recovered.generation());
        assertFalse(recovered.blocked());
        assertEquals(stopped,catalog.current());
        var duplicate=new GenerationRecovery(redis,fresh,authority,docs,jobs,sources);
        String competing=duplicate.review();
        assertNotEquals(approved,competing);
        assertThrows(IllegalStateException.class,()->duplicate.resume(competing,"reviewer","operator"));
        assertTrue(duplicate.status().blocked());
        for (String deleted:List.of("d2","d3","d4")) assertNull(staging.visible(recovered.view(),deleted));
        try (var restoredStores=new GenerationStores(restored.isolated(),tenant,manager,props,auth,1.0,
                bindings.toArray(GenerationStores.Binding[]::new))) {
            var search=new KnowledgeQueryService(manager.buildStore(bindings.getFirst().collection()),model,
                    new KeywordSearchService(new DocumentMirror(),new SimpleKeywordTokenizer()),5,0,false,5);
            search.setKnowledgeAuthz(auth);
            search.setGenerationStores(restoredStores);
            search.setDocumentRegistry(docs);
            assertThrows(GenerationStores.StaleView.class,()->restoredStores.verify(current.view()));
            var result=search.query("售后服务",5,0d,null,List.of("d1"));
            var hit=result.hits().getFirst();
            assertEquals("3",hit.version());
            assertEquals(text,hit.text());
            var projection=staging.visible(recovered.view(),hit.docId());
            assertEquals(projection.artifact(),hit.sourceMetadata().get("v9_artifact"));
            var runtime=new VerifiedEvidenceQuery(staging,auth,reader,new EvidenceReceipts.Redis(redis,prefix),
                    id->docs.get(id.partition(),id.document()).filter(info->info.version()==id.version()).isPresent());
            assertThrows(GenerationStores.StaleView.class,()->runtime.verify(old.proof(),()->{}));
            var cited=runtime.select(recovered.view(),List.of(new VerifiedEvidenceQuery.Hit(projection.identity(),
                    Integer.parseInt(hit.index()))),()->{});
            assertEquals(text,cited.groups().getFirst().entries().getFirst().text());
            runtime.verify(cited.proof(),()->{});
        }
        long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
        if (grants!=null) ColdDrillSnapshot.save(this,stale,fresh,grants,recovered);
        if (Boolean.getBoolean("v9.export.synthetic"))
            new ObjectMapper().writeValue(java.nio.file.Path.of("target","v9-recovery.json").toFile(),Map.of(
                    "stale",obsolete.status().sequence(),"sequence",recovered.sequence(),"epoch",recovered.epoch(),
                    "fence",recovered.readFence(),"maxEpoch",permit.maxEpoch(),"maxFence",permit.maxFence(),
                    "duplicateBlocked",duplicate.status().blocked(),"sourceBlocked",catalog.current().blocked(),
                    "elapsedMillis",elapsed,"production","HOLD"));
    }
}
