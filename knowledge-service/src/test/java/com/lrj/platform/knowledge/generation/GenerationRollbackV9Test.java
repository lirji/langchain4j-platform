package com.lrj.platform.knowledge.generation;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;
import static com.lrj.platform.knowledge.generation.GenerationRoute.Gate.*;
import static org.junit.jupiter.api.Assertions.*;

/** 用独立的提交记录复核往返，不能从候选目录反推期望清单。 */
class GenerationRollbackV9Test {
    private static final String H="1".repeat(64);
    private static final GenerationSpec SPEC=new GenerationSpec(Map.of("limit","512"),H,H,H,
            new GenerationSpec.Space("local",H,H,H,"q","d",16,true,"cosine"));
    private final List<Document> events=new ArrayList<>();
    private ProjectionCatalog catalog;
    private CatalogStore store;
    private boolean missing=true;
    private String prefix;
    private final List<Long> epochs=new ArrayList<>();
    private final List<Long> water=new ArrayList<>();

    @Test void expiredProofCannotActivateOrBlockExplicitUnseal() {
        var memory=new CatalogStore.Memory();
        var local=new ProjectionCatalog(memory,"A");
        var initial=new GenerationRoute("A","G0",7,0,98,OPEN,false,SPEC);
        local.initialize(initial,"init",H);
        var drain=initial.transition(DRAINING);
        var frozen=drain.transition(FROZEN);
        local.move(initial,drain,"drain",H);
        local.move(drain,frozen,"freeze",H);
        var next=frozen.activate(frozen,98,"G1",SPEC);
        var expired=new Seal(frozen,next,98,H,0,1,local.freezeId());
        assertThrows(IllegalStateException.class,()->local.seal(expired,"late",H));
        // 恢复已过期的封存快照，验证提交检查独立于封存检查。
        String raw=new tools.jackson.databind.ObjectMapper().writeValueAsString(expired);
        memory.commit(new CatalogStore.Change("snapshot",H,Map.of("route",memory.read("route"),"seal:G1",""),
                Map.of("seal:G1",raw),H));
        assertThrows(IllegalStateException.class,()->local.activate(expired,"lateSwitch",H));
        local.unseal(frozen,expired,"discard",H);
        assertEquals(frozen,local.current());
        var valid=new Seal(frozen,next,98,H,0,memory.nowMillis()+60000,local.freezeId());
        local.seal(valid,"oldWindow",H);
        local.move(frozen,initial,"reopen",H);
        local.move(initial,drain,"drain2",H);
        local.move(drain,frozen,"freeze2",H);
        assertThrows(IllegalStateException.class,()->local.activate(valid,"aba",H));
        local.unseal(frozen,valid,"invalidateWindow",H);
        assertThrows(IllegalStateException.class,()->local.seal(valid,"reseal",H));
    }

    @Test void memory() throws Exception { exercise(new CatalogStore.Memory()); }

    @Test @EnabledIfEnvironmentVariable(named="V9_REDIS_PORT",matches="[0-9]+")
    void redis() throws Exception {
        var factory=new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("V9_REDIS_PORT")));
        factory.afterPropertiesSet();
        var redis=new StringRedisTemplate(factory);
        prefix="rollback-"+UUID.randomUUID()+":";
        try { exercise(new CatalogStore.Redis(redis,prefix,"A")); }
        finally { redis.delete(prefix+"rag:v9:{QQ}:catalog"); factory.destroy(); }
    }

    private Projection project(Document doc,String target) {
        return new Projection("A",target,SPEC.fingerprint(),doc.id(),doc.version(),doc.revision(),
                target+"-"+doc.revision(),3,3);
    }

    private Document publish(String id,Document old,boolean deleted) {
        var route=catalog.current();
        long version=old==null ? 1 : old.version()+(deleted ? 0 : 1);
        var doc=new Document(id,version,id+"-"+version,route.sequence()+1,deleted);
        catalog.publish(route,old,doc,deleted ? null : project(doc,route.generation()),"pub"+doc.sequence(),H);
        events.add(doc);
        return doc;
    }

    private ProjectionWorker worker(GenerationBuildService service) {
        return new ProjectionWorker(service,(doc,target,check)->{
            check.run();
            if (missing && doc.id().equals("d4")) throw new IllegalStateException("SOURCE_MISSING");
            return project(doc,target.generation());
        });
    }

    private void freeze() {
        var route=catalog.current();
        var drain=route.transition(DRAINING);
        catalog.move(route,drain,"drain"+route.epoch(),H);
        catalog.move(drain,drain.transition(FROZEN),"freeze"+route.epoch(),H);
    }

    private Seal seal(String target,Document... live) {
        var frozen=catalog.current();
        var next=frozen.activate(frozen,frozen.sequence(),target,SPEC);
        var inventory=new HashMap<String,String>();
        for (var doc:live) inventory.put(doc.id(),target+"-"+doc.revision());
        var proof=MigrationAudit.verify(store,frozen,next,98,List.of(),events,inventory,
                item->true,Clock.systemUTC(),Instant.now().plusSeconds(60));
        catalog.seal(proof,"seal"+next.epoch()+"_"+next.sequence(),proof.manifest());
        return proof;
    }

    /** 仅在临时 Redis 目录上强制停止独立提交进程，模拟两个方向均未返回响应。 */
    public static final class LostReply {
        public static void main(String[] args) {
            if (args.length!=2 || !args[0].matches("rollback-[0-9a-f-]{36}:") || !args[1].matches("G[01]"))
                throw new IllegalArgumentException();
            var factory=new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("V9_REDIS_PORT")));
            factory.afterPropertiesSet();
            var storage=new CatalogStore.Redis(new StringRedisTemplate(factory),args[0],"A");
            var proof=new tools.jackson.databind.ObjectMapper().readValue(storage.read("seal:"+args[1]),Seal.class);
            new ProjectionCatalog(storage,"A").activate(proof,"activate"+proof.next().epoch(),proof.manifest());
            Runtime.getRuntime().halt(72);
        }
    }

    private void switchOnce(Seal proof) throws Exception {
        if (prefix!=null) {
            var child=new ProcessBuilder(System.getProperty("java.home")+"/bin/java","-cp",
                    System.getProperty("java.class.path"),LostReply.class.getName(),prefix,proof.next().generation())
                    .inheritIO().start();
            try {
                assertTrue(child.waitFor(30,java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(72,child.exitValue());
                assertEquals(proof.next(),catalog.current());
            } finally { if (child.isAlive()) child.destroyForcibly(); }
        }
        String op="activate"+proof.next().epoch();
        String result=catalog.activate(proof,op,proof.manifest());
        catalog=new ProjectionCatalog(store,"A");
        assertEquals(result,catalog.activate(proof,op,proof.manifest()));
        assertEquals(proof.next(),catalog.current());
        epochs.add(catalog.current().epoch());
    }

    private void exercise(CatalogStore storage) throws Exception {
        store=storage;
        catalog=new ProjectionCatalog(store,"A");
        catalog.initialize(new GenerationRoute("A","G0",7,0,98,OPEN,false,SPEC),"init",H);
        epochs.add(catalog.current().epoch());
        var first=catalog.current().admit("old",1);
        var d1=publish("d1",null,false);
        var d2=publish("d2",null,false);
        var forward=new GenerationBuildService(store,"A","G1",SPEC);
        forward.create("forward");
        worker(forward).page("scan",10000,8);
        var v2=publish("d1",d1,false);
        publish("d2",d2,true);
        var d3=publish("d3",null,false);
        worker(forward).page("catchup",10000,8);
        freeze();
        switchOnce(seal("G1",v2,d3));
        var second=catalog.current().admit("new",2);
        var v3=publish("d1",v2,false);
        publish("d3",d3,true);
        var d4=publish("d4",null,false);
        var reverse=new GenerationBuildService(store,"A","G0",SPEC);
        assertThrows(IllegalStateException.class,()->reverse.reverse("wrong","G1",7));
        water.add(reverse.reverse("reverse","G1",8).base());
        assertEquals(103,reverse.status().base());
        assertThrows(IllegalStateException.class,()->reverse.reverse("competing","G1",8));
        assertEquals(105,worker(reverse).page("replay",10000,2).applied());
        // 缺失原件时保留旧水位，模拟外部调用异常后由新进程接管。
        var lease=reverse.claim("missing",10000);
        assertThrows(IllegalStateException.class,()->worker(reverse).page("competitor",10000,1));
        reverse.release(lease);
        assertEquals("SOURCE_MISSING",assertThrows(IllegalStateException.class,
                ()->worker(reverse).page("broken",300,1)).getMessage());
        assertEquals(105,reverse.status().applied());
        water.add(reverse.status().applied());
        freeze();
        assertThrows(IllegalStateException.class,()->seal("G0",v3,d4));
        missing=false;
        var resumed=new GenerationBuildService(store,"A","G0",SPEC);
        assertEquals(105,resumed.reverse("reverse","G1",8).applied());
        try { Thread.sleep(350); } catch (InterruptedException ex) { throw new AssertionError(ex); }
        assertEquals(106,worker(resumed).page("recover",10000,1).applied());
        water.add(resumed.status().applied());
        var obsolete=seal("G0",v3,d4);
        publish("d4",d4,true);
        assertThrows(IllegalStateException.class,()->catalog.activate(obsolete,"stale",H));
        assertThrows(IllegalStateException.class,()->resumed.claim("sealed",10000));
        catalog.unseal(catalog.current(),obsolete,"unseal",H);
        assertEquals(107,worker(resumed).page("last",10000,1).applied());
        water.add(resumed.status().applied());
        switchOnce(seal("G0",v3));
        var back=catalog.current();
        assertEquals(9,back.epoch());
        assertEquals(107,back.sequence());
        assertThrows(IllegalStateException.class,()->back.verifyLive(first,1));
        assertThrows(IllegalStateException.class,()->back.verifyLive(second,2));
        assertEquals(Map.of("d1",project(v3,"G0")),catalog.visibleBatch(back.view(),List.of("d1","d2","d3","d4")));
        assertThrows(IllegalStateException.class,()->resumed.reverse("reverse","G1",8));
        if (store instanceof CatalogStore.Redis && Boolean.getBoolean("v9.export.synthetic")) {
            var visible=new TreeMap<String,Long>();
            catalog.visibleBatch(back.view(),List.of("d1","d2","d3","d4")).forEach((id,p)->visible.put(id,p.version()));
            new tools.jackson.databind.ObjectMapper().writeValue(java.nio.file.Path.of("target","v9-rollback.json").toFile(),
                    Map.of("epochs",epochs,"water",water,"visible",visible,"target",back.generation(),"sequence",back.sequence()));
        }
        assertEquals(107,forward.reverse("again","G0",9).base());
        assertEquals(107,worker(forward).page("reclaim",10000,1).applied());
    }
}
