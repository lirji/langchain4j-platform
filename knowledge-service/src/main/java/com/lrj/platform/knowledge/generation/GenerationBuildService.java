package com.lrj.platform.knowledge.generation;

import tools.jackson.databind.ObjectMapper;
import java.util.*;
import static com.lrj.platform.knowledge.generation.GenerationRoute.Gate.*;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;

/** 每个新目标独占一份可恢复作业。调用者只在受信的分区构建环境内创建实例。 */
final class GenerationBuildService {
    private static final ObjectMapper JSON = new ObjectMapper();
    enum Phase { SCAN, REPLAY, CANCELLED }
    record Job(String run, String source, long epoch, long readFence, String sourceProfile,
               String target, String profile, long base, String cursor, long applied,
               Phase phase, String owner, long fence, long until) {
        Job change(String id, long token, long deadline, String last, long seq, Phase next) {
            return new Job(run,source,epoch,readFence,sourceProfile,target,profile,base,last,seq,next,id,token,deadline);
        }
        boolean idle() { return owner.isEmpty(); }
    }

    private final CatalogStore store;
    private final ProjectionCatalog catalog;
    private final String partition;
    private final String key;
    private final GenerationSpec spec;
    private final String target;
    private final EmergencyRebuild emergency;

    GenerationBuildService(CatalogStore store, String partition, String target, GenerationSpec spec) {
        this(store,partition,target,spec,null);
    }

    private GenerationBuildService(CatalogStore store,String partition,String target,GenerationSpec spec,EmergencyRebuild emergency) {
        this.emergency=emergency;
        require(target.matches("[A-Za-z0-9_-]{1,64}"));
        this.store = store;
        this.partition = partition;
        this.catalog = new ProjectionCatalog(store,partition);
        this.target = target;
        this.key = field(target);
        this.spec = spec;
    }

    /** 只供可信维护驱动显式调用。普通部署不能隐式取得临时资格。 */
    static GenerationBuildService maintain(CatalogStore store,GenerationSpec spec,EmergencyRebuild grant) {
        var stopped=grant.stopped();
        var service=new GenerationBuildService(store,stopped.partition(),grant.target(),spec,grant);
        var old=store.read(service.key)==null?null:service.status();
        if (old!=null && old.run().equals(grant.run())) {
            grant.check(store,service.catalog.current(),old);
            require(old.phase()!=Phase.CANCELLED);
            return service;
        }
        require(stopped.equals(service.catalog.current()));
        var guards=new HashMap<String,String>();
        String hold=store.read(GenerationRecovery.HOLD);
        require(hold==null || "released".equals(hold));
        guards.put(GenerationRecovery.HOLD,Objects.toString(hold,""));
        var updates=new HashMap<String,String>();
        var next=grant.prepare(store,spec,old,guards,updates);
        service.write(old,next,stopped,guards,updates,grant.expiresAt());
        return service;
    }

    static String field(String target) { return "rebuild:" + target; }
    private static String json(Object value) { return JSON.writeValueAsString(value); }
    static void require(boolean ok) {
        if (!ok) throw new IllegalStateException("INDEX_BUILD_CONFLICT");
    }

    /** 冻结候选必须已经追平并归还租约。旧目录尚无作业时保留原封存协议。 */
    static void guardSeal(CatalogStore store, Seal proof, Map<String,String> guards) {
        String field = field(proof.next().generation());
        String raw = store.read(field);
        guards.put(field,Objects.toString(raw,""));
        EmergencyRebuild.guard(store,proof,guards);
        if (raw == null) return;
        Job job = JSON.readValue(raw,Job.class);
        require(job.phase == Phase.REPLAY && job.idle() && job.applied == proof.applied()
                && job.target.equals(proof.next().generation()) && job.profile.equals(proof.next().spec().fingerprint())
                && sameSource(job,proof.frozen()));
        if (!proof.frozen().blocked()) guards.put(EmergencyRebuild.field(job),"");
    }

    private static boolean sameSource(Job job, GenerationRoute route) {
        return job.source.equals(route.generation()) && job.epoch == route.epoch()
                && job.readFence == route.readFence() && job.sourceProfile.equals(route.spec().fingerprint())
                && job.applied <= route.sequence();
    }

    private boolean matches(Job job,GenerationRoute route) {
        if (!sameSource(job,route)) return false;
        if (emergency==null) return !route.blocked() && store.read(EmergencyRebuild.field(job))==null;
        emergency.check(store,route,job);
        return true;
    }

    Job status() {
        String raw = store.read(key);
        require(raw != null);
        Job job = JSON.readValue(raw,Job.class);
        require(job.target.equals(target) && job.profile.equals(spec.fingerprint()));
        return job;
    }

    /** 只接管从未登记或封存的新目标，取消后不能复用同名物理代次。 */
    Job create(String run) {
        var current = catalog.current();
        return create(run,current.generation(),current.epoch());
    }

    Job create(String run, String source, long epoch) {
        require(run.matches("[A-Za-z0-9_-]{1,64}"));
        var route = catalog.current();
        require(route.gate() == OPEN && !route.generation().equals(target)
                && route.epoch()==epoch && route.generation().equals(source));
        if (store.read(key) != null) {
            Job existing = status();
            require(existing.run.equals(run) && matches(existing,route));
            return existing;
        }
        Job initial = new Job(run,route.generation(),route.epoch(),route.readFence(),route.spec().fingerprint(),
                target,spec.fingerprint(),route.sequence(),"",route.sequence(),Phase.SCAN,"",0,0);
        write(null,initial,route,Map.of("builds:"+target,"","retired:"+target,""),Map.of(),0);
        return status();
    }

    /** 反向资格只能来自最近一次切换的退役快照。旧版仅保存纪元，不能据此猜测水位。 */
    Job reverse(String run, String source, long epoch) {
        require(run.matches("[A-Za-z0-9_-]{1,64}"));
        var route = catalog.current();
        require(!source.equals(target) && source.equals(route.generation()) && route.epoch()==epoch
                && !route.blocked());
        String retired = "retired:"+target;
        String raw = store.read(retired);
        require(raw!=null && raw.startsWith("{"));
        var previous = JSON.readValue(raw,GenerationRoute.class);
        require(previous.partition().equals(partition) && previous.generation().equals(target)
                && previous.spec().equals(spec) && previous.gate()==FROZEN
                && Math.incrementExact(previous.epoch())==epoch && previous.sequence()<=route.sequence());
        Job old = store.read(key)==null ? null : status();
        if (old!=null && old.epoch==epoch) {
            require(old.run.equals(run) && matches(old,route) && old.base==previous.sequence());
            return old;
        }
        // 该代可能曾作为正向候选完成构建。仅替换已归还租约的历史任务，保持栅栏递增。
        require(old==null || old.idle() && old.phase==Phase.REPLAY && old.epoch<previous.epoch()
                && !old.run.equals(run));
        Job initial = new Job(run,source,epoch,route.readFence(),route.spec().fingerprint(),
                target,spec.fingerprint(),previous.sequence(),"",previous.sequence(),Phase.REPLAY,"",
                old==null ? 0 : Math.incrementExact(old.fence),0);
        return write(old,initial,route,Map.of(retired,raw),Map.of(),0);
    }

    Job claim(String owner, long millis) {
        require(owner.matches("[A-Za-z0-9_-]{1,64}") && millis > 0 && millis <= 300_000);
        Job old = status();
        long now = store.nowMillis();
        require(old.phase != Phase.CANCELLED && old.until <= now);
        long until=Math.addExact(now,millis);
        if (emergency!=null) until=Math.min(until,emergency.expiresAt());
        Job next = old.change(owner,Math.incrementExact(old.fence),until,old.cursor,old.applied,old.phase);
        return write(old,next,route(old),Map.of(),Map.of(),next.until);
    }

    /** 取消只撤销候选资格，已落地的隔离制品留待核对。 */
    Job cancel(String run) {
        Job old = status();
        require(old.run.equals(run));
        if (old.phase == Phase.CANCELLED) return old;
        Job next = old.change("",Math.incrementExact(old.fence),0,old.cursor,old.applied,Phase.CANCELLED);
        return write(old,next,route(old),Map.of(),Map.of(),0);
    }

    GenerationRoute route(Job job) {
        var route = catalog.current();
        require(matches(job,route));
        return route;
    }

    void checkpoint(Job job) {
        com.lrj.platform.security.RequestDeadlineContext.requireActive();
        require(!Thread.currentThread().isInterrupted() && !job.idle() && job.phase != Phase.CANCELLED
                && job.equals(status()) && store.nowMillis() < job.until);
        route(job);
    }

    Job release(Job job) {
        checkpoint(job);
        return write(job,job.change("",job.fence,0,job.cursor,job.applied,job.phase),route(job),Map.of(),Map.of(),job.until);
    }

    Job scanned(Job job) {
        checkpoint(job);
        require(job.phase == Phase.SCAN);
        return write(job,job.change(job.owner,job.fence,job.until,job.cursor,job.applied,Phase.REPLAY),
                route(job),Map.of(),Map.of(),job.until);
    }

    String partition() { return partition; }
    GenerationSpec spec() { return spec; }
    CatalogStore store() { return store; }

    /** 扫描已落实更高版本时，增量逐条确认但不重复请求模型。 */
    Projection existing(Job job, Document doc) {
        String done = key + ":done:" + GenerationSpec.hash(List.of(doc.id()));
        if (!json(doc).equals(store.read(done))) return null;
        var active = route(job);
        return catalog.checked(new GenerationRoute(partition,target,Math.incrementExact(active.epoch()),
                active.readFence(),active.sequence(),FROZEN,true,spec),doc);
    }

    /** 原件投影、目标计数、同文档最新证明和连续水位只允许一起更新。 */
    Job advance(Job job, Document current, Document event, Projection ready, Map<String,String> conditions) {
        checkpoint(job);
        var route = route(job);
        require(current.sequence() <= route.sequence());
        var guards = new HashMap<>(Map.of("doc:"+current.id(),json(current)));
        var updates = new HashMap<String,String>();
        conditions.forEach((k,v) -> require(k.startsWith("templates:") && guards.putIfAbsent(k,v)==null));
        String cursor = job.cursor;
        long applied = job.applied;
        if (job.phase == Phase.SCAN) {
            require(event == null && current.id().compareTo(cursor)>0);
            cursor = current.id();
        } else {
            require(event != null && event.sequence() == Math.incrementExact(applied)
                    && event.id().equals(current.id()) && event.sequence() <= current.sequence());
            applied = event.sequence();
            guards.put("delta:"+applied,json(event));
        }
        if (current.sequence() > job.base) guards.put("delta:"+current.sequence(),json(current));
        String done = key + ":done:" + GenerationSpec.hash(List.of(current.id()));
        String prior = store.read(done);
        guards.put(done,Objects.toString(prior,""));
        String projection = projection(target,current.id());
        String previous = store.read(projection);
        guards.put(projection,Objects.toString(previous,""));
        if (!current.deleted()) {
            var candidate = new GenerationRoute(partition,target,Math.incrementExact(route.epoch()),route.readFence(),
                    route.sequence(),FROZEN,true,spec);
            require(ready != null);
            ready.verify(candidate,current);
            if (previous != null) {
                Projection old = JSON.readValue(previous,Projection.class);
                require(old.version() < current.version() || old.equals(ready));
            }
            updates.put(projection,json(ready));
        } else require(ready == null);
        if (!json(current).equals(prior)) {
            String count = "builds:" + target;
            long n = catalog.builds(target);
            guards.put(count,n == 0 ? "" : Long.toString(n));
            updates.put(count,Long.toString(Math.incrementExact(n)));
            updates.put(done,json(current));
        }
        return write(job,job.change(job.owner,job.fence,job.until,cursor,applied,job.phase),route,guards,updates,job.until);
    }

    private Job write(Job old, Job next, GenerationRoute route, Map<String,String> comparisons,
                      Map<String,String> changes, long expiry) {
        var guards = new HashMap<>(comparisons);
        guards.put("route",json(route));
        guards.put(GenerationCleanup.field(target),"");
        guards.put(key,old == null ? "" : json(old));
        String authorization=EmergencyRebuild.field(next);
        if (emergency!=null) {
            require(route.blocked());
            if (!changes.containsKey(authorization)) {
                emergency.check(store,route,next);
                guards.put(authorization,json(emergency));
            }
            expiry=expiry==0?emergency.expiresAt():Math.min(expiry,emergency.expiresAt());
        } else {
            require(!route.blocked());
            guards.put(authorization,"");
        }
        // 解封/上次激活后留有 consumed。有效封存禁止再领取、登记或推进。
        String seal = "seal:"+target;
        String prior = store.read(seal);
        require(prior==null || "consumed".equals(prior));
        guards.put(seal,Objects.toString(prior,""));
        var updates = new HashMap<>(changes);
        updates.put(key,json(next));
        String op = GenerationSpec.hash(List.of("rebuild/1",partition,key,json(next)));
        store.commit(new CatalogStore.Change(op,op,guards,updates,op,expiry));
        // 丢失回执重试可能遇到已经取消或被接管的旧请求。
        require(next.equals(status()));
        return next;
    }
}
