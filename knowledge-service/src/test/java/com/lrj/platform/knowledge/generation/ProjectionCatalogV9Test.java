package com.lrj.platform.knowledge.generation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.util.Map;
import java.util.UUID;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;
import static com.lrj.platform.knowledge.generation.GenerationRoute.Gate.*;
import static org.junit.jupiter.api.Assertions.*;

class ProjectionCatalogV9Test {
    private static final String F = "1".repeat(64);
    private static final GenerationSpec SPEC = new GenerationSpec(Map.of("limit","512","mode","recursive"),F,F,F,
            new GenerationSpec.Space("local",F,F,F,"q","d",16,true,"cosine"));

    @Test void memory() { exercise(new CatalogStore.Memory()); }

    @Test @EnabledIfEnvironmentVariable(named="V9_REDIS_PORT",matches="[0-9]+")
    void redis() {
        var factory = new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("V9_REDIS_PORT")));
        factory.afterPropertiesSet();
        factory.start();
        var redis = new StringRedisTemplate(factory);
        String prefix = "v9-test-" + UUID.randomUUID() + ":";
        try {
            exercise(new CatalogStore.Redis(redis,prefix,"A"));
            assertNull(new CatalogStore.Redis(redis,prefix,"a").read("route"));
        } finally {
            redis.delete(prefix + "rag:v9:{QQ}:catalog");
            factory.destroy();
        }
    }

    private Projection ready(String generation, Document doc) {
        return new Projection("A",generation,SPEC.fingerprint(),doc.id(),doc.version(),doc.revision(),
                generation + doc.revision(),3,3);
    }

    private void exercise(CatalogStore store) {
        var catalog = new ProjectionCatalog(store,"A");
        assertThrows(IllegalStateException.class,catalog::current);
        var start = new GenerationRoute("A","G0",7,0,98,OPEN,false,SPEC);
        catalog.initialize(start,"init",F);
        var one = new Document("d1",1,"r1",99,false);
        var two = new Document("d2",1,"r2",100,false);
        catalog.publish(start,null,one,ready("G0",one),"create1",F);
        catalog.publish(catalog.current(),null,two,ready("G0",two),"create2",F);
        assertThrows(IllegalStateException.class,() -> catalog.initialize(
                new GenerationRoute("A","G2",7,0,98,OPEN,false,SPEC),"init",F));
        var base = catalog.current();
        var candidate = new GenerationRoute("A","G1",8,0,100,OPEN,false,SPEC);
        var updated = new Document("d1",2,"r3",101,false);
        catalog.publish(base,one,updated,ready("G0",updated),"update",F);
        catalog.publish(catalog.current(),two,new Document("d2",1,"r2",102,true),null,"delete",F);
        assertThrows(IllegalStateException.class,() -> catalog.register(base,candidate,one,ready("G1",one),"late",F));
        assertNull(catalog.visible(base.view(),"d2"));
        var three = new Document("d3",1,"r4",103,false);
        catalog.publish(catalog.current(),null,three,ready("G0",three),"create3",F);
        catalog.register(catalog.current(),candidate,updated,ready("G1",updated),"project1",F);
        catalog.register(catalog.current(),candidate,three,ready("G1",three),"project3",F);
        catalog.register(catalog.current(),candidate,updated,ready("G1",updated),"project1",F);
        assertEquals(2,catalog.builds("G1"));
        var frozen = freeze(catalog,"forward");
        var active = frozen.activate(frozen,103,"G1",SPEC);
        var proof = new Seal(frozen,active,103,F,catalog.builds("G1"));
        assertThrows(IllegalStateException.class,() -> catalog.activate(proof,"unsealed",F));
        assertThrows(IllegalStateException.class,() -> catalog.move(frozen,active,"bypass",F));
        catalog.seal(proof,"seal",F);
        assertThrows(IllegalStateException.class,() -> catalog.register(frozen,candidate,updated,ready("G1",updated),"late2",F));
        String receipt = catalog.activate(proof,"activate",F);
        var restarted = new ProjectionCatalog(store,"A");
        assertEquals(receipt,restarted.activate(proof,"activate",F));
        assertThrows(IllegalStateException.class,() -> restarted.activate(proof,"activate","2".repeat(64)));
        assertThrows(IllegalStateException.class,() -> restarted.visible(base.view(),"d1"));
        assertEquals("G1",restarted.visible(active.view(),"d1").generation());
        var latest = new Document("d1",3,"r5",104,false);
        catalog.publish(active,updated,latest,ready("G1",latest),"update2",F);
        catalog.publish(catalog.current(),three,new Document("d3",1,"r4",105,true),null,"delete3",F);
        var four = new Document("d4",1,"r6",106,false);
        catalog.publish(catalog.current(),null,four,ready("G1",four),"create4",F);
        catalog.register(catalog.current(),start,latest,ready("G0",latest),"reverse1",F);
        var stale = freeze(catalog,"reverse");
        var outdated = new Seal(stale,stale.activate(stale,106,"G0",SPEC),106,F,catalog.builds("G0"));
        catalog.seal(outdated,"seal106",F);
        catalog.publish(stale,four,new Document("d4",1,"r6",107,true),null,"delete4",F);
        assertThrows(IllegalStateException.class,() -> catalog.activate(outdated,"bad",F));
        var current = catalog.current();
        var back = current.activate(current,107,"G0",SPEC);
        catalog.unseal(current,outdated,"invalidate",F);
        var repaired = new Seal(current,back,107,F,catalog.builds("G0"));
        catalog.seal(repaired,"seal107",F);
        catalog.activate(repaired,"rollback",F);
        assertEquals(9,catalog.current().epoch());
        assertEquals(3,catalog.visible(back.view(),"d1").version());
        for (String id : java.util.List.of("d2","d3","d4")) assertNull(catalog.visible(back.view(),id));
        for (int seq=99; seq<=107; seq++) assertNotNull(store.read("delta:"+seq));
        assertThrows(IllegalStateException.class,() -> catalog.publish(start,null,one,ready("G0",one),"old",F));
    }

    private GenerationRoute freeze(ProjectionCatalog catalog,String op) {
        var route = catalog.current();
        var draining = route.transition(DRAINING);
        catalog.move(route,draining,op+"Drain",F);
        catalog.move(draining,draining.transition(FROZEN),op+"Freeze",F);
        return catalog.current();
    }
}
