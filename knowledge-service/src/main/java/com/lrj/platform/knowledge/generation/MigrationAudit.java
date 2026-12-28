package com.lrj.platform.knowledge.generation;

import tools.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import java.util.function.Predicate;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;

/** 离线对账。外部权威清单包含墓碑，目标清单只含可服务的制品。任一不一致都不发封存凭据。 */
final class MigrationAudit {
    private static final ObjectMapper JSON=new ObjectMapper();
    private MigrationAudit() {}

    /** 每条完成通知必须对应已核实的日志，乱序完成不能跨洞推进。 */
    static final class Watermark {
        private final Set<Long> pending=new HashSet<>();
        private long applied;
        Watermark(long start) {
            require(start>=0);
            applied=start;
        }
        synchronized long acknowledge(long sequence) {
            require(sequence>0);
            if (sequence>applied) {
                require(sequence-applied<=100_000);
                pending.add(sequence);
                while (applied<Long.MAX_VALUE && pending.remove(applied+1)) applied++;
            }
            return applied;
        }
    }

    /** 从独立的基线和提交记录重建状态，检查目录、目标制品和当前访问策略。 */
    static Seal verify(CatalogStore store, GenerationRoute frozen, GenerationRoute target,
                       long baseline, Collection<Document> snapshot, Collection<Document> commits,
                       Map<String,String> inventory, Predicate<Projection> liveCheck,
                       Clock clock, Instant validUntil) {
        var catalog=new ProjectionCatalog(store,frozen.partition());
        require(frozen.equals(catalog.current()) && clock.instant().isBefore(validUntil)
                && baseline>=0 && baseline<=frozen.sequence() && frozen.sequence()-baseline<=100_000
                && frozen.activate(frozen,frozen.sequence(),target.generation(),target.spec()).equals(target));
        String freeze=catalog.freezeId();
        require(freeze!=null);
        long builds=catalog.builds(target.generation());
        var expected=new TreeMap<String,Document>();
        for (var doc:snapshot) {
            require(doc.sequence()<=baseline);
            var prior=expected.putIfAbsent(doc.id(),doc);
            require(prior==null || prior.equals(doc));
        }
        var deltas=new TreeMap<Long,Document>();
        for (var doc:commits) {
            require(doc.sequence()>baseline && doc.sequence()<=frozen.sequence());
            var prior=deltas.putIfAbsent(doc.sequence(),doc);
            require(prior==null || prior.equals(doc));
        }
        long applied=baseline;
        for (var doc:deltas.values()) {
            require(doc.sequence()==++applied && JSON.writeValueAsString(doc).equals(store.read("delta:"+applied)));
            var old=expected.put(doc.id(),doc);
            require(old==null ? doc.version()==1 && !doc.deleted() : !old.deleted() &&
                    (doc.deleted() ? doc.version()==old.version() && doc.revision().equals(old.revision())
                    : doc.version()==Math.incrementExact(old.version()) && !doc.revision().equals(old.revision())));
        }
        require(applied==frozen.sequence() && store.documents().equals(expected.keySet()));
        var remaining=new HashMap<>(inventory);
        var manifest=new ArrayList<>(List.of("migration/2",freeze,target.partition(),target.generation(),
                Long.toString(target.epoch()),target.spec().fingerprint(),Long.toString(applied)));
        for (var doc:expected.values()) {
            String raw=JSON.writeValueAsString(doc);
            require(raw.equals(store.read("doc:"+doc.id())));
            manifest.add(raw);
            if (doc.deleted()) continue;
            var projection=catalog.checked(target,doc);
            require(projection.artifact().equals(remaining.remove(doc.id())) && liveCheck.test(projection));
            manifest.add(JSON.writeValueAsString(projection));
        }
        require(remaining.isEmpty() && frozen.equals(catalog.current())
                && freeze.equals(catalog.freezeId()) && builds==catalog.builds(target.generation()) && clock.instant().isBefore(validUntil));
        return new Seal(frozen,target,applied,GenerationSpec.hash(manifest),builds,validUntil.toEpochMilli(),freeze);
    }

    private static void require(boolean pass) {
        if (!pass) throw new IllegalStateException("INDEX_AUDIT_INCOMPLETE");
    }
}
