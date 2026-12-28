package com.lrj.platform.knowledge.generation;

import java.util.*;
import org.junit.jupiter.api.*;
import static com.lrj.platform.knowledge.generation.GenerationRoute.Gate.*;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;
import static org.junit.jupiter.api.Assertions.*;

/** 停读后升级作业资格。未完成写入、已封存候选和普通接管者均不能绕过撤销。 */
class EmergencyRebuildV9Test {
    private static final String H="1".repeat(64);
    private final GenerationSpec spec=new GenerationSpec(Map.of("limit","32"),H,H,H,
            new GenerationSpec.Space("test",H,H,H,"q","d",8,true,"cosine"));
    private final CatalogStore store=new CatalogStore.Memory();
    private final ProjectionCatalog catalog=new ProjectionCatalog(store,"A");
    private final GenerationBuildService normal=new GenerationBuildService(store,"A","G1",spec);
    private GenerationRoute paused;
    private EmergencyRebuild grant;

    @BeforeEach void stop() {
        var start=new GenerationRoute("A","G0",3,1,0,OPEN,false,spec);
        catalog.initialize(start,"start",H);
        var doc=new Document("doc",1,"original",1,false);
        catalog.publish(start,null,doc,projection("G0"),"doc",H);
        normal.create("normal");
        var active=catalog.current();
        paused=active.transition(SUSPENDED);
        catalog.move(active,paused,"stop",H);
        grant=new EmergencyRebuild(paused,"G1",spec.fingerprint(),"secure",false,"operator","reviewer",store.nowMillis()+60000);
    }

    private Projection projection(String target) {
        return new Projection("A",target,spec.fingerprint(),"doc",1,"original",H,1,1);
    }

    private Seal freeze() {
        var drain=paused.transition(DRAINING);
        var frozen=drain.transition(FROZEN);
        catalog.move(paused,drain,"drain",H);
        catalog.move(drain,frozen,"freeze",H);
        return new Seal(frozen,frozen.activate(frozen,1,"G1",spec),1,H,1,store.nowMillis()+30000,catalog.freezeId());
    }

    private GenerationBuildService complete() {
        var approved=GenerationBuildService.maintain(store,spec,grant);
        assertThrows(IllegalStateException.class,()->normal.claim("ordinary",10000));
        var worker=new ProjectionWorker(approved,(doc,target,check)->{
            check.run();
            return projection(target.generation());
        });
        var finished=worker.page("maintenance",120000,8);
        assertEquals(GenerationBuildService.Phase.REPLAY,finished.phase());
        assertTrue(finished.idle());
        assertTrue(finished.fence()>1);
        assertEquals(finished,GenerationBuildService.maintain(store,spec,grant).status());
        return approved;
    }

    @Test void revocationAfterExternalWritePreventsPublication() {
        var approved=GenerationBuildService.maintain(store,spec,grant);
        var worker=new ProjectionWorker(approved,(doc,target,check)->{
            check.run();
            grant.revoke(store);
            return projection("G1");
        });
        assertThrows(IllegalStateException.class,()->worker.page("maintenance",120000,8));
        assertThrows(IllegalStateException.class,()->GenerationBuildService.maintain(store,spec,grant));
        assertEquals(0,catalog.builds("G1"));
        assertEquals(paused,catalog.current());
        assertNull(store.read(ProjectionCatalog.projection("G1","doc")));
    }

    @Test void revokedSealCannotBeActivated() {
        complete();
        var proof=freeze();
        catalog.seal(proof,"seal",H);
        grant.revoke(store);
        assertThrows(IllegalStateException.class,()->catalog.activate(proof,"cut",H));
        assertTrue(catalog.current().blocked());
        assertEquals("G0",catalog.current().generation());
    }

    @Test void emergencyForwardRemainsStoppedUntilFreshReview() {
        complete();
        var proof=freeze();
        var tooLate=new Seal(proof.frozen(),proof.next(),1,H,1,grant.expiresAt()+1,catalog.freezeId());
        assertThrows(IllegalStateException.class,()->catalog.seal(tooLate,"late",H));
        catalog.seal(proof,"seal",H);
        var committed=catalog.activate(proof,"cut",H);
        assertEquals(committed,catalog.activate(proof,"cut",H));
        assertTrue(catalog.current().blocked());
        assertEquals(4,catalog.current().epoch());
        assertEquals(2,catalog.current().readFence());
        assertThrows(IllegalStateException.class,()->catalog.current().view());
        var proofRead=new ReadApproval(catalog.current(),"reader-review",H,store.nowMillis()+30000);
        assertThrows(IllegalStateException.class,()->catalog.resume(proofRead,"operator","review",p->false));
        catalog.resume(proofRead,"operator","review",p->true);
        assertEquals("G1",catalog.current().view().generation());
    }

    @Test void approvalCannotBeForgedByOldRunOrExpiredReview() {
        assertThrows(IllegalStateException.class,()->normal.claim("worker",3000));
        assertThrows(IllegalStateException.class,()->new EmergencyRebuild(paused,"G1",spec.fingerprint(),
                "other",false,"same","same",store.nowMillis()+30000));
        for (var invalid:List.of(
                new EmergencyRebuild(paused,"G1",spec.fingerprint(),"normal",false,"a","b",grant.expiresAt()),
                new EmergencyRebuild(paused,"G1",spec.fingerprint(),"late",false,"a","b",store.nowMillis()-1),
                new EmergencyRebuild(paused,"G1",H,"other",false,"a","b",grant.expiresAt()),
                new EmergencyRebuild(paused,"G1",spec.fingerprint(),"wrong",true,"a","b",grant.expiresAt())))
            assertThrows(IllegalStateException.class,()->GenerationBuildService.maintain(store,spec,invalid));
        assertEquals("normal",normal.status().run());
        assertTrue(catalog.current().blocked());
    }
}
