package com.lrj.platform.knowledge.generation;

import java.util.*;
import tools.jackson.databind.ObjectMapper;
import static com.lrj.platform.knowledge.generation.GenerationBuildService.require;

/** 隔离维护驱动。只回收独占的代次资源，禁止将共享原件或用户传入的路径交给删除器。 */
final class GenerationCleanup {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final CatalogStore store;
    private final ProjectionCatalog catalog;
    private final Inventory inventory;

    GenerationCleanup(CatalogStore store,String partition,Inventory inventory) {
        this.store=store;
        this.catalog=new ProjectionCatalog(store,partition);
        this.inventory=inventory;
    }

    enum Kind { VECTOR, KEYWORD, EVIDENCE }
    record Resource(Kind kind,String partition,String generation,String identity) {
        Resource {
            Objects.requireNonNull(kind);
            GenerationSpec.checkDigest(identity);
        }
    }
    interface Inventory {
        /** 只有备份、保留窗口、法务、在途请求和共享引用均核实后才允许回收。 */
        boolean released(GenerationRoute retired);
        List<Resource> scan(GenerationRoute retired);
        /** 删除端必须以不变身份和归属为条件，允许精确对象已不存在，禁止前缀删除。 */
        void deleteOwned(Deletion deletion);
    }
    /** 仅清理协调器能创建单件授权，适配器须在网络预读后、变更前再次核对。 */
    static final class Deletion {
        private final Resource resource;
        private final Runnable guard;
        private Deletion(Resource resource,Runnable guard) { this.resource=resource; this.guard=guard; }
        Resource resource() { return resource; }
        void check() { guard.run(); }
    }

    record Plan(GenerationRoute active,GenerationRoute retired,List<Resource> resources) {
        Plan { resources=List.copyOf(resources); }
        String digest() { return GenerationSpec.hash(List.of("purge/1",JSON.writeValueAsString(this))); }
    }

    static String field(String target) { return "purge:"+target; }

    private GenerationRoute eligible(GenerationRoute approved,GenerationRoute retired) {
        var active=catalog.current();
        // 已永久隔离的旧代可以跨当前代的普通增量继续收尾。换代、停读或栅栏变化仍需独立复核。
        require(active.generation().equals(approved.generation()) && active.partition().equals(approved.partition())
                && active.epoch()==approved.epoch() && active.readFence()==approved.readFence()
                && active.sequence()>=approved.sequence() && active.spec().equals(approved.spec())
                && approved.gate()==GenerationRoute.Gate.OPEN && active.gate()==GenerationRoute.Gate.OPEN
                && !active.generation().equals(retired.generation()) && active.partition().equals(retired.partition())
                && retired.gate()==GenerationRoute.Gate.FROZEN && retired.epoch()<active.epoch()-1
                && JSON.writeValueAsString(retired).equals(store.read("retired:"+retired.generation()))
                && inventory.released(retired));
        return active;
    }

    private List<Resource> scan(GenerationRoute target) {
        var items=new ArrayList<>(inventory.scan(target));
        require(items.size()<=256 && new HashSet<>(items).size()==items.size());
        for (var r:items) require(r.partition.equals(target.partition()) && r.generation.equals(target.generation()));
        items.sort(Comparator.comparing(Resource::kind).thenComparing(Resource::identity));
        return List.copyOf(items);
    }

    Plan plan(String generation) {
        require(generation.matches("[A-Za-z0-9_-]{1,64}") && store.read(field(generation))==null);
        var active=catalog.current();
        String raw=store.read("retired:"+generation);
        require(raw!=null && raw.startsWith("{"));
        var retired=JSON.readValue(raw,GenerationRoute.class);
        require(generation.equals(retired.generation()));
        eligible(active,retired);
        var resources=scan(retired);
        require(!resources.isEmpty());
        return new Plan(active,retired,resources);
    }

    /** 永久封锁代次名后才开始外删。丢回执先重扫，发生额外资源或归属变化即停。 */
    void purge(Plan plan,String approved,String reviewer,String operator,long expiresAt) {
        require(plan.digest().equals(approved) && !reviewer.isBlank() && !operator.isBlank()
                && !reviewer.equals(operator) && expiresAt>store.nowMillis());
        var retired=plan.retired();
        String target=retired.generation(), key=field(target);
        String locked="locked:"+approved, done="done:"+approved;
        String prior=store.read(key);
        var active=eligible(plan.active(),retired);
        if (done.equals(prior)) { require(scan(retired).isEmpty()); return; }
        require(prior==null || locked.equals(prior));
        if (prior==null) {
            require(active.equals(plan.active()) && plan.resources().equals(scan(retired)) && !plan.resources().isEmpty());
            String job=GenerationBuildService.field(target);
            String raw=store.read(job);
            if (raw!=null) require(JSON.readValue(raw,GenerationBuildService.Job.class).idle());
            String seal="seal:"+target;
            var guards=Map.of("route",JSON.writeValueAsString(plan.active()),key,"",
                    "retired:"+target,JSON.writeValueAsString(retired),job,Objects.toString(raw,""),
                    seal,store.read(seal)==null?"":"consumed");
            String op=GenerationSpec.hash(List.of("lock",approved,operator,reviewer));
            store.commit(new CatalogStore.Change(op,op,guards,Map.of(key,locked),approved,expiresAt));
        }
        for (var item:plan.resources()) {
            com.lrj.platform.security.RequestDeadlineContext.requireActive();
            var remaining=scan(retired);
            require(plan.resources().containsAll(remaining));
            active=eligible(plan.active(),retired);
            require(locked.equals(store.read(key)) && store.nowMillis()<expiresAt);
            String id=GenerationSpec.hash(List.of("purge-item/1",approved,JSON.writeValueAsString(item)));
            String receipt=key+":"+id;
            if (store.read(receipt)!=null) {
                // 已核实删除的对象再次出现，不能按旧批准静默重删。
                require(approved.equals(store.read(receipt)) && !remaining.contains(item));
                continue;
            }
            if (remaining.contains(item)) inventory.deleteOwned(new Deletion(item,()->{
                com.lrj.platform.security.RequestDeadlineContext.requireActive();
                eligible(plan.active(),retired);
                require(locked.equals(store.read(key)) && store.read(receipt)==null && store.nowMillis()<expiresAt);
            }));
            require(!scan(retired).contains(item));
            store.commit(new CatalogStore.Change(id,id,Map.of("route",JSON.writeValueAsString(active),
                    key,locked,receipt,""),Map.of(receipt,approved),approved,expiresAt));
        }
        require(scan(retired).isEmpty());
        String op=GenerationSpec.hash(List.of("done",approved));
        active=eligible(plan.active(),retired);
        store.commit(new CatalogStore.Change(op,op,Map.of("route",JSON.writeValueAsString(active),key,locked),
                Map.of(key,done),approved,expiresAt));
    }
}
