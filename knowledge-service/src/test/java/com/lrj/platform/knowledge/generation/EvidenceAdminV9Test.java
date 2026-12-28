package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.DocumentSplitterFactory;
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
            var api=new EvidenceAdminController(redis,env,new InMemoryDocumentRegistry(),splitter,new DocumentParsingProperties());
            var command=new Command(Operation.SUBMIT,1,null,new Definition(List.of(),List.of()),null);
            var json=new ObjectMapper();
            var submit=json.readValue(json.writeValueAsString(command),Command.class);
            assertEquals(403,api.apply(key,submit).getStatusCode().value());
            TenantContext.set(new TenantContext.Tenant("A","writer",Set.of("ingest","v9.template.submit","v9.template.review")));
            assertEquals(403,api.apply("wrong",submit).getStatusCode().value());
            var digest=((Submission)api.apply(key,submit).getBody()).digest();
            var approve=new Command(Operation.REVIEW,1,digest,null,Decision.APPROVE);
            assertEquals(403,api.apply(key,approve).getStatusCode().value());
            TenantContext.set(new TenantContext.Tenant("A","reviewer",Set.of("ingest","v9.template.review","v9.template.bootstrap")));
            assertEquals(403,api.apply(key,submit).getStatusCode().value());
            assertEquals(200,api.apply(key,approve).getStatusCode().value());
            var artifacts=new GenerationSpec.Artifacts(h,h,h,h,digest,h,h,
                    new GenerationSpec.Space("local",h,h,h,"q","d",16,true,"cosine"));
            env.setProperty("app.rag.v9.artifacts",json.writeValueAsString(artifacts));
            var bootstrap=new Command(Operation.BOOTSTRAP,1,digest,null,null);
            assertEquals(200,api.apply(key,bootstrap).getStatusCode().value());
            var catalog=new ProjectionCatalog(new CatalogStore.Redis(redis,prefix,"A"),"A");
            assertEquals(GenerationSpec.from(splitter,new DocumentParsingProperties(),artifacts),catalog.current().spec());
        } finally {
            TenantContext.clear();
            redis.delete(prefix+"rag:v9:{QQ}:catalog");
            factory.destroy();
        }
    }
}
