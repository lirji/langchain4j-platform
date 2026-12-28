package com.lrj.platform.knowledge.generation;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.ObjectMapper;
import static com.lrj.platform.knowledge.generation.GenerationBuildService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 大目录、重复和中断时只确认完整扫描之后的页。 */
class ProjectionWindowV9Test {
    private static final String H="1".repeat(64);
    private static final int COUNT=8323;
    private final Job start=new Job("run","G0",7,0,H,"G1",H,100,"",100,Phase.SCAN,"worker",1,1000);

    private static final ObjectMapper JSON=new ObjectMapper();
    private String id(int i) { return "item-"+(100000+i); }
    private String document(String id) {
        return JSON.writeValueAsString(new ProjectionCatalog.Document(id,1,"revision",1,false));
    }
    private Job cursor(String id) { return start.change("resumed",2,2000,id,100,Phase.SCAN); }

    private Map<String,Object> verifyScan(CatalogStore store) {
        var checks=new AtomicInteger();
        Job job=start;
        int scans=0, pages=0, items=0;
        ProjectionWindow window=null;
        do {
            if (window==null || !window.contains(job)) {
                window=ProjectionWindow.scan(store,job,checks::incrementAndGet);
                scans++;
            }
            var ids=window.page(job,29);
            assertFalse(ids.isEmpty());
            assertTrue(ids.size()<=29);
            for (String value:ids) assertEquals(id(items++),value);
            job=cursor(ids.getLast());
            pages++;
        } while (!window.complete(job.cursor()));
        assertEquals(COUNT,items);
        assertEquals(2,scans);
        assertTrue(checks.get()>=2*scans+scans*(COUNT/256));
        assertFalse(window.contains(start));
        return Map.of("items",items,"scans",scans,"pages",pages,"pageLimit",29,"window",ProjectionWindow.CAPACITY,
                "last",job.cursor(),"production","HOLD");
    }

    @Test void overlappingBatchesAndDifferentRunsCannotSkipAKey() {
        var store=mock(CatalogStore.class);
        var input=new ArrayList<String>();
        for (int i=0;i<COUNT;i++) { input.add(id(i)); input.add(id(i)); }
        Collections.shuffle(input,new Random(8537));
        doAnswer(call->{
            BiConsumer<String,String> visitor=call.getArgument(0);
            input.forEach(id->visitor.accept(id,document(id)));
            return null;
        }).when(store).visitDocuments(any());
        verifyScan(store);
        var window=ProjectionWindow.scan(store,start,()->{});
        var other=new Job("other","G0",7,0,H,"G1",H,100,"",100,Phase.SCAN,"worker",1,1000);
        assertFalse(window.contains(other));
        assertFalse(window.contains(cursor(id(ProjectionWindow.CAPACITY-1))));
        assertThrows(IllegalStateException.class,()->window.page(other,1));
        assertThrows(IllegalStateException.class,()->window.page(start,65));
    }

    @Test void cancelledAndInterruptedScansPublishNothing() {
        var store=mock(CatalogStore.class);
        var seen=new AtomicInteger();
        doAnswer(call->{
            BiConsumer<String,String> visitor=call.getArgument(0);
            for (int i=0;i<COUNT;i++) {
                String id=id(seen.incrementAndGet());
                visitor.accept(id,document(id));
            }
            return null;
        }).when(store).visitDocuments(any());
        assertThrows(IllegalStateException.class,()->ProjectionWindow.scan(store,start,()->{
            if (seen.get()>0) throw new IllegalStateException("lost lease");
        }));
        assertEquals(256,seen.get());
        doAnswer(call->{
            call.<BiConsumer<String,String>>getArgument(0).accept(id(20),document(id(20)));
            throw new IllegalStateException("lost cursor");
        }).when(store).visitDocuments(any());
        assertThrows(IllegalStateException.class,()->ProjectionWindow.scan(store,start,()->{}));
        doNothing().when(store).visitDocuments(any());
        var empty=ProjectionWindow.scan(store,start,()->{});
        assertTrue(empty.complete(""));
        assertTrue(empty.page(start,30).isEmpty());
    }

    @Test @EnabledIfEnvironmentVariable(named="V9_REDIS_PORT",matches="[0-9]+")
    void redisBoundedScan() throws Exception {
        var factory=new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("V9_REDIS_PORT")));
        factory.afterPropertiesSet();
        var redis=new StringRedisTemplate(factory);
        String prefix="window-"+UUID.randomUUID()+":";
        String key=prefix+"rag:v9:{QQ}:catalog";
        try {
            var batch=new HashMap<String,String>();
            for (int i=COUNT-1;i>=0;i--) {
                batch.put("doc:"+id(i),document(id(i)));
                batch.put("other:"+id(i),"ignored");
                if (i%200==0) {
                    redis.<String,String>opsForHash().putAll(key,batch);
                    batch.clear();
                }
            }
            var record=verifyScan(new CatalogStore.Redis(redis,prefix,"A"));
            if (Boolean.getBoolean("v9.export.synthetic"))
                new ObjectMapper().writeValue(java.nio.file.Path.of("target","v9-paging.json").toFile(),record);
        } finally { redis.delete(key); factory.destroy(); }
    }
}
