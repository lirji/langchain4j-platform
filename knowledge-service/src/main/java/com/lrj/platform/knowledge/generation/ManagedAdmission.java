package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.ingest.job.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import java.util.*;

/** SQL 前保留写资格。未知提交不按超时释放，重试时按原请求身份恢复。 */
@Component
@ConditionalOnExpression("${app.rag.v9.enabled:false} && ('${app.rag.runtime.role:combined}' == 'ingest-api' || '${app.rag.runtime.role:combined}' == 'combined')")
public final class ManagedAdmission {
    private static final ObjectMapper JSON=new ObjectMapper();
    static final String PENDING="admission:pending";
    private final CatalogStore store;
    private final String partition;

    @Autowired
    ManagedAdmission(StringRedisTemplate redis,@Value("${app.rag.v9.prefix:v9:}") String prefix,
                     @Value("${app.rag.v9.partition}") String partition) {
        this(new CatalogStore.Redis(redis,prefix,partition),partition);
    }

    ManagedAdmission(CatalogStore store,String partition) {
        this.store=store;
        this.partition=partition;
    }

    private static String field(IngestionJob job) {
        return "admission:"+GenerationSpec.hash(List.of(job.tenantId(),job.idempotencyKey()));
    }

    private static String fingerprint(IngestionJob job,GenerationRoute route) {
        return GenerationSpec.hash(List.of("admission/1",job.tenantId(),route.generation(),Long.toString(route.epoch()),
                route.spec().fingerprint(),job.userId(),job.documentId(),Long.toString(job.documentVersion()),
                job.displayName(),JSON.writeValueAsString(job.category()),JSON.writeValueAsString(job.department()),
                job.source().contentHash(),job.source().contentType(),Boolean.toString(job.newDocument())));
    }

    /** 同一提交号可在 SQL 前崩溃后重建候选任务，不能借此更换输入和操作者。 */
    public void reserve(IngestionJob job) {
        if (!partition.equals(job.tenantId())) throw new IngestionAuthorizationException("partition unavailable");
        var route=new ProjectionCatalog(store,partition).current();
        if (route.gate()!=GenerationRoute.Gate.OPEN) throw conflict();
        String key=field(job), value=fingerprint(job,route);
        String old=store.read(key);
        if (old!=null) {
            if (!old.equals(value)) throw conflict();
            return;
        }
        String count=Objects.toString(store.read(PENDING),"");
        long next=Math.incrementExact(count.isEmpty()?0:Long.parseLong(count));
        // 竞争时重读目录，禁止旧回执掩盖已消费的资格。
        String op=GenerationSpec.hash(List.of("reserve",key,value,count));
        store.commit(new CatalogStore.Change(op,value,
                Map.of("route",JSON.writeValueAsString(route),key,"",PENDING,count),
                Map.of(key,value,PENDING,Long.toString(next)),value));
        require(store,job,route);
    }

    static void require(CatalogStore store,IngestionJob job,GenerationRoute route) {
        if (!fingerprint(job,route).equals(store.read(field(job)))) throw conflict();
    }

    /** 资格消耗和激活投影共用同一个脚本，响应丢失不会重复减计数。 */
    static void consume(CatalogStore store,IngestionJob job,GenerationRoute route,
                        Map<String,String> before,Map<String,String> after) {
        require(store,job,route);
        String count=store.read(PENDING);
        if (count==null || Long.parseLong(count)<=0) throw conflict();
        before.put(field(job),fingerprint(job,route));
        before.put(PENDING,count);
        after.put(field(job),"published:"+job.jobId());
        after.put(PENDING,Long.toString(Long.parseLong(count)-1));
    }

    private static IngestionJobConflictException conflict() {
        return new IngestionJobConflictException("INDEX_ADMISSION_CONFLICT");
    }
}
