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
    // 此计数仅包括有文档归属的保留。滚动升级遇到旧保留时，必须等其消费完才允许删除。
    static final String OWNED="writer:count";
    private static final String FREE="free";
    private final CatalogStore store;

    static String owner(String document) {
        return "writer:"+GenerationSpec.hash(List.of(document));
    }

    private static long parseCount(String raw) {
        long n=raw.isEmpty()?0:Long.parseLong(raw);
        if (n<0) throw conflict();
        return n;
    }

    /** 删除和同一文档的版本预留只能有一个赢得 CAS，其他文档的正常写入不阻塞删除。 */
    static void guardRetire(CatalogStore store,String id,Map<String,String> before) {
        String key=owner(id);
        String holder=Objects.toString(store.read(key),"");
        String pending=Objects.toString(store.read(PENDING),"");
        String owned=Objects.toString(store.read(OWNED),"");
        if (!holder.isEmpty() && !FREE.equals(holder) || parseCount(pending)!=parseCount(owned)) throw conflict();
        before.put(key,holder);
        before.put(PENDING,pending);
        before.put(OWNED,owned);
    }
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

    static String field(IngestionJob job) {
        return "admission:"+RequestFence.digest(job.tenantId(),job.idempotencyKey());
    }

    static String fingerprint(IngestionJob job,GenerationRoute route) {
        return GenerationSpec.hash(List.of("admission/1",job.tenantId(),route.generation(),Long.toString(route.epoch()),
                route.spec().fingerprint(),job.userId(),job.documentId(),Long.toString(job.documentVersion()),
                job.displayName(),JSON.writeValueAsString(job.category()),JSON.writeValueAsString(job.department()),
                job.source().contentHash(),job.source().contentType(),Boolean.toString(job.newDocument())));
    }

    /** 目录与数据库之间没有分布式事务，最终受理必须检查与核销共用的请求锁。 */
    public Optional<IngestionJob> submit(IngestionJobStore jobs,IngestionJob job,Long expectedGeneration) {
        return submit(jobs::createReserved,job,expectedGeneration);
    }

    /** 预留只允许消费本轮已核过的任务。 */
    public Optional<IngestionJob> submit(IngestionJobStore.Creation creation,IngestionJob job,Long expectedGeneration) {
        reserve(job);
        var route=new ProjectionCatalog(store,partition).current();
        require(store,job,route);
        return creation.create(job,expectedGeneration,fingerprint(job,route));
    }

    /** 人工重试不新建资格，仍须处于同代并持有原请求。 */
    public void requireRetry(IngestionJob job) {
        var route=new ProjectionCatalog(store,partition).current();
        if (!job.tenantId().equals(partition) || route.gate()!=GenerationRoute.Gate.OPEN) throw conflict();
        if (IngestionJobStateMachine.held(job)) require(store,job,route);
    }

    /** 审核和操作分别读取调用方身份，仅在可信控制面使用。审核本身不影响在途的正常提交。 */
    void review(AdmissionWithdrawal approval) {
        approval.authorize(store,partition,true);
        String route=Objects.requireNonNull(store.read("route"));
        String key=approval.key(), holder=owner(approval.document());
        String digest=approval.digest();
        store.commit(new CatalogStore.Change(approval.action("review"),digest,
                Map.of("route",route,key,approval.fingerprint(),holder,key,approval.ticket(),""),
                Map.of(approval.ticket(),digest),digest,approval.expiresAt()));
    }

    /** 先封死迟到的 SQL 插入，再释放文档归属。跨存储失败只保留未决状态，重试按原凭据核对。 */
    boolean withdraw(IngestionJobStore jobs,AdmissionWithdrawal approval) {
        approval.authorize(store,partition,false);
        String key=approval.key(), holder=owner(approval.document()), digest=approval.digest();
        if (!digest.equals(store.read(approval.ticket()))) throw conflict();
        String op=approval.action("withdraw"), closed="withdrawn:"+approval.fingerprint();
        String prior=store.read(key);
        if (closed.equals(prior)) {
            String receipt=store.read("result:"+op);
            if (receipt==null || receipt.length()!=128 || !receipt.endsWith(digest)
                    || !jobs.withdrawn(partition,approval.requestDigest(),approval.fingerprint())) throw conflict();
            return true;
        }
        if (!approval.fingerprint().equals(prior) || !key.equals(store.read(holder))) throw conflict();
        if (!jobs.withdrawIfAbsent(partition,approval.request(),approval.fingerprint())) return false;
        // SQL 已提交时，即使这里丢失响应，也禁止重建任务。不可仅根据 Redis 中的未决数核销。
        approval.authorize(store,partition,false);
        String pending=Objects.toString(store.read(PENDING),"");
        String owned=Objects.toString(store.read(OWNED),"");
        long total=parseCount(pending), writers=parseCount(owned);
        if (writers<1 || writers>total) throw conflict();
        store.commit(new CatalogStore.Change(op,digest,
                Map.of("route",Objects.requireNonNull(store.read("route")),key,prior,holder,key,
                        approval.ticket(),digest,PENDING,pending,OWNED,owned),
                Map.of(key,closed,holder,FREE,PENDING,Long.toString(total-1),OWNED,Long.toString(writers-1)),
                digest,approval.expiresAt()));
        return true;
    }

    /** 同一提交号可在 SQL 前崩溃后重建候选任务，不能借此更换输入和操作者。 */
    public void reserve(IngestionJob job) {
        if (!partition.equals(job.tenantId())) throw new IngestionAuthorizationException("partition unavailable");
        var route=new ProjectionCatalog(store,partition).current();
        if (route.gate()!=GenerationRoute.Gate.OPEN) throw conflict();
        String document="doc:"+job.documentId();
        String raw=store.read(document);
        var current=raw==null?null:JSON.readValue(raw,ProjectionCatalog.Document.class);
        if (current==null ? !job.newDocument() || job.documentVersion()!=1 :
                current.deleted() || job.newDocument() || job.documentVersion()!=Math.incrementExact(current.version()))
            throw conflict();
        String key=field(job), value=fingerprint(job,route);
        String old=store.read(key);
        if (old!=null) {
            if (!old.equals(value)) throw conflict();
            return;
        }
        String holder=owner(job.documentId());
        String previous=Objects.toString(store.read(holder),"");
        if (!previous.isEmpty() && !FREE.equals(previous)) throw conflict();
        String owned=Objects.toString(store.read(OWNED),"");
        String count=Objects.toString(store.read(PENDING),"");
        long next=Math.incrementExact(parseCount(count));
        long nextOwned=Math.incrementExact(parseCount(owned));
        if (nextOwned>next) throw conflict();
        // 竞争时重读目录，禁止旧回执掩盖已消费的资格。
        String op=GenerationSpec.hash(List.of("reserve",key,value,count));
        store.commit(new CatalogStore.Change(op,value,
                Map.of("route",JSON.writeValueAsString(route),key,"",PENDING,count,document,Objects.toString(raw,""),
                        holder,previous,OWNED,owned),
                Map.of(key,value,PENDING,Long.toString(next),holder,key,OWNED,Long.toString(nextOwned)),value));
        require(store,job,route);
    }

    static void require(CatalogStore store,IngestionJob job,GenerationRoute route) {
        String raw=store.read("doc:"+job.documentId());
        if (raw!=null && JSON.readValue(raw,ProjectionCatalog.Document.class).deleted()
                || !fingerprint(job,route).equals(store.read(field(job)))) throw conflict();
    }

    /** 资格消耗和激活投影共用同一个脚本，响应丢失不会重复减计数。 */
    static void consume(CatalogStore store,IngestionJob job,GenerationRoute route,
                        Map<String,String> before,Map<String,String> after) {
        require(store,job,route);
        String count=store.read(PENDING);
        if (count==null || Long.parseLong(count)<=0) throw conflict();
        String holder=owner(job.documentId());
        String current=store.read(holder);
        String owned=Objects.toString(store.read(OWNED),"");
        before.put(holder,Objects.toString(current,""));
        before.put(OWNED,owned);
        if (field(job).equals(current)) {
            if (parseCount(owned)==0 || parseCount(owned)>parseCount(count)) throw conflict();
            after.put(holder,FREE);
            after.put(OWNED,Long.toString(parseCount(owned)-1));
        } else if (current!=null && !FREE.equals(current) || parseCount(owned)>=parseCount(count)) {
            throw conflict();
        }
        before.put(field(job),fingerprint(job,route));
        before.put(PENDING,count);
        after.put(field(job),"published:"+job.jobId());
        after.put(PENDING,Long.toString(Long.parseLong(count)-1));
    }

    private static IngestionJobConflictException conflict() {
        return new IngestionJobConflictException("INDEX_ADMISSION_CONFLICT");
    }
}
