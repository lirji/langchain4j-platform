package com.lrj.platform.knowledge.generation;

import tools.jackson.databind.ObjectMapper;
import com.lrj.platform.knowledge.evidence.EvidenceArchive;
import java.io.IOException;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import static com.lrj.platform.knowledge.generation.GenerationRoute.*;

/** 目录数据原语，仅供同一分区的可信编排层使用。调用前必须完成授权和派生目标核对。 */
final class ProjectionCatalog {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final CatalogStore store;
    private final String partition;

    record Document(String id,long version,String revision,long sequence,boolean deleted) {
        Document {
            if (id.isBlank() || id.length() > 256 || version < 1 || sequence < 0 || revision.isBlank())
                throw new IllegalArgumentException("invalid document");
        }
    }
    record Projection(String partition,String generation,String profile,String document,long version,
                      String revision,String artifact,int required,int verified,EvidenceArchive.Ref evidenceRoot) {
        Projection(String partition,String generation,String profile,String document,long version,
                   String revision,String artifact,int required,int verified) {
            this(partition,generation,profile,document,version,revision,artifact,required,verified,null);
        }

        EvidenceArchive.Identity identity() {
            return new EvidenceArchive.Identity(partition,generation,document,version,revision,profile,artifact);
        }

        /** 只有当前投影绑定的准备结果才可登记为证据根。 */
        Projection bind(EvidenceArchive.Published published) {
            if (!identity().equals(published.identity()) || published.root()==null
                    || evidenceRoot!=null && !evidenceRoot.equals(published.root()))
                throw new IllegalStateException("INDEX_PROJECTION_MISMATCH");
            return new Projection(partition,generation,profile,document,version,revision,artifact,required,verified,published.root());
        }

        void verify(GenerationRoute route,Document doc) {
            if (route.spec().splitting().containsKey("evidence") && evidenceRoot==null
                    || doc == null || doc.deleted || !partition.equals(route.partition()) || !generation.equals(route.generation())
                    || !profile.equals(route.spec().fingerprint()) || !document.equals(doc.id) || version != doc.version
                    || !revision.equals(doc.revision) || artifact.isBlank() || required <= 0 || (verified & required) != required)
                throw new IllegalStateException("INDEX_PROJECTION_MISMATCH");
        }
    }

    ProjectionCatalog(CatalogStore store,String partition) {
        this.store = store;
        this.partition = partition;
    }

    /** 仅在隔离环境或已核实首次激活的空目录使用。 */
    String initialize(GenerationRoute initial,String op,String fingerprint) {
        check(initial);
        if (initial.gate() != Gate.OPEN) throw new IllegalStateException("INDEX_STATE_CONFLICT");
        return store.commit(new CatalogStore.Change(op,fingerprint,Map.of("route","",LegacyBootstrap.MARKER,""),
                Map.of("route",json(initial)),json(initial)));
    }

    GenerationRoute current() {
        var route = parse(store.read("route"),GenerationRoute.class);
        check(route);
        return route;
    }

    /** 记录外层已核实的连续水位与清单。封存与登记竞争时以构建计数判定是否需重新核验。 */
    record Seal(GenerationRoute frozen, GenerationRoute next, long applied, String manifest, long builds, long expiresAt, String freezeId) {
        Seal {
            GenerationSpec.checkDigest(manifest);
            GenerationSpec.checkDigest(freezeId);
            // 旧凭据没有期限，不可用来切换。最终有效性由目录时钟在提交时判定。
            if (expiresAt <= 0 || applied != frozen.sequence() || builds < 0 ||
                    !frozen.activate(frozen,applied,next.generation(),next.spec()).equals(next))
                throw new IllegalStateException("INDEX_STATE_CONFLICT");
        }
    }

    String freezeId() { return store.read("freeze-id"); }

    long builds(String generation) {
        String value = store.read("builds:" + generation);
        return value == null ? 0 : Long.parseLong(value);
    }

    String seal(Seal proof, String op, String fingerprint) {
        check(proof.frozen);
        String count = "builds:" + proof.next.generation();
        String key = "seal:" + proof.next.generation();
        String prior = store.read(key);
        var guards = new HashMap<>(Map.of("route",json(proof.frozen),count,
                proof.builds == 0 ? "" : Long.toString(proof.builds),key,prior == null ? "" : "consumed"));
        guards.put("freeze-id",proof.freezeId);
        guards.put(GenerationCleanup.field(proof.next.generation()),"");
        ManagedRetirement.requireSettled(store,guards);
        GenerationBuildService.guardSeal(store, proof, guards);
        return store.commit(new CatalogStore.Change(op,fingerprint,guards,Map.of(key,json(proof)),json(proof.next),proof.expiresAt));
    }

    /** 冻结中出现新墓碑时，显式作废旧验收凭据。 */
    String unseal(GenerationRoute frozen, Seal old, String op, String fingerprint) {
        check(frozen);
        if (frozen.gate() != Gate.FROZEN || frozen.epoch() != old.frozen.epoch()
                || !frozen.generation().equals(old.frozen.generation())) throw new IllegalStateException("INDEX_STATE_CONFLICT");
        String key = "seal:" + old.next.generation();
        return store.commit(new CatalogStore.Change(op,fingerprint,Map.of("route",json(frozen),key,json(old)),
                Map.of(key,"consumed"),json(frozen)));
    }

    String activate(Seal proof,String op,String fingerprint) {
        check(proof.frozen);
        String key = "seal:" + proof.next.generation();
        // 首个活动代可能没有候选构建计数。退役时单独留痕，禁止被当作空目标重建。
        String retired = "retired:"+proof.frozen.generation();
        // 丢回执只允许同一份封存证明重放，不能仅凭相同的新路由复用旧决定。
        GenerationSpec.checkDigest(fingerprint);
        String decision=GenerationSpec.hash(List.of("activate/2",fingerprint,json(proof)));
        var guards=new HashMap<>(Map.of("route",json(proof.frozen),"freeze-id",proof.freezeId,key,json(proof),
                GenerationCleanup.field(proof.next.generation()),"",retired,java.util.Objects.toString(store.read(retired),"")));
        var updates=Map.of("route",json(proof.next),key,"consumed",retired,json(proof.frozen));
        var change=new CatalogStore.Change(op,decision,guards,updates,json(proof.next),proof.expiresAt);
        if (proof.frozen.blocked()) {
            String result=store.read(change.receipt());
            if (result!=null) return change.resolve(result);
            EmergencyRebuild.guard(store,proof,guards);
            change=new CatalogStore.Change(op,decision,guards,updates,json(proof.next),proof.expiresAt);
        }
        return store.commit(change);
    }

    /** 已复验的门状态或指针更新。对完整旧值比较，冻结后删除会使旧批准失效。 */
    String move(GenerationRoute expected, GenerationRoute next,String op,String fingerprint) {
        check(expected);
        check(next);
        GenerationRoute allowed;
        if (!expected.generation().equals(next.generation()))
            throw new IllegalStateException("INDEX_SEAL_REQUIRED");
        else allowed = expected.transition(next.gate());
        if (!allowed.equals(next)) throw new IllegalStateException("INDEX_STATE_CONFLICT");
        var guard=new HashMap<>(Map.of("route",json(expected)));
        if (next.gate()==Gate.DRAINING || next.gate()==Gate.FROZEN) {
            String count=store.read(ManagedAdmission.PENDING);
            if (count!=null && !"0".equals(count)) throw new IllegalStateException("INDEX_ADMISSION_PENDING");
            guard.put(ManagedAdmission.PENDING,count==null?"":count);
        }
        var updates=new HashMap<>(Map.of("route",json(next)));
        if (next.gate()==Gate.FROZEN) {
            // 开门后再次冻结可能恰好有同一纪元和水位，旧验收不能跨维护窗口生效。
            guard.put("freeze-id",java.util.Objects.toString(freezeId(),""));
            updates.put("freeze-id",GenerationSpec.hash(List.of("freeze/1",partition,op,json(next))));
        }
        return store.commit(new CatalogStore.Change(op,fingerprint,guard,updates,json(next)));
    }

    /** 外层可信审核绑定停读时的完整视图和独立复核人，普通开门路径不接受此转换。 */
    record ReadApproval(GenerationRoute suspended,String reviewer,String report,long expiresAt) {
        ReadApproval {
            GenerationSpec.checkDigest(report);
            if (suspended.gate()!=Gate.SUSPENDED || reviewer.isBlank() || expiresAt<=0)
                throw new IllegalStateException("INDEX_READ_REVIEW_REQUIRED");
        }
    }

    String resume(ReadApproval proof,String operator,String op,java.util.function.Predicate<ReadApproval> recheck) {
        return resume(proof,operator,op,recheck,null);
    }

    /** 隔离恢复必须另行验证外部水位，普通恢复操作没有该资格。 */
    String resume(ReadApproval proof,String operator,String op,java.util.function.Predicate<ReadApproval> recheck,
                  String recovery) {
        return resume(proof,operator,op,recheck,recovery,null);
    }

    /** 仅对已锁定且逐项查明的未启动队列允许保留写预留。灾备和普通停读仍要求零未决。 */
    String resume(ReadApproval proof,String operator,String op,java.util.function.Predicate<ReadApproval> recheck,
                  String recovery,PausedAdmissions.Release held) {
        var paused=proof.suspended();
        check(paused);
        if (operator.isBlank() || operator.equals(proof.reviewer())) throw new IllegalStateException("INDEX_READ_REVIEW_REQUIRED");
        String decision=GenerationSpec.hash(List.of("resume-read/1",operator,json(proof)));
        if (held!=null) {
            if (recovery!=null) throw new IllegalStateException("INDEX_READ_REVIEW_REQUIRED");
            decision=GenerationSpec.hash(List.of(decision,held.check(store,proof,operator,op)));
        }
        String next=json(paused.resumeRead());
        String pending=store.read(ManagedAdmission.PENDING);
        var guard=new HashMap<>(Map.of("route",json(paused),ManagedAdmission.PENDING,pending==null?"":"0"));
        guard.put(ManagedRetirement.PENDING,store.read(ManagedRetirement.PENDING)==null?"":"0");
        var changes=new HashMap<>(Map.of("route",next));
        String hold=store.read(GenerationRecovery.HOLD);
        if (recovery!=null) {
            GenerationSpec.checkDigest(recovery);
            guard.put(GenerationRecovery.HOLD,recovery);
            changes.put(GenerationRecovery.HOLD,"released");
        } else {
            guard.put(GenerationRecovery.HOLD,hold==null?"":"released");
        }
        var change=new CatalogStore.Change(op,decision,guard,changes,next,proof.expiresAt());
        String saved=store.read(change.receipt());
        if (saved!=null) return change.resolve(saved);
        if (!paused.equals(current()) || store.nowMillis()>=proof.expiresAt() || !recheck.test(proof))
            throw new IllegalStateException("INDEX_READ_REVIEW_REQUIRED");
        if (held!=null) {
            held.guard(guard);
            change=new CatalogStore.Change(op,decision,guard,changes,next,proof.expiresAt());
        }
        return store.commit(change);
    }

    /** 发布、墓碑及增量使用同一次提交。删除不允许靠旧标识重生。 */
    String publish(GenerationRoute expected, Document old, Document next, Projection ready,
                   String op, String fingerprint) {
        return publish(expected,old,next,ready,op,fingerprint,Map.of(),0,null);
    }

    /** 将任务资格、模板审批、截止时间与投影登记合并为一个目录提交。 */
    String publish(GenerationRoute expected,Document old,Document next,Projection ready,String op,String fingerprint,
                   Map<String,String> guards,long expiresAt,com.lrj.platform.knowledge.ingest.job.IngestionJob job) {
        return publish(expected,old,next,ready,op,fingerprint,guards,expiresAt,job,null);
    }

    /** 墓碑、增量与未决撤权凭据必须共用一次目录提交，失败时不可留下单独的待办。 */
    void retire(GenerationRoute expected,Document old,ManagedRetirement.Intent intent) {
        String key=GenerationSpec.hash(List.of("retire/1",partition,json(intent)));
        publish(expected,old,intent.tombstone(),null,key,key,Map.of(),0,null,intent);
    }

    private String publish(GenerationRoute expected,Document old,Document next,Projection ready,String op,
                   String fingerprint,Map<String,String> guards,long expiresAt,
                   com.lrj.platform.knowledge.ingest.job.IngestionJob job,ManagedRetirement.Intent retirement) {
        check(expected);
        long sequence = Math.incrementExact(expected.sequence());
        if (next.sequence != sequence || old != null && (!old.id.equals(next.id) || old.deleted
                || old.sequence > expected.sequence()) || next.deleted && (old == null || ready != null
                || next.version != old.version || !old.revision.equals(next.revision)))
            throw new IllegalStateException("INDEX_DOCUMENT_CONFLICT");
        var before = new HashMap<String,String>();
        var after = new HashMap<String,String>();
        String doc = "doc:" + next.id;
        before.put(doc,old == null ? "" : json(old));
        before.put("route",json(expected));
        before.put("delta:" + sequence,"");
        if (!next.deleted) {
            if (expected.gate() != Gate.OPEN || ready == null || next.version != (old == null ? 1 :
                    Math.incrementExact(old.version)) || old != null && old.revision.equals(next.revision))
                throw new IllegalStateException("INDEX_DOCUMENT_CONFLICT");
            ready.verify(expected,next);
            String key = projection(expected.generation(),next.id);
            String previous = store.read(key);
            before.put(key,previous == null ? "" : previous);
            after.put(key,json(ready));
        }
        after.put(doc,json(next));
        after.put("delta:" + sequence,json(next));
        after.put("route",json(new GenerationRoute(partition,expected.generation(),expected.epoch(),
                expected.readFence(),sequence,expected.gate(),expected.blocked(),expected.spec())));
        if (retirement!=null) ManagedRetirement.stage(store,retirement,before,after);
        if (job!=null) ManagedAdmission.consume(store,job,expected,before,after);
        guards.forEach((key,value) -> {
            if (before.putIfAbsent(key,value)!=null) throw new IllegalArgumentException("INDEX_GUARD_CONFLICT");
        });
        return store.commit(new CatalogStore.Change(op,fingerprint,before,after,json(next),expiresAt));
    }

    /** 指定的候选代必须已由上层发放构建资格。登记无业务版本和文档序号副作用。 */
    String register(GenerationRoute active,GenerationRoute target,Document doc,Projection ready,
                    String op,String fingerprint) {
        check(active);
        check(target);
        if (active.generation().equals(target.generation())) throw new IllegalStateException("INDEX_STATE_CONFLICT");
        ready.verify(target,doc);
        String key = projection(target.generation(),doc.id);
        String prior = store.read(key);
        if (prior != null && store.read("result:" + op) == null) {
            var existing = parse(prior,Projection.class);
            if (existing.version >= doc.version && !existing.equals(ready))
                throw new IllegalStateException("INDEX_DOCUMENT_CONFLICT");
        }
        String counter = "builds:" + target.generation();
        long count = builds(target.generation());
        String seal = "seal:" + target.generation();
        return store.commit(new CatalogStore.Change(op,fingerprint,Map.of("route",json(active),
                "doc:"+doc.id,json(doc),key,prior == null ? "" : prior,
                counter,count == 0 ? "" : Long.toString(count),seal,store.read(seal) == null ? "" : "consumed",
                GenerationBuildService.field(target.generation()),"",GenerationCleanup.field(target.generation()),""),
                Map.of(key,json(ready),counter,Long.toString(Math.incrementExact(count))),json(doc)));
    }

    /** 校验冻结目标，不能用于在线读。 */
    Projection checked(GenerationRoute target,Document doc) {
        check(target);
        var result=parse(store.read(projection(target.generation(),doc.id)),Projection.class);
        result.verify(target,doc);
        return result;
    }

    /** 合并同文档多片，单次 HMGET 同读路由、最多 64 份登记和对应投影。 */
    Map<String,Projection> visibleBatch(ReadView view,List<String> ids) {
        if (!partition.equals(view.partition())) throw new GenerationStores.StaleView();
        var result=new HashMap<String,Projection>();
        for (int offset=0;offset<ids.size();offset+=64) {
            com.lrj.platform.security.RequestDeadlineContext.requireActive();
            var batch=ids.subList(offset,Math.min(ids.size(),offset+64));
            var fields=new java.util.ArrayList<String>();
            fields.add("route");
            for (var id:batch) {
                fields.add("doc:"+id);
                fields.add(projection(view.generation(),id));
            }
            var values=store.readAll(fields);
            if (values.size()!=fields.size()) throw new IllegalStateException("INDEX_VIEW_UNAVAILABLE");
            var route=parse(values.getFirst(),GenerationRoute.class);
            if (!view.equals(route.view())) throw new GenerationStores.StaleView();
            int i=1;
            for (var id:batch) {
                var raw=values.get(i++);
                var projected=values.get(i++);
                if (raw==null) continue;
                var doc=parse(raw,Document.class);
                if (!doc.id().equals(id)) throw new IllegalStateException("INDEX_DOCUMENT_CONFLICT");
                if (doc.deleted()) continue;
                var item=parse(projected,Projection.class);
                item.verify(route,doc);
                result.put(id,item);
            }
        }
        return Map.copyOf(result);
    }

    /** 读取前后核实版本与纪元，外层还须复核用户权限。 */
    Projection visible(ReadView view,String id) {
        var route = current();
        if (!route.view().equals(view)) throw new GenerationStores.StaleView();
        String snapshot = store.read("doc:"+id);
        if (snapshot == null) return null;
        var doc = parse(snapshot,Document.class);
        if (doc.deleted) return null;
        var result = checked(route,doc);
        if (!id.equals(doc.id) || !snapshot.equals(store.read("doc:"+id)) || !current().view().equals(view))
            throw new GenerationStores.StaleView();
        return result;
    }

    /** 服务层提供当前主体的实时授权检查。每次对象读取前后均重新检查读视图和登记结果。 */
    EvidenceArchive.Selection evidence(ReadView view,EvidenceArchive.Identity hit,List<Integer> hits,
                                       EvidenceArchive.Reader reader,Access access,
                                       int charLimit,int entryLimit) throws IOException {
        if (!view.partition().equals(hit.partition()) || !view.generation().equals(hit.generation())
                || !view.profile().equals(hit.profile())) throw new SecurityException("EVIDENCE_STALE");
        var projection = visible(view,hit.document());
        if (projection==null || projection.evidenceRoot==null || !projection.identity().equals(hit))
            throw new SecurityException("EVIDENCE_STALE");
        var target = new EvidenceArchive.Published(hit,projection.evidenceRoot);
        return EvidenceArchive.read(target,hits,reader,ignored -> {
            if (!projection.equals(visible(view,hit.document())) || !access.allowed(hit))
                throw new SecurityException("EVIDENCE_STALE");
        },charLimit,entryLimit);
    }

    @FunctionalInterface interface Access {
        boolean allowed(EvidenceArchive.Identity identity);
    }

    private void check(GenerationRoute route) {
        if (route == null || !partition.equals(route.partition())) throw new IllegalStateException("INDEX_VIEW_UNAVAILABLE");
    }
    static String projection(String generation,String id) {
        return "projection:" + generation.length() + ":" + generation + ":" + id;
    }
    private static String json(Object value) { return JSON.writeValueAsString(value); }
    private static <T> T parse(String json,Class<T> type) {
        if (json == null) throw new IllegalStateException("INDEX_VIEW_UNAVAILABLE");
        return JSON.readValue(json,type);
    }
}
