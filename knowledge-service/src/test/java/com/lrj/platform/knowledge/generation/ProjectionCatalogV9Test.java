package com.lrj.platform.knowledge.generation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.util.Map;
import java.util.*;
import java.time.*;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.ObjectMapper;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;
import static com.lrj.platform.knowledge.generation.GenerationRoute.Gate.*;
import static org.junit.jupiter.api.Assertions.*;

class ProjectionCatalogV9Test {
    private static final String F = "1".repeat(64);
    private static final GenerationSpec SPEC = new GenerationSpec(Map.of("limit","512","mode","recursive"),F,F,F,
            new GenerationSpec.Space("local",F,F,F,"q","d",16,true,"cosine"));

    @Test void memory() throws Exception { exercise(new CatalogStore.Memory(),null,null); }

    @Test @EnabledIfEnvironmentVariable(named="V9_REDIS_PORT",matches="[0-9]+")
    void redis() throws Exception {
        var factory = new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("V9_REDIS_PORT")));
        factory.afterPropertiesSet();
        factory.start();
        var redis = new StringRedisTemplate(factory);
        String prefix = "v9-test-" + UUID.randomUUID() + ":";
        try {
            var others=new HashMap<String,GenerationRoute>();
            for (String tenant:List.of("B","public")) {
                var other=new ProjectionCatalog(new CatalogStore.Redis(redis,prefix,tenant),tenant);
                var initial=new GenerationRoute(tenant,"G0",7,0,99,OPEN,false,SPEC);
                other.initialize(initial,"init",F);
                var doc=new Document("d1",1,"r-"+tenant,100,false);
                other.publish(initial,null,doc,new Projection(tenant,"G0",SPEC.fingerprint(),"d1",1,doc.revision(),
                        "private-"+tenant,3,3),"publish",F);
                others.put(tenant,other.current());
            }
            exercise(new CatalogStore.Redis(redis,prefix,"A"),prefix,redis);
            others.forEach((tenant,route)->{
                var other=new ProjectionCatalog(new CatalogStore.Redis(redis,prefix,tenant),tenant);
                assertEquals(route,other.current());
                assertEquals("private-"+tenant,other.visible(route.view(),"d1").artifact());
            });
            assertNull(new CatalogStore.Redis(redis,prefix,"a").read("route"));
        } finally {
            for (String tenant:List.of("QQ","Qg","cHVibGlj")) redis.delete(prefix+"rag:v9:{"+tenant+"}:catalog");
            factory.destroy();
        }
    }

    private Projection ready(String generation, Document doc) {
        return new Projection("A",generation,SPEC.fingerprint(),doc.id(),doc.version(),doc.revision(),
                generation + doc.revision(),3,3);
    }

    private void exercise(CatalogStore store,String prefix,StringRedisTemplate redis) throws Exception {
        var catalog = new ProjectionCatalog(store,"A");
        assertThrows(IllegalStateException.class,catalog::current);
        var start = new GenerationRoute("A","G0",7,0,96,OPEN,false,SPEC);
        assertThrows(IllegalStateException.class,() -> store.commit(new CatalogStore.Change(
                "expired",F,Map.of("route",""),Map.of("route","unsafe"),"unsafe",1)));
        assertNull(store.read("route"));
        catalog.initialize(start,"init",F);
        var one = new Document("d1",1,"r1",99,false);
        var early=new Document("d2",1,"early",97,false);
        var middle=new Document("d2",2,"middle",98,false);
        var two = new Document("d2",3,"r2",100,false);
        catalog.publish(start,null,early,ready("G0",early),"early",F);
        catalog.publish(catalog.current(),early,middle,ready("G0",middle),"middle",F);
        catalog.publish(catalog.current(),null,one,ready("G0",one),"create1",F);
        catalog.publish(catalog.current(),middle,two,ready("G0",two),"create2",F);
        assertThrows(IllegalStateException.class,() -> catalog.initialize(
                new GenerationRoute("A","G2",7,0,98,OPEN,false,SPEC),"init",F));
        var base = catalog.current();
        var history=new ArrayList<Map<String,Object>>();
        history.add(observe(catalog));
        var candidate = new GenerationRoute("A","G1",8,0,100,OPEN,false,SPEC);
        var updated = new Document("d1",2,"r3",101,false);
        catalog.publish(base,one,updated,ready("G0",updated),"update",F);
        var deleted=new Document("d2",3,"r2",102,true);
        catalog.publish(catalog.current(),two,deleted,null,"delete",F);
        assertThrows(IllegalStateException.class,() -> catalog.register(base,candidate,one,ready("G1",one),"late",F));
        assertNull(catalog.visible(base.view(),"d2"));
        var three = new Document("d3",1,"r4",103,false);
        catalog.publish(catalog.current(),null,three,ready("G0",three),"create3",F);
        catalog.register(catalog.current(),candidate,updated,ready("G1",updated),"project1",F);
        catalog.register(catalog.current(),candidate,three,ready("G1",three),"project3",F);
        catalog.register(catalog.current(),candidate,updated,ready("G1",updated),"project1",F);
        assertEquals(2,catalog.builds("G1"));
        history.add(observe(catalog));
        var frozen = freeze(catalog,"forward");
        var active = frozen.activate(frozen,103,"G1",SPEC);
        var baseline=List.of(one,two,one);
        var changes=List.of(deleted,updated,deleted,three);
        var inventory=Map.of("d1","G1r3","d3","G1r4");
        var watermark=new MigrationAudit.Watermark(100);
        assertEquals(100,watermark.acknowledge(102));
        assertEquals(102,watermark.acknowledge(101));
        assertEquals(102,watermark.acknowledge(102));
        assertEquals(103,watermark.acknowledge(103));
        var clock=Clock.systemUTC();
        var expiry=clock.instant().plusSeconds(300);
        assertThrows(IllegalStateException.class,()->MigrationAudit.verify(store,frozen,active,100,baseline,
                List.of(deleted,three),inventory,p->true,clock,expiry));
        assertThrows(IllegalStateException.class,()->MigrationAudit.verify(store,frozen,active,100,baseline,
                changes,Map.of("d1","G1r3","d3","G1r4","orphan","extra"),p->true,clock,expiry));
        assertThrows(IllegalStateException.class,()->MigrationAudit.verify(store,frozen,active,100,baseline,
                changes,inventory,p->!p.document().equals("d1"),clock,expiry));
        assertThrows(IllegalStateException.class,()->MigrationAudit.verify(store,frozen,active,100,baseline,
                changes,inventory,p->true,clock,Instant.EPOCH));
        var proof=MigrationAudit.verify(store,frozen,active,100,baseline,changes,inventory,p->true,clock,expiry);
        assertThrows(IllegalStateException.class,() -> catalog.activate(proof,"unsealed",F));
        assertThrows(IllegalStateException.class,() -> catalog.move(frozen,active,"bypass",F));
        catalog.seal(proof,"seal",F);
        assertThrows(IllegalStateException.class,() -> catalog.register(frozen,candidate,updated,ready("G1",updated),"late2",F));
        if (prefix!=null) {
            // 独立 JVM 在目录提交后、向父进程交回执前退出。父进程只能用原操作号查证。
            var child=new ProcessBuilder(System.getProperty("java.home")+"/bin/java","-cp",
                    System.getProperty("java.class.path"),CrashAfterCommit.class.getName(),prefix)
                    .inheritIO().start();
            try {
                assertTrue(child.waitFor(30,TimeUnit.SECONDS));
                assertEquals(71,child.exitValue());
                assertEquals(active,catalog.current());
            } finally { if (child.isAlive()) child.destroyForcibly(); }
        }
        String receipt = catalog.activate(proof,"activate",F);
        assertThrows(IllegalStateException.class,()->catalog.activate(proof,"competitor",F));
        var restarted = new ProjectionCatalog(store,"A");
        assertEquals(receipt,restarted.activate(proof,"activate",F));
        assertThrows(IllegalStateException.class,() -> restarted.activate(proof,"activate","2".repeat(64)));
        assertThrows(IllegalStateException.class,() -> restarted.visible(base.view(),"d1"));
        assertEquals("G1",restarted.visible(active.view(),"d1").generation());
        history.add(observe(restarted));
        var latest = new Document("d1",3,"r5",104,false);
        catalog.publish(active,updated,latest,ready("G1",latest),"update2",F);
        var deleted3=new Document("d3",1,"r4",105,true);
        catalog.publish(catalog.current(),three,deleted3,null,"delete3",F);
        var four = new Document("d4",1,"r6",106,false);
        catalog.publish(catalog.current(),null,four,ready("G1",four),"create4",F);
        catalog.register(catalog.current(),start,latest,ready("G0",latest),"reverse1",F);
        history.add(observe(catalog));
        var stale = freeze(catalog,"reverse");
        var fallback=stale.activate(stale,106,"G0",SPEC);
        var at103=List.of(updated,deleted,three);
        var at106=List.of(latest,deleted3,four);
        var reverse=Map.of("d1","G0r5","d4","G0r6");
        assertThrows(IllegalStateException.class,()->MigrationAudit.verify(store,stale,fallback,103,at103,
                at106,reverse,p->true,clock,expiry));
        catalog.register(stale,start,four,ready("G0",four),"reverse4",F);
        var outdated=MigrationAudit.verify(store,stale,fallback,103,at103,at106,reverse,p->true,clock,expiry);
        byte[] backup=redis==null?null:redis.dump(prefix+"rag:v9:{QQ}:catalog");
        catalog.seal(outdated,"seal106",F);
        var deleted4=new Document("d4",1,"r6",107,true);
        catalog.publish(stale,four,deleted4,null,"delete4",F);
        assertThrows(IllegalStateException.class,() -> catalog.activate(outdated,"bad",F));
        history.add(observe(catalog));
        var current = catalog.current();
        var back = current.activate(current,107,"G0",SPEC);
        catalog.unseal(current,outdated,"invalidate",F);
        var at107=List.of(latest,deleted3,four,deleted4);
        assertThrows(IllegalStateException.class,()->MigrationAudit.verify(store,stale,fallback,103,at103,
                at107,reverse,p->true,clock,expiry));
        if (redis!=null) {
            String restored=prefix+"restore:";
            String key=restored+"rag:v9:{QQ}:catalog";
            redis.restore(key,Objects.requireNonNull(backup),0,TimeUnit.SECONDS);
            try {
                var older=new CatalogStore.Redis(redis,restored,"A");
                assertEquals(stale,new ProjectionCatalog(older,"A").current());
                assertNull(older.read("delta:107"));
                assertThrows(IllegalStateException.class,()->MigrationAudit.verify(older,current,back,103,
                        at103,at107,Map.of("d1","G0r5"),p->true,clock,expiry));
                assertEquals(stale,new ProjectionCatalog(older,"A").current());
            } finally { redis.delete(key); }
        }
        var repaired=MigrationAudit.verify(store,current,back,103,at103,at107,Map.of("d1","G0r5"),p->true,clock,expiry);
        catalog.seal(repaired,"seal107",F);
        catalog.activate(repaired,"rollback",F);
        history.add(observe(new ProjectionCatalog(store,"A")));
        if (redis!=null && Boolean.getBoolean("v9.export.synthetic")) {
            var json=new ObjectMapper();
            var events=new ArrayList<Document>();
            for(int i=101;i<=107;i++) events.add(json.readValue(store.read("delta:"+i),Document.class));
            json.writeValue(java.nio.file.Path.of("target","v9-roundtrip.json").toFile(),
                    Map.of("views",history,"events",events));
        }
        assertEquals(9,catalog.current().epoch());
        assertEquals(3,catalog.visible(back.view(),"d1").version());
        for (String id : java.util.List.of("d2","d3","d4")) assertNull(catalog.visible(back.view(),id));
        for (int seq=99; seq<=107; seq++) assertNotNull(store.read("delta:"+seq));
        assertThrows(IllegalStateException.class,() -> catalog.publish(start,null,one,ready("G0",one),"old",F));
    }

    private Map<String,Object> observe(ProjectionCatalog catalog) {
        var route=catalog.current();
        var visible=new TreeMap<String,String>();
        for (String id:List.of("d1","d2","d3","d4")) {
            var hit=catalog.visible(route.view(),id);
            if (hit!=null) visible.put(id,hit.version()+"/"+hit.artifact());
        }
        return Map.of("tenant",route.partition(),"generation",route.generation(),"epoch",route.epoch(),
                "sequence",route.sequence(),"visible",visible);
    }

    static final class CrashAfterCommit {
        public static void main(String[] args) {
            if (args.length!=1 || !args[0].matches("v9-test-[0-9a-f-]{36}:")) throw new IllegalArgumentException();
            var factory=new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("V9_REDIS_PORT")));
            factory.afterPropertiesSet();
            var store=new CatalogStore.Redis(new StringRedisTemplate(factory),args[0],"A");
            var proof=new ObjectMapper().readValue(store.read("seal:G1"),Seal.class);
            new ProjectionCatalog(store,"A").activate(proof,"activate",F);
            Runtime.getRuntime().halt(71);
        }
    }

    private GenerationRoute freeze(ProjectionCatalog catalog,String op) {
        var route = catalog.current();
        var draining = route.transition(DRAINING);
        catalog.move(route,draining,op+"Drain",F);
        catalog.move(draining,draining.transition(FROZEN),op+"Freeze",F);
        return catalog.current();
    }
}
