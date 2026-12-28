package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.ingest.job.DocumentSourceStore;
import com.lrj.platform.knowledge.ingest.job.IngestionJobStore;
import com.lrj.platform.knowledge.lifecycle.DocumentRegistry;
import com.lrj.platform.security.RequestDeadlineContext;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.ObjectMapper;
import static com.lrj.platform.knowledge.generation.GenerationRoute.Gate.*;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;

/** 隔离灾备演练。备份永远不覆盖在线目录，同一授权最多解封一个经核验的新副本。 */
final class GenerationRecovery {
    static final int MAX_BYTES=32*1024*1024;
    static final String HOLD="recovery:hold";
    private static final ObjectMapper JSON=new ObjectMapper();

    /** 校验用的独立依据由控制方保管，不从待恢复的目录中推断最高纪元或批准状态。 */
    record Checkpoint(GenerationRoute source,long base,String manifest,String image) {
        Checkpoint {
            require((source.gate()==FROZEN || source.gate()==SUSPENDED) && base>=0
                    && base<=source.sequence() && source.sequence()-base<=100_000);
            GenerationSpec.checkDigest(manifest);
            GenerationSpec.checkDigest(image);
        }
    }

    record Backup(Checkpoint checkpoint,byte[] bytes) {
        Backup {
            require(bytes.length>0 && bytes.length<=MAX_BYTES);
            bytes=bytes.clone();
            require(checkpoint.image().equals(digest(bytes)));
        }
        @Override public byte[] bytes() { return bytes.clone(); }
    }

    record Permit(Checkpoint latest,String operation,long maxEpoch,long maxFence,long expiresAt) {
        Permit {
            require(operation.matches("[a-zA-Z0-9_-]{1,64}") && maxEpoch>=latest.source.epoch()
                    && maxFence>=latest.source.readFence() && expiresAt>0);
        }
    }

    interface Authority {
        /** 提供目录之外确认的最新检查点及已发出的最大栅栏。 */
        Permit current();
        /** 同时核实原路由仍被隔离、当前读权、删除撤权及对应物理制品。 */
        boolean valid(Document document,Projection projection);
        /** 必须按业务分区及操作号原子认领，同一副本的同一审批允许重试。 */
        boolean claim(Permit permit,String approval);
    }

    private final CatalogStore.Redis store;
    private final ProjectionCatalog catalog;
    private final LegacyInventory inventory;
    private final Authority authority;
    private final Checkpoint image;
    private final Permit permit;
    private final GenerationRoute paused;
    private final String instance;

    private static void require(boolean ok) {
        if (!ok) throw new IllegalStateException("INDEX_RECOVERY_INVALID");
    }

    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** 仅冻结或停读的目录可取快照。并发删除导致水位变化时整份报告失效。 */
    static Backup capture(CatalogStore.Redis store,String tenant,long base,LegacyInventory inventory) {
        var route=new ProjectionCatalog(store,tenant).current();
        require(route.gate()==SUSPENDED || route.gate()==FROZEN);
        String manifest=inspect(store,route,base,inventory);
        byte[] bytes=store.snapshot();
        require(manifest.equals(inspect(store,route,base,inventory)));
        return new Backup(new Checkpoint(route,base,manifest,digest(bytes)),bytes);
    }

    /** 恢复到不可用常规路由寻址的独立键。校验失败的副本绝不改动业务键。 */
    GenerationRecovery(StringRedisTemplate redis,Backup backup,Authority authority,DocumentRegistry docs,
                       IngestionJobStore jobs,DocumentSourceStore sources) {
        this.authority=authority;
        image=backup.checkpoint;
        permit=authority.current();
        var origin=image.source;
        String tenant=origin.partition();
        require(tenant.equals(permit.latest.source.partition()));
        store=CatalogStore.Redis.isolate(redis,backup);
        inventory=new LegacyInventory(tenant,store,docs,jobs,sources);
        catalog=new ProjectionCatalog(store,tenant);
        require(origin.equals(catalog.current()));
        paused=new GenerationRoute(tenant,origin.generation(),
                Math.incrementExact(Math.max(origin.epoch(),permit.maxEpoch)),
                Math.incrementExact(Math.max(origin.readFence(),permit.maxFence)),origin.sequence(),SUSPENDED,true,origin.spec());
        instance=GenerationSpec.hash(List.of("quarantine/1",UUID.randomUUID().toString(),
                JSON.writeValueAsString(permit),image.image));
        String prior=store.read(HOLD);
        require(prior==null || "released".equals(prior));
        store.commit(new CatalogStore.Change(instance,instance,Map.of("route",JSON.writeValueAsString(origin),
                HOLD,Objects.toString(prior,"")),Map.of("route",JSON.writeValueAsString(paused),HOLD,instance),
                instance,permit.expiresAt));
    }

    GenerationRoute status() { return catalog.current(); }
    CatalogStore isolated() { return store; }

    /** 逐项核对业务真值。审计与解封分别重读，授权或物理存储任一侧变化均须重新取得批准。 */
    String review() {
        require(paused.equals(status()) && store.nowMillis()<permit.expiresAt && permit.equals(authority.current()));
        // 先核实整个业务清单和权威检查点，再将准确的代次和投影交给外部复验。
        String observed=inspect(store,paused,image.base,inventory);
        require(image.equals(permit.latest) && image.manifest.equals(observed) && permit.equals(authority.current()));
        var replay=new ChangeReplay(store);
        for (String id:new TreeSet<>(store.documents())) {
            RequestDeadlineContext.requireActive();
            var doc=replay.current(id);
            require(authority.valid(doc,doc.deleted()?null:catalog.checked(paused,doc)));
        }
        require(paused.equals(status()) && permit.equals(authority.current()) && store.nowMillis()<permit.expiresAt);
        return GenerationSpec.hash(List.of("recovery/1",instance,JSON.writeValueAsString(paused),observed));
    }

    String resume(String approved,String reviewer,String operator) {
        var proof=new ReadApproval(paused,reviewer,approved,permit.expiresAt);
        String receipt=GenerationSpec.hash(List.of("resume-recovery/1",permit.operation,instance));
        return catalog.resume(proof,operator,receipt,p -> approved.equals(review())
                && authority.claim(permit,GenerationSpec.hash(List.of(approved,reviewer,operator)))
                && permit.equals(authority.current()),instance);
    }

    /** 对照 SQL 和注册表全集、权威原件、连续日志及每份投影。水位相同并不足以证明可恢复。 */
    private static String inspect(CatalogStore store,GenerationRoute route,long base,LegacyInventory inventory) {
        var catalog=new ProjectionCatalog(store,route.partition());
        require(route.equals(catalog.current()) && base>=0 && base<=route.sequence() && route.sequence()-base<=100_000);
        ManagedRetirement.requireSettled(store,new HashMap<>());
        var verified=inventory.verified();
        var report=verified.report();
        require(report.status().pending()==0 && report.unsettled()==0 && report.inconsistent()==0
                && report.unmatchedReservations()==0 && report.brokenSources()==0 && report.verifiedSources()==report.live()
                && store.documents().equals(verified.documents().keySet()) && verified.jobs().keySet().equals(verified.documents().keySet()));
        var fields=new ArrayList<>(List.of("recovery-ledger/1",route.partition(),route.generation(),
                route.spec().fingerprint(),Long.toString(route.sequence()),Long.toString(base),verified.contentManifest()));
        var replay=new ChangeReplay(store);
        var previous=new HashMap<String,Document>();
        for (long at=base;at<route.sequence();at++) {
            RequestDeadlineContext.requireActive();
            var event=replay.next(at).event();
            var old=previous.put(event.id(),event);
            if (old!=null) require(!old.deleted() && (event.deleted() ?
                    old.version()==event.version() && old.revision().equals(event.revision()) :
                    Math.incrementExact(old.version())==event.version() && !old.revision().equals(event.revision())));
            fields.add(JSON.writeValueAsString(event));
        }
        for (String id:new TreeSet<>(verified.documents().keySet())) {
            RequestDeadlineContext.requireActive();
            var doc=replay.current(id);
            var registered=verified.documents().get(id);
            var job=verified.jobs().get(id);
            require(doc.version()==registered.version() && doc.deleted()==registered.deleted()
                    && doc.revision().equals(TemplateIngestion.revisionOf(job)) && doc.sequence()<=route.sequence()
                    && (doc.sequence()<=base || doc.equals(previous.get(id))));
            var projection=doc.deleted()?null:catalog.checked(route,doc);
            fields.add(JSON.writeValueAsString(doc));
            fields.add(JSON.writeValueAsString(projection));
        }
        require(route.equals(catalog.current()));
        return GenerationSpec.hash(fields);
    }
}
