package com.lrj.platform.knowledge.generation;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.lrj.platform.knowledge.generation.GenerationCleanup.*;
import static com.lrj.platform.knowledge.generation.GenerationRoute.Gate.*;

/** 只使用可丢回执的隔离资源清单，不调用共享物理存储的删除接口。 */
class GenerationGcV9Test {
    private static final String H="1".repeat(64);
    private final GenerationSpec spec=new GenerationSpec(Map.of("limit","512"),H,H,H,
            new GenerationSpec.Space("local",H,H,H,"q","d",16,true,"cosine"));
    private final CatalogStore store=new CatalogStore.Memory();
    private final ProjectionCatalog catalog=new ProjectionCatalog(store,"A");
    private final List<Resource> resources=new ArrayList<>();
    private boolean released, withdrawOnDelete;
    private int calls;
    private final GenerationCleanup cleanup=new GenerationCleanup(store,"A",new Inventory() {
        public boolean released(GenerationRoute retired) { return released; }
        public List<Resource> scan(GenerationRoute retired) { return List.copyOf(resources); }
        public void deleteOwned(Deletion deletion) {
            if (withdrawOnDelete) released=false;
            deletion.check();
            assertTrue(resources.remove(deletion.resource()));
            if (++calls==1) throw new IllegalStateException("lost response");
        }
    });

    private ProjectionCatalog.Seal seal(String target) {
        var route=catalog.current();
        var draining=route.transition(DRAINING);
        var frozen=draining.transition(FROZEN);
        catalog.move(route,draining,"drain"+target,H);
        catalog.move(draining,frozen,"freeze"+target,H);
        var next=frozen.activate(frozen,frozen.sequence(),target,spec);
        return new ProjectionCatalog.Seal(frozen,next,frozen.sequence(),H,0,store.nowMillis()+60000,catalog.freezeId());
    }

    private void activate(String target) {
        var proof=seal(target);
        catalog.seal(proof,"seal"+target,H);
        catalog.activate(proof,"activate"+target,H);
    }

    @Test void revocationBetweenScanAndDeleteLeavesEveryItemIntact() {
        catalog.initialize(new GenerationRoute("A","G0",1,0,0,OPEN,false,spec),"init",H);
        activate("G1");
        activate("G2");
        resources.add(new Resource(Kind.VECTOR,"A","G0",H));
        released=true;
        var plan=cleanup.plan("G0");
        withdrawOnDelete=true;
        assertThrows(IllegalStateException.class,()->cleanup.purge(plan,plan.digest(),"a","b",store.nowMillis()+60000));
        assertEquals(0,calls);
        assertEquals(plan.resources(),resources);
    }

    @Test void keepActiveAndRollbackTargetsAndRecoverAfterLostDelete() {
        catalog.initialize(new GenerationRoute("A","G0",1,0,0,OPEN,false,spec),"init",H);
        activate("G1");
        activate("G2");
        resources.add(new Resource(Kind.VECTOR,"A","G0",H));
        resources.add(new Resource(Kind.KEYWORD,"A","G0",H));
        assertThrows(IllegalStateException.class,()->cleanup.plan("G0"));
        released=true;
        assertThrows(IllegalStateException.class,()->cleanup.plan("G2"));
        assertThrows(IllegalStateException.class,()->cleanup.plan("G1"));
        var plan=cleanup.plan("G0");
        long deadline=store.nowMillis()+60000;
        assertThrows(IllegalStateException.class,()->cleanup.purge(plan,plan.digest(),"a","a",deadline));
        var wrong=new Resource(Kind.EVIDENCE,"B","G0",H);
        resources.add(wrong);
        assertThrows(IllegalStateException.class,()->cleanup.purge(plan,plan.digest(),"a","b",deadline));
        assertEquals(0,calls);
        resources.remove(wrong);
        assertEquals("lost response",assertThrows(IllegalStateException.class,
                ()->cleanup.purge(plan,plan.digest(),"a","b",deadline)).getMessage());
        // 原操作丢回执期间活动代继续正常收件，恢复清理不依赖业务序号保持不变。
        var current=catalog.current();
        var doc=new ProjectionCatalog.Document("new",1,"revision",1,false);
        var item=new ProjectionCatalog.Projection("A","G2",spec.fingerprint(),"new",1,"revision",H,1,1);
        catalog.publish(current,null,doc,item,"newDoc",H);
        released=false;
        assertThrows(IllegalStateException.class,()->cleanup.purge(plan,plan.digest(),"a","b",deadline));
        released=true;
        cleanup.purge(plan,plan.digest(),"a","b",deadline);
        cleanup.purge(plan,plan.digest(),"a","b",deadline);
        assertTrue(resources.isEmpty());
        assertEquals(2,calls);
        assertEquals("G2",catalog.current().generation());
        var reused=seal("G0");
        assertThrows(IllegalStateException.class,()->catalog.seal(reused,"resurrect",H));
    }
}
