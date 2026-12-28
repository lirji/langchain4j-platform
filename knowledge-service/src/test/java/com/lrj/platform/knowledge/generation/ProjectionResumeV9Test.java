package com.lrj.platform.knowledge.generation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;
import static com.lrj.platform.knowledge.generation.GenerationBuildService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 基线两个文档。先到达的同文档后继可复用，不能据此越过未核实的日志。 */
class ProjectionResumeV9Test {
    private static final String H = "1".repeat(64);
    private static final GenerationSpec SPEC = new GenerationSpec(Map.of("limit","512"),H,H,H,
            new GenerationSpec.Space("local",H,H,H,"q","d",16,true,"cosine"));
    private CatalogStore store;
    private ProjectionCatalog catalog;
    private final AtomicInteger calls = new AtomicInteger();

    private void init(CatalogStore storage) {
        store = storage;
        catalog = new ProjectionCatalog(store,"A");
        catalog.initialize(new GenerationRoute("A","G0",7,0,98,GenerationRoute.Gate.OPEN,false,SPEC),"init",H);
    }
    private Projection project(Document doc, String generation) {
        return new Projection("A",generation,SPEC.fingerprint(),doc.id(),doc.version(),doc.revision(),
                generation+"-"+doc.revision(),3,3);
    }
    private Document publish(String id, Document old, boolean deleted) {
        var route = catalog.current();
        long version = old == null ? 1 : old.version() + (deleted ? 0 : 1);
        var doc = new Document(id,version,id+"-"+version,route.sequence()+1,deleted);
        catalog.publish(route,old,doc,deleted ? null : project(doc,"G0"),"publish"+doc.sequence(),H);
        return doc;
    }
    private GenerationBuildService service() { return new GenerationBuildService(store,"A","G1",SPEC); }
    private ProjectionWorker worker() {
        return new ProjectionWorker(service(),(doc,target,check) -> {
            check.run();
            calls.incrementAndGet();
            return project(doc,target.generation());
        });
    }

    @Test void memory() throws Exception { exercise(new CatalogStore.Memory()); }

    @Test @EnabledIfEnvironmentVariable(named="V9_REDIS_PORT",matches="[0-9]+")
    void redis() throws Exception {
        var factory = new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("V9_REDIS_PORT")));
        factory.afterPropertiesSet();
        var redis = new StringRedisTemplate(factory);
        String prefix = "resume-"+UUID.randomUUID()+":";
        try { exercise(new CatalogStore.Redis(redis,prefix,"A")); }
        finally { redis.delete(prefix+"rag:v9:{QQ}:catalog"); factory.destroy(); }
    }

    private void exercise(CatalogStore storage) throws Exception {
        init(storage);
        var a = publish("d1",null,false);
        var b = publish("d2",null,false);
        var start = service().create("run");
        assertEquals(start,service().create("run"));
        assertThrows(IllegalStateException.class,() -> service().create("another"));
        var page = worker().page("first",10000,1);
        assertEquals("d1",page.cursor());
        assertEquals(Phase.SCAN,page.phase());
        // 新文档落在已扫游标之前，另一个文档在扫描前已删除。
        var fresh = publish("a",null,false);
        var v2 = publish("d1",a,false);
        publish("d2",b,true);
        var v3 = publish("d1",v2,false);
        var active = catalog.current();
        var replay = worker().page("second",10000,1);
        assertEquals(Phase.REPLAY,replay.phase());
        assertEquals(100,replay.applied());
        var water = new ArrayList<Long>();
        for (int i=0;i<4;i++) water.add(worker().page("third",10000,1).applied());
        assertEquals(List.of(101L,102L,103L,104L),water);
        var end = worker().page("again",10000,1);
        assertEquals(104,end.applied());
        assertEquals(3,calls.get());
        assertEquals(active,catalog.current());
        assertEquals(4,catalog.builds("G1"));
        var candidate = new GenerationRoute("A","G1",8,0,104,GenerationRoute.Gate.FROZEN,true,SPEC);
        assertEquals(project(v3,"G1"),catalog.checked(candidate,v3));
        assertEquals(project(fresh,"G1"),catalog.checked(candidate,fresh));
        assertNull(catalog.visible(active.view(),"d2"));
        assertEquals(project(v3,"G0"),catalog.visible(active.view(),"d1"));
        if (storage instanceof CatalogStore.Redis && Boolean.getBoolean("v9.export.synthetic"))
            new ObjectMapper().writeValue(java.nio.file.Path.of("target","v9-rebuild.json").toFile(),
                    Map.of("base",start.base(),"water",water,"calls",calls.get(),"builds",catalog.builds("G1"),
                            "source",catalog.current().generation(),"epoch",active.epoch(),"applied",end.applied(),
                            "phase",end.phase(),"released",end.idle()));
    }

    @Test void postBaselineChangesNeedTheirOwnDeltasEvenBeforeFirstScan() {
        var memory=spy(new CatalogStore.Memory());
        init(memory);
        var old=publish("older",null,false);
        var job=service().create("finite");
        for (int i=0;i<129;i++) publish("new"+i,null,false);
        publish("older",old,true);
        var window=ProjectionWindow.scan(memory,job,()->{});
        assertTrue(window.page(job,10).isEmpty());
        assertTrue(window.complete(job.cursor()));
        doAnswer(call->{
            List<String> fields=call.getArgument(0);
            return fields.stream().map(field->field.equals("delta:109")?null:memory.read(field)).toList();
        }).when(memory).readAll(anyList());
        var error=assertThrows(IllegalStateException.class,()->worker().page("scan",10000,1));
        assertEquals("INDEX_DELTA_GAP",error.getMessage());
        assertEquals(Phase.SCAN,service().status().phase());
        assertEquals(job.base(),service().status().applied());
        assertEquals(0,calls.get());
    }

    @Test void scanOnceAcrossPagesAndCatchNewTailByDelta() {
        var memory=spy(new CatalogStore.Memory());
        init(memory);
        for (int i=0;i<33;i++) publish("d"+(100+i),null,false);
        var start=service().create("scan");
        var worker=worker();
        var first=worker.page("one",10000,2);
        assertEquals("d101",first.cursor());
        var late=publish("z",null,false);
        var beforeCursor=publish("a",null,false);
        var state=first;
        for (int i=1;i<17;i++) state=worker.page("next",10000,2);
        assertEquals(Phase.REPLAY,state.phase());
        assertEquals(start.base(),state.applied());
        assertEquals("d132",state.cursor());
        assertEquals(33,calls.get());
        verify(memory,times(1)).documents();
        var done=worker.page("changes",10000,2);
        assertEquals(beforeCursor.sequence(),done.applied());
        assertEquals(35,calls.get());
        assertEquals(project(late,"G1"),service().existing(done,late));
        assertEquals(project(beforeCursor,"G1"),service().existing(done,beforeCursor));
    }

    @Test void cancellationAndLeaseTakeoverFenceLateWorkers() {
        var memory = spy(new CatalogStore.Memory());
        init(memory);
        var doc = publish("doc",null,false);
        service().create("run");
        long now = System.currentTimeMillis();
        doReturn(now).when(memory).nowMillis();
        var old = service().claim("one",30000);
        assertThrows(IllegalStateException.class,() -> service().claim("two",30000));
        doReturn(now+30001).when(memory).nowMillis();
        var replacement = service().claim("two",30000);
        assertTrue(replacement.fence()>old.fence());
        assertThrows(IllegalStateException.class,() -> service().advance(old,doc,null,project(doc,"G1"),Map.of()));
        var cancelled = service().cancel("run");
        assertEquals(cancelled,service().cancel("run"));
        assertThrows(IllegalStateException.class,() -> service().release(replacement));
        assertThrows(IllegalStateException.class,() -> worker().page("late",10000,1));
        assertEquals(0,catalog.builds("G1"));
    }

    @Test void concurrentOverwriteRejectsOldSinkResult() {
        init(new CatalogStore.Memory());
        var doc = publish("doc",null,false);
        service().create("run");
        var worker = new ProjectionWorker(service(),(d,target,guard) -> {
            publish("doc",doc,false);
            return project(d,"G1");
        });
        assertThrows(IllegalStateException.class,() -> worker.page("writer",10000,1));
        assertEquals("",service().status().cursor());
        assertEquals(0,catalog.builds("G1"));
    }

    @Test void gapAndWrongSequenceCannotAdvance() {
        var memory = spy(new CatalogStore.Memory());
        init(memory);
        service().create("run");
        worker().page("scan",10000,1);
        publish("a",null,false);
        publish("b",null,false);
        var wrong = store.read("delta:100");
        doReturn(null).when(memory).read("delta:99");
        assertThrows(IllegalStateException.class,() -> worker().page("gap",10000,1));
        assertEquals(98,service().status().applied());
        doReturn(wrong).when(memory).read("delta:99");
        assertThrows(IllegalStateException.class,() -> new ChangeReplay(store).next(98));
    }
}
