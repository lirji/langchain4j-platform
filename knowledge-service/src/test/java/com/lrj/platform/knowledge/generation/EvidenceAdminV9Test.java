package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.*;
import com.lrj.platform.security.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.ObjectMapper;
import java.util.*;
import static com.lrj.platform.knowledge.generation.EvidenceAdminController.*;
import static com.lrj.platform.knowledge.generation.TableTemplateRegistry.*;
import static org.junit.jupiter.api.Assertions.*;

class EvidenceAdminV9Test {
    @Test void inspectOneReceiptWithoutOpeningGate() {
        var store=new CatalogStore.Memory();
        String h="1".repeat(64);
        var spec=new GenerationSpec(Map.of("limit","512","mode","recursive"),h,h,h,
                new GenerationSpec.Space("local",h,h,h,"q","d",16,true,"cosine"));
        var paused=new GenerationRoute("A","G1",4,3,17,GenerationRoute.Gate.SUSPENDED,true,spec);
        var change=new CatalogStore.Change("audit",h,Map.of("route",""),
                Map.of("route",new ObjectMapper().writeValueAsString(paused)),"sensitive_result");
        store.commit(change);
        String expected=GenerationSpec.hash(List.of("receipt/1","A","audit",change.recorded()));
        var view=receiptView(store,"A","audit",expected);
        assertEquals("MATCH",view.receipt());
        assertFalse(view.submitEnabled());
        assertFalse(view.toString().contains("sensitive_result"));
        assertEquals("MISMATCH",receiptView(store,"A","audit",h).receipt());
        assertEquals("UNKNOWN",receiptView(store,"A","missing",expected).receipt());
        assertThrows(IllegalStateException.class,()->receiptView(store,"B","audit",expected));
        assertEquals(paused,new ProjectionCatalog(store,"A").current());
    }

    @Test @EnabledIfEnvironmentVariable(named="V9_REDIS_PORT",matches="[0-9]+")
    void twoPersonBootstrap() {
        var factory=new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("V9_REDIS_PORT")));
        factory.afterPropertiesSet();
        String key=UUID.randomUUID().toString(), prefix="admin-"+key+":", h="1".repeat(64);
        var redis=new StringRedisTemplate(factory);
        try {
            var env=new MockEnvironment().withProperty("app.rag.v9.partition","A")
                    .withProperty("app.rag.v9.source-type","orders").withProperty("app.rag.v9.admin-token",key)
                    .withProperty("app.rag.v9.prefix",prefix).withProperty("app.rag.registry.store","redis")
                    .withProperty("app.rag.runtime.legacy-write-enabled","false");
            var splitter=new DocumentSplitterFactory("recursive","chars",120,2,0,null,"recursive",120,0,1,95,120,0,null);
            var docs=new InMemoryDocumentRegistry();
            var api=new EvidenceAdminController(redis,env,docs,splitter,new DocumentParsingProperties(),
                    new InMemoryIngestionJobStore(),new InMemoryDocumentSourceStore());
            var command=new Command(Operation.SUBMIT,1,null,new Definition(List.of(),List.of()),null);
            var json=new ObjectMapper();
            var submit=json.readValue(json.writeValueAsString(command),Command.class);
            assertEquals(403,api.apply(key,submit).getStatusCode().value());
            TenantContext.set(new TenantContext.Tenant("A","writer",Set.of("ingest","v9.template.submit","v9.template.review")));
            assertEquals(403,api.apply("wrong",submit).getStatusCode().value());
            assertEquals(403,api.inspect(key,Check.INVENTORY).getStatusCode().value());
            var digest=((Submission)api.apply(key,submit).getBody()).digest();
            var approve=new Command(Operation.REVIEW,1,digest,null,Decision.APPROVE);
            assertEquals(403,api.apply(key,approve).getStatusCode().value());
            TenantContext.set(new TenantContext.Tenant("A","reviewer",Set.of("ingest","v9.template.review","v9.template.bootstrap","v9.generation.inventory")));
            assertEquals(403,api.apply(key,submit).getStatusCode().value());
            assertEquals(200,api.apply(key,approve).getStatusCode().value());
            var artifacts=new GenerationSpec.Artifacts(h,h,h,h,digest,h,h,
                    new GenerationSpec.Space("local",h,h,h,"q","d",16,true,"cosine"));
            env.setProperty("app.rag.v9.artifacts",json.writeValueAsString(artifacts));
            var bootstrap=new Command(Operation.BOOTSTRAP,1,digest,null,null);
            assertEquals(200,api.apply(key,bootstrap).getStatusCode().value());
            assertEquals(200,api.apply(key,bootstrap).getStatusCode().value());
            var report=(LegacyInventory.Report)api.inspect(key,Check.INVENTORY).getBody();
            assertEquals("G1",report.status().generation());
            assertFalse(report.empty());
            assertEquals(403,api.inspect(key,Check.STATUS).getStatusCode().value());
            var occupied=new InMemoryDocumentRegistry();
            occupied.put(new DocumentInfo("prior","A","legacy","text/plain",1,1,1,java.time.Instant.now(),null));
            assertTrue(occupied.retireVersion("A","prior",1));
            // 独立目录只有墓碑，不能把面向用户的空结果当作首次建代资格。
            String other=prefix+"occupied:";
            env.setProperty("app.rag.v9.prefix",other);
            var blocked=new EvidenceAdminController(redis,env,occupied,splitter,new DocumentParsingProperties(),
                    new InMemoryIngestionJobStore(),new InMemoryDocumentSourceStore());
            var otherStore=new CatalogStore.Redis(redis,other,"A");
            var registry=new TableTemplateRegistry(otherStore,"A",(p,s,a)->a==Action.SUBMIT?"writer":"reviewer",
                    java.time.Clock.systemUTC());
            registry.submit("orders",1,submit.definition());
            registry.review("orders",1,digest,Decision.APPROVE);
            assertEquals(409,blocked.apply(key,bootstrap).getStatusCode().value());
            assertNull(otherStore.read("route"));
            assertEquals(403,api.inspect(key,Check.PREVIEW).getStatusCode().value());
            TenantContext.set(new TenantContext.Tenant("A","inspector",Set.of("ingest","v9.generation.preview","v9.generation.result")));
            assertEquals(503,api.inspect(key,Check.PREVIEW).getStatusCode().value());
            env.setProperty("app.rag.v9.review.operation","absent");
            env.setProperty("app.rag.v9.review.receipt-digest",h);
            var view=(ReceiptView)api.inspect(key,Check.PREVIEW).getBody();
            assertEquals("UNKNOWN",view.receipt());
            assertEquals(view,api.inspect(key,Check.RESULT).getBody());
            var catalog=new ProjectionCatalog(new CatalogStore.Redis(redis,prefix,"A"),"A");
            assertEquals(GenerationSpec.from(splitter,new DocumentParsingProperties(),artifacts),catalog.current().spec());
        } finally {
            TenantContext.clear();
            redis.delete(List.of(prefix+"rag:v9:{QQ}:catalog",prefix+"occupied:rag:v9:{QQ}:catalog"));
            factory.destroy();
        }
    }
}
