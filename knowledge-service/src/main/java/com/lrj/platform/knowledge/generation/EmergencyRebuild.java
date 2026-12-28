package com.lrj.platform.knowledge.generation;

import java.util.*;
import tools.jackson.databind.ObjectMapper;
import static com.lrj.platform.knowledge.generation.GenerationBuildService.*;
import static com.lrj.platform.knowledge.generation.GenerationRoute.Gate.*;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;

/** 已停读期间的内部重建授权。只可由可信控制方在核对隔离状态后创建，不能用作恢复读权限。 */
record EmergencyRebuild(GenerationRoute stopped,String target,String profile,String run,boolean reverse,
                        String operator,String reviewer,long expiresAt) {
    private static final ObjectMapper JSON=new ObjectMapper();
    EmergencyRebuild {
        require(stopped.gate()==SUSPENDED && stopped.blocked() && stopped.readFence()>0
                && !target.equals(stopped.generation()) && target.matches("[A-Za-z0-9_-]{1,64}")
                && run.matches("[A-Za-z0-9_-]{1,64}") && !operator.isBlank() && !reviewer.isBlank()
                && !reviewer.equals(operator) && expiresAt>0);
        GenerationSpec.checkDigest(profile);
    }

    private static String json(Object value) { return JSON.writeValueAsString(value); }

    static String field(Job job) {
        return "maintenance:"+GenerationSpec.hash(List.of(job.target(),Long.toString(job.epoch()),job.run()));
    }

    private boolean matches(Job job,GenerationRoute route) {
        return route.blocked() && route.partition().equals(stopped.partition())
                && route.generation().equals(stopped.generation()) && route.epoch()==stopped.epoch()
                && route.readFence()==stopped.readFence() && route.sequence()>=stopped.sequence()
                && route.spec().equals(stopped.spec()) && target.equals(job.target()) && run.equals(job.run())
                && profile.equals(job.profile()) && job.epoch()==route.epoch() && job.readFence()==route.readFence()
                && job.source().equals(route.generation()) && job.sourceProfile().equals(route.spec().fingerprint());
    }

    /** 新授权与任务栅栏一起登记，不能由一般 worker 领取。恢复点不允许跨分区、源纪元或规格。 */
    Job prepare(CatalogStore store,GenerationSpec spec,Job old,Map<String,String> guards,Map<String,String> updates) {
        require(profile.equals(spec.fingerprint()) && store.nowMillis()<expiresAt);
        long base=stopped.sequence();
        String cursor="";
        long applied=base;
        Phase phase=Phase.SCAN;
        String retired="retired:"+target;
        String prior=store.read(retired);
        guards.put(retired,Objects.toString(prior,""));
        if (reverse) {
            require(prior!=null && prior.startsWith("{"));
            var previous=JSON.readValue(prior,GenerationRoute.class);
            require(previous.partition().equals(stopped.partition()) && previous.generation().equals(target)
                    && previous.spec().equals(spec) && previous.gate()==FROZEN
                    && Math.incrementExact(previous.epoch())==stopped.epoch() && previous.sequence()<=base);
            applied=base=previous.sequence();
            phase=Phase.REPLAY;
        } else {
            require(prior==null);
            if (old==null) guards.put("builds:"+target,"");
        }
        long fence=0;
        if (old!=null) {
            require(!old.run().equals(run) && old.until()<=store.nowMillis() && old.phase()!=Phase.CANCELLED);
            fence=Math.incrementExact(old.fence());
            if (old.epoch()==stopped.epoch()) {
                require(stopped.generation().equals(old.source()) && stopped.spec().fingerprint().equals(old.sourceProfile())
                        && old.readFence()<=stopped.readFence() && old.applied()<=stopped.sequence()
                        && (!reverse || old.base()==base && old.phase()==Phase.REPLAY));
                base=old.base();
                applied=old.applied();
                cursor=old.cursor();
                phase=old.phase();
            } else require(reverse && old.idle() && old.phase()==Phase.REPLAY && old.epoch()<stopped.epoch()-1);
        }
        var next=new Job(run,stopped.generation(),stopped.epoch(),stopped.readFence(),stopped.spec().fingerprint(),
                target,profile,base,cursor,applied,phase,"",fence,0);
        String key=field(next);
        guards.put(key,"");
        updates.put(key,json(this));
        return next;
    }

    /** 逐批检查登记与过期时间。撤销和提交争用同一字段，响应未知时旧资格不能触发下一批。 */
    void check(CatalogStore store,GenerationRoute route,Job job) {
        require(matches(job,route) && store.nowMillis()<expiresAt && json(this).equals(store.read(field(job))));
    }

    void revoke(CatalogStore store) {
        var route=new ProjectionCatalog(store,stopped.partition()).current();
        var job=JSON.readValue(store.read(GenerationBuildService.field(target)),Job.class);
        require(matches(job,route));
        String op=GenerationSpec.hash(List.of("revoke-maintenance/1",json(this)));
        store.commit(new CatalogStore.Change(op,op,Map.of("route",json(route),field(job),json(this)),
                Map.of(field(job),"revoked"),op));
    }

    /** 封存和最终切换都需对同一授权做 CAS，封存期限不得晚于维护授权。 */
    static void guard(CatalogStore store,Seal proof,Map<String,String> guards) {
        if (!proof.frozen().blocked()) return;
        String key=GenerationBuildService.field(proof.next().generation());
        String raw=store.read(key);
        require(raw!=null);
        var job=JSON.readValue(raw,Job.class);
        String grant=store.read(field(job));
        require(grant!=null && grant.startsWith("{"));
        var authorization=JSON.readValue(grant,EmergencyRebuild.class);
        require(authorization.matches(job,proof.frozen()) && job.idle() && job.phase()==Phase.REPLAY
                && proof.applied()==job.applied() && proof.next().generation().equals(job.target())
                && proof.next().spec().fingerprint().equals(job.profile()) && proof.expiresAt()<=authorization.expiresAt);
        guards.put(key,raw);
        guards.put(field(job),grant);
    }
}
