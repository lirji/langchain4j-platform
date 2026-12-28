package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.authz.AuthzMode;
import com.lrj.platform.knowledge.authz.KnowledgeAuthz;
import com.lrj.platform.knowledge.evidence.EvidenceArchive;
import com.lrj.platform.protocol.knowledge.SentenceEvidence;
import com.lrj.platform.security.TenantContext;
import java.io.IOException;
import java.util.*;

/** 从受信检索的最终命中展开证据，授权服务必须处于强制模式。 */
final class VerifiedEvidenceQuery {
    private final ProjectionCatalog catalog;
    private final KnowledgeAuthz authz;
    private final EvidenceArchive.Reader reader;
    private final EvidenceReceipts receipts;
    private final java.util.function.Predicate<EvidenceArchive.Identity> committed;

    record Hit(EvidenceArchive.Identity identity, int chunk) {}
    private record Caller(String tenant, String user, String owner, String subject) {}

    VerifiedEvidenceQuery(ProjectionCatalog catalog, KnowledgeAuthz authz, EvidenceArchive.Reader reader,
                          EvidenceReceipts receipts) {
        this(catalog,authz,reader,receipts,ignored -> true);
    }

    VerifiedEvidenceQuery(ProjectionCatalog catalog, KnowledgeAuthz authz, EvidenceArchive.Reader reader,
                          EvidenceReceipts receipts, java.util.function.Predicate<EvidenceArchive.Identity> committed) {
        this.committed = committed;
        this.catalog = catalog;
        this.authz = authz;
        this.reader = reader;
        this.receipts = receipts;
    }

    /** 仅消费同一视图的已排序命中。整批共享读取预算，出错不返回部分正文。 */
    SentenceEvidence select(GenerationRoute.ReadView view, List<Hit> hits, Runnable checkpoint) throws IOException {
        if (hits.size() > 128) throw new IllegalArgumentException("EVIDENCE_READ_LIMIT");
        var caller = caller();
        require(view.partition().equals(caller.tenant) && catalog.current().view().equals(view));
        var budget = new Budget(reader, checkpoint);
        var selected = new ArrayList<SentenceEvidence.Group>();
        var claims = new LinkedHashMap<String,EvidenceReceipts.Claim>();
        var seen = new HashMap<EvidenceArchive.Identity,Set<Integer>>();
        boolean partial = false;
        int chars = 16384, entries = 128;
        for (var hit : new LinkedHashSet<>(List.copyOf(hits))) {
            checkpoint.run();
            if (entries <= 0 || chars <= 0) { partial = true; break; }
            var identity = hit.identity;
            var prior = seen.computeIfAbsent(identity, ignored -> new HashSet<>());
            var result = catalog.evidence(view, identity, List.of(hit.chunk), budget, id -> {
                checkpoint.run();
                return allowed(caller, id);
            }, 16384, 128);
            partial |= result.partial();
            for (var group : result.groups()) {
                if (!prior.add(group.id())) continue;
                int count = group.entries().size();
                int cost = group.entries().stream().mapToInt(e -> e.text().length()+1).sum()
                        - (selected.isEmpty() ? 1 : 0);
                if (count > entries || cost > chars) { partial = true; continue; }
                var id = "g" + (selected.size()+1);
                var mapped = new SentenceEvidence.Group(id, identity.document(), identity.version(),
                        group.entries().stream().map(VerifiedEvidenceQuery::entry).toList());
                claims.put(id, new EvidenceReceipts.Claim(identity, mapped.digest()));
                selected.add(mapped);
                chars -= cost;
                entries -= count;
            }
        }
        if (selected.isEmpty()) return new SentenceEvidence(null, List.of(), partial);
        var snapshot = new EvidenceReceipts.Snapshot(caller.subject, view, claims);
        checkpoint.run();
        String receipt = receipts.issue(caller.owner, snapshot);
        var evidence = new SentenceEvidence(receipt, selected, partial);
        verify(evidence.proof(), checkpoint);
        return evidence;
    }

    /** 只核验组子集，不通过回执取回正文。每个文档在本次复核内只做一次权限查询。 */
    void verify(SentenceEvidence.Proof proof, Runnable checkpoint) {
        checkpoint.run();
        var caller = caller();
        var saved = receipts.lookup(caller.owner, proof.receipt());
        require(saved != null && saved.subject().equals(caller.subject)
                && saved.view().partition().equals(caller.tenant));
        var documents = new LinkedHashSet<EvidenceArchive.Identity>();
        proof.groups().forEach((id, digest) -> {
            var claim = saved.claims().get(id);
            require(claim != null && claim.digest().equals(digest));
            documents.add(claim.identity());
        });
        for (var identity : documents) {
            checkpoint.run();
            require(allowed(caller, identity));
            var current = catalog.visible(saved.view(), identity.document());
            require(current != null && current.evidenceRoot() != null && current.identity().equals(identity));
        }
        checkpoint.run();
        require(caller.equals(caller()) && saved.equals(receipts.lookup(caller.owner, proof.receipt()))
                && saved.view().equals(catalog.current().view()));
    }

    private boolean allowed(Caller caller, EvidenceArchive.Identity identity) {
        return caller.equals(caller()) && identity.partition().equals(caller.tenant)
                && committed.test(identity) && authz.checkDocument(caller.tenant, caller.user, identity.document(), "view");
    }

    private Caller caller() {
        var tenant = TenantContext.captureRaw();
        require(authz.mode() == AuthzMode.ENFORCE && tenant != null && !tenant.tenantId().isBlank()
                && !tenant.userId().isBlank() && !"anonymous".equals(tenant.userId()));
        String owner = GenerationSpec.hash(List.of(tenant.tenantId(), tenant.userId()));
        var fields = new ArrayList<>(List.of(owner, Objects.toString(tenant.department(), "")));
        fields.addAll(new TreeSet<>(tenant.scopes()));
        return new Caller(tenant.tenantId(), tenant.userId(), owner, GenerationSpec.hash(fields));
    }

    private static SentenceEvidence.Entry entry(EvidenceArchive.Entry e) {
        var loc = e.location();
        return new SentenceEvidence.Entry(e.text(), new SentenceEvidence.Range(e.unit(), e.from(), e.to(),
                loc.page(), loc.paragraph(), loc.sheet(), loc.table(), e.row(), e.column(), loc.lineStart(), loc.lineEnd()));
    }

    private static void require(boolean allowed) {
        if (!allowed) throw new SecurityException("EVIDENCE_STALE");
    }

    /** 缓存仅存活一个查询，命中缓存仍经过归档读前和读后检查。 */
    private static final class Budget implements EvidenceArchive.Reader {
        private final Map<String,byte[]> cache = new HashMap<>();
        private final EvidenceArchive.Reader reader;
        private final Runnable checkpoint;
        private int bytes = 2 * 1024 * 1024;
        Budget(EvidenceArchive.Reader reader, Runnable checkpoint) {
            this.reader = reader;
            this.checkpoint = checkpoint;
        }
        @Override public byte[] get(String scope, EvidenceArchive.Ref ref) throws IOException {
            checkpoint.run();
            String key = scope + ":" + ref.hash();
            if (cache.containsKey(key)) return cache.get(key);
            if (cache.size() >= 32 || bytes < ref.size()) throw new IOException("EVIDENCE_READ_LIMIT");
            bytes -= ref.size();
            var data = reader.get(scope, ref);
            cache.put(key, data);
            return data;
        }
    }
}
