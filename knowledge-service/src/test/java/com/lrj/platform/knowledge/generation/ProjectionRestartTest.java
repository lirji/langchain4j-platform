package com.lrj.platform.knowledge.generation;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;
import static org.junit.jupiter.api.Assertions.*;

/** 脚本跨两次 Maven 执行重启 Redis。第二个 JVM 只读目录恢复，不从测试文件取游标。 */
class ProjectionRestartTest {
    private static final String H = "1".repeat(64);
    private static final GenerationSpec SPEC = new GenerationSpec(Map.of("limit","512"),H,H,H,
            new GenerationSpec.Space("local",H,H,H,"q","d",16,true,"cosine"));

    private Projection ready(Document doc, String generation) {
        return new Projection("A",generation,SPEC.fingerprint(),doc.id(),doc.version(),doc.revision(),
                generation+doc.revision(),3,3);
    }

    @Test @EnabledIfEnvironmentVariable(named="V9_REDIS_PORT",matches="[0-9]+")
    void resumeAcrossProcesses() {
        var factory = new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("V9_REDIS_PORT")));
        factory.afterPropertiesSet();
        try {
            String prefix = System.getenv("V9_RECOVERY_PREFIX");
            assertTrue(prefix.matches("v9-restart-[0-9a-f]{32}:"));
            var store = new CatalogStore.Redis(new StringRedisTemplate(factory),prefix+"rebuild:","A");
            var catalog = new ProjectionCatalog(store,"A");
            var service = new GenerationBuildService(store,"A","G1",SPEC);
            var worker = new ProjectionWorker(service,(doc,target,guard) -> {
                guard.run();
                return ready(doc,"G1");
            });
            var a = new Document("a",1,"a1",1,false);
            var b = new Document("b",1,"b1",2,false);
            if (!Boolean.getBoolean("v9.restart.resume")) {
                catalog.initialize(new GenerationRoute("A","G0",1,0,0,GenerationRoute.Gate.OPEN,false,SPEC),"init",H);
                catalog.publish(catalog.current(),null,a,ready(a,"G0"),"a",H);
                catalog.publish(catalog.current(),null,b,ready(b,"G0"),"b",H);
                service.create("restart");
                assertEquals("a",worker.page("first",30000,1).cursor());
                catalog.publish(catalog.current(),a,new Document("a",1,"a1",3,true),null,"delete",H);
                // 模拟进程在取得新页租约后退出，恢复者必须等旧租约到期。
                service.claim("crashed",2000);
            } else {
                var prior = service.status();
                assertEquals("a",prior.cursor());
                assertEquals("crashed",prior.owner());
                assertEquals(1,catalog.builds("G1"));
                assertEquals(2,worker.page("resume",30000,1).applied());
                var done = worker.page("resume",30000,1);
                assertEquals(3,done.applied());
                assertTrue(done.idle() && done.fence()>prior.fence());
                assertEquals(3,catalog.builds("G1"));
                assertEquals("G0",catalog.current().generation());
                assertNull(catalog.visible(catalog.current().view(),"a"));
            }
        } finally { factory.destroy(); }
    }
}
