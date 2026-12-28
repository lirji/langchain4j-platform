package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.ingest.job.IngestionSink;
import com.lrj.platform.knowledge.ingest.job.IngestionSinkState;
import com.lrj.platform.security.RequestDeadlineContext;
import tools.jackson.databind.ObjectMapper;
import java.util.*;

/** 停写窗口内的首次接管。候选与在线目录使用不同字段，任何中断均不产生读指针。 */
final class LegacyBootstrap {
    static final String MARKER = "bootstrap:pending";
    private static final int PAGE = 20;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final CatalogStore store;
    private final LegacyInventory inventory;
    private final String tenant;
    private final GenerationSpec spec;
    private final Map<String,String> approval;

    LegacyBootstrap(CatalogStore store, LegacyInventory inventory, String tenant, GenerationSpec spec,
                    Map<String,String> approval) {
        this.store = store;
        this.inventory = inventory;
        this.tenant = tenant;
        this.spec = spec;
        this.approval = Map.copyOf(approval);
    }

    record Item(ProjectionCatalog.Document document, String job) {}
    record Plan(String digest, String manifest, String profile, int live, int tombstones, String state) {}
    private record Batch(Plan plan, List<Item> items) {}
    private record Run(String digest, String ticket, String actor, int cursor, String state) {}

    private static void require(boolean valid) {
        if (!valid) throw new IllegalStateException("INDEX_BOOTSTRAP_CONFLICT");
    }

    /** 未接管的历史任务必须能证明每个必需写入已成功。删除仍保留身份，不恢复内容。 */
    private Batch scan() { return scan(false); }

    private Batch scan(boolean publishing) {
        var snapshot = inventory.verified();
        var report = snapshot.report();
        require(report.status().generation().isEmpty() && report.status().pending() == 0
                && report.unsettled() == 0 && report.inconsistent() == 0 && report.brokenSources() == 0
                && report.verifiedSources() == report.live() && !snapshot.reserved()
                && !snapshot.documents().isEmpty() && (publishing || store.documents().isEmpty()));
        var fields = new ArrayList<>(List.of("bootstrap/1", tenant, "G0", spec.fingerprint(), report.manifest()));
        var items = new ArrayList<Item>();
        for (var doc : new TreeMap<>(snapshot.documents()).values()) {
            var job = snapshot.jobs().get(doc.docId());
            require(job != null && tenant.equals(job.tenantId()) && tenant.equals(doc.tenantId()));
            if (!doc.deleted()) {
                require(job.requiredSinks().containsAll(Set.of(IngestionSink.REGISTRY, IngestionSink.AUTHORIZATION))
                        && job.requiredSinks().stream().allMatch(s -> job.sinks().get(s) == IngestionSinkState.SUCCEEDED));
            }
            var item = new Item(new ProjectionCatalog.Document(doc.docId(), doc.version(),
                    TemplateIngestion.revisionOf(job), 0, doc.deleted()), job.jobId());
            fields.add(JSON.writeValueAsString(item));
            items.add(item);
        }
        return new Batch(new Plan(GenerationSpec.hash(fields), report.manifest(), spec.fingerprint(),
                report.live(), report.tombstones(), "PREVIEW"), List.copyOf(items));
    }

    Plan preview() { return scan().plan(); }

    private static String key(String id) {
        return "bootstrap:item:" + GenerationSpec.hash(List.of(id));
    }

    private Map<String,String> guards(String marker) {
        var expected = new HashMap<>(approval);
        expected.put("route", "");
        expected.put(ManagedAdmission.PENDING, "");
        expected.put(MARKER, marker);
        return expected;
    }

    /** 断线重试从上一个原子页继续。每页连同当前进度和执行人一起写入，禁止混用新旧清单。 */
    Plan stage(String digest, String ticket, String actor) {
        require(ticket != null && ticket.matches("[a-zA-Z0-9_-]{1,64}") && actor != null && !actor.isBlank());
        var batch = scan();
        var plan = batch.plan();
        require(plan.digest().equals(digest));
        String subject = GenerationSpec.hash(List.of(tenant, actor));
        String marker = Objects.toString(store.read(MARKER), "");
        int cursor = 0;
        if (!marker.isEmpty()) {
            var saved = JSON.readValue(marker, Run.class);
            require(saved.digest().equals(digest) && saved.ticket().equals(ticket) && saved.actor().equals(subject));
            cursor = saved.cursor();
            require(cursor > 0 && cursor <= batch.items().size());
            // 恢复时不信任游标之前的字段仍然完整。
            for (var item : batch.items().subList(0, cursor))
                require(JSON.writeValueAsString(item).equals(store.read(key(item.document().id()))));
        }
        while (cursor < batch.items().size()) {
            RequestDeadlineContext.requireActive();
            var expected = guards(marker);
            var updates = new HashMap<String,String>();
            int end = Math.min(cursor + PAGE, batch.items().size());
            for (var item : batch.items().subList(cursor, end)) {
                String field = key(item.document().id());
                expected.put(field, "");
                updates.put(field, JSON.writeValueAsString(item));
            }
            marker = JSON.writeValueAsString(new Run(digest, ticket, subject, end, "STAGING"));
            updates.put(MARKER, marker);
            commit(expected, updates, marker);
            cursor = end;
        }
        // 删除、覆盖或原件变化均中止，旧清单永远不能直接作为上线凭据。
        require(batch.equals(scan()));
        String staged = JSON.writeValueAsString(new Run(digest, ticket, subject, cursor, "STAGED"));
        commit(guards(marker), Map.of(MARKER, staged), staged);
        return new Plan(digest, plan.manifest(), plan.profile(), plan.live(), plan.tombstones(), "STAGED");
    }

    private void commit(Map<String,String> expected, Map<String,String> updates, String result) {
        RequestDeadlineContext.requireActive();
        String op = GenerationSpec.hash(List.of("bootstrap", result));
        store.commit(new CatalogStore.Change(op, op, expected, updates, result));
        // 目录回执可能来自旧尝试，必须另外核对当前标记和模板审批。
        verifyMarker(result);
    }

    private void verifyMarker(String result) {
        var guard = guards(result);
        var keys = new ArrayList<>(guard.keySet());
        var values = store.readAll(keys);
        for (int i = 0; i < keys.size(); i++)
            require(guard.get(keys.get(i)).equals(Objects.toString(values.get(i), "")));
    }

    /** 仅供隔离构建器登记已核验候选。禁止从 HTTP 指定投影或变更业务版本。 */
    void register(String digest, ProjectionCatalog.Projection projection) {
        var marker = store.read(MARKER);
        require(marker != null);
        var run = JSON.readValue(marker, Run.class);
        require(run.state().equals("STAGED") && run.digest().equals(digest));
        var batch = scan();
        require(batch.plan().digest().equals(digest));
        var item = batch.items().stream().filter(i -> i.document().id().equals(projection.document()))
                .findFirst().orElseThrow(IllegalStateException::new);
        registerItem(marker,digest,item,projection);
    }

    private void registerItem(String marker,String digest,Item item,ProjectionCatalog.Projection projection) {
        projection.verify(new GenerationRoute(tenant, "G0", 1, 0, 0, GenerationRoute.Gate.FROZEN, true, spec),
                item.document());
        var expected = guards(marker);
        expected.put(key(projection.document()), JSON.writeValueAsString(item));
        var field = candidate(projection.document());
        expected.put(field, "");
        var value = JSON.writeValueAsString(projection);
        String op = GenerationSpec.hash(List.of("stage-projection", digest, field));
        store.commit(new CatalogStore.Change(op, op, expected, Map.of(field, value), digest));
        verifyMarker(marker);
        require(value.equals(store.read(field)) && JSON.writeValueAsString(item).equals(store.read(key(projection.document()))));
    }

    /** 单个维护窗口内从原件构建尚未登记的目标，失败后可按相同清单继续。 */
    void build(String digest, ProjectionWorker.Projector projector) {
        var batch=scan();
        String marker=store.read(MARKER);
        var run=staged(marker,digest,batch);
        var target=new GenerationRoute.WriteTarget(tenant,"G0",1,spec.fingerprint(),run.ticket(),1,
                GenerationRoute.Purpose.BOOTSTRAP);
        for (var item:batch.items()) {
            var doc=item.document();
            if (doc.deleted() || store.read(candidate(doc.id()))!=null) continue;
            Runnable guard=()->{
                RequestDeadlineContext.requireActive();
                verifyMarker(marker);
                require(approval.equals(projector.conditions()) &&
                        JSON.writeValueAsString(item).equals(store.read(key(doc.id()))));
            };
            guard.run();
            var projection=projector.prepare(doc,target,guard);
            guard.run();
            require(doc.id().equals(projection.document()));
            registerItem(marker,digest,item,projection);
        }
        // 原件按批复核，避免逐条登记时重复下载全部存量。
        require(batch.equals(scan()));
    }

    private static String candidate(String id) {
        return "bootstrap:projection:"+GenerationSpec.hash(List.of(id));
    }

    private Run staged(String marker,String digest,Batch batch) {
        require(marker!=null && batch.plan().digest().equals(digest));
        var run=JSON.readValue(marker,Run.class);
        require(run.state().equals("STAGED") && run.digest().equals(digest) && run.cursor()==batch.items().size());
        verifyMarker(marker);
        return run;
    }

    /** 仅供可信隔离驱动。审批绑定完整投影、原始盘点与独立核验结果，重试不得跳过实时核验。 */
    record Acceptance(String digest,String manifest,String report,String reviewer,long expiresAt) {
        Acceptance {
            GenerationSpec.checkDigest(digest);
            GenerationSpec.checkDigest(manifest);
            GenerationSpec.checkDigest(report);
            require(!reviewer.isBlank() && expiresAt>0);
        }
    }

    private GenerationRoute initial() {
        return new GenerationRoute(tenant,"G0",1,0,0,GenerationRoute.Gate.OPEN,false,spec);
    }

    String inspect(String digest,java.util.function.Predicate<ProjectionCatalog.Projection> verify) {
        var batch=scan(true);
        String marker=store.read(MARKER);
        staged(marker,digest,batch);
        var fields=new ArrayList<>(List.of("bootstrap-proof/1",digest,marker));
        for (var item:batch.items()) {
            RequestDeadlineContext.requireActive();
            var doc=item.document();
            String raw=store.read(candidate(doc.id()));
            require(JSON.writeValueAsString(item).equals(store.read(key(doc.id()))));
            if (doc.deleted()) { require(raw==null); continue; }
            require(raw!=null);
            var projection=JSON.readValue(raw,ProjectionCatalog.Projection.class);
            projection.verify(initial(),doc);
            require(verify.test(projection));
            fields.add(raw);
        }
        verifyMarker(marker);
        return GenerationSpec.hash(fields);
    }

    /** 先分批铺设不可见目录。路由缺失期间所有读写仍被隔离，最后一次条件提交才发布。 */
    String activate(Acceptance proof,String op,java.util.function.Predicate<ProjectionCatalog.Projection> verify) {
        String decision=GenerationSpec.hash(List.of("bootstrap-activate/1",tenant,spec.fingerprint(),JSON.writeValueAsString(proof)));
        String route=JSON.writeValueAsString(initial());
        var updates=Map.of("route",route,MARKER,decision);
        String receipt=store.read("result:"+op);
        if (receipt!=null) return new CatalogStore.Change(op,decision,guards(""),updates,route,proof.expiresAt()).resolve(receipt);
        require(store.nowMillis()<proof.expiresAt());
        var batch=scan(true);
        String marker=store.read(MARKER);
        var run=staged(marker,proof.digest(),batch);
        require(!run.actor().equals(GenerationSpec.hash(List.of(tenant,proof.reviewer()))));
        require(proof.manifest().equals(inspect(proof.digest(),verify)));
        var expectedIds=new HashSet<String>();
        for (int i=0;i<batch.items().size();i+=5) {
            RequestDeadlineContext.requireActive();
            var before=guards(marker);
            var page=new HashMap<String,String>();
            for (var item:batch.items().subList(i,Math.min(i+5,batch.items().size()))) {
                var doc=item.document();
                expectedIds.add(doc.id());
                before.put(key(doc.id()),JSON.writeValueAsString(item));
                page.put("doc:"+doc.id(),JSON.writeValueAsString(doc));
                if (!doc.deleted()) {
                    String raw=store.read(candidate(doc.id()));
                    require(raw!=null);
                    before.put(candidate(doc.id()),raw);
                    page.put(ProjectionCatalog.projection("G0",doc.id()),raw);
                }
            }
            page.keySet().forEach(k->before.put(k,""));
            String id=GenerationSpec.hash(List.of("bootstrap-page/1",proof.manifest(),Integer.toString(i)));
            store.commit(new CatalogStore.Change(id,id,before,page,id,proof.expiresAt()));
            page.forEach((k,v)->require(v.equals(store.read(k))));
        }
        require(store.documents().equals(expectedIds) && proof.manifest().equals(inspect(proof.digest(),verify)));
        require(batch.equals(scan(true)));
        RequestDeadlineContext.requireActive();
        return store.commit(new CatalogStore.Change(op,decision,guards(marker),updates,route,proof.expiresAt()));
    }
}
