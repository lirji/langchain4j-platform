package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.*;
import com.lrj.platform.security.RequestDeadlineContext;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** 停写窗口的只读接管盘点。服务端重读原件并核对两个权威快照，外部只能取得汇总。 */
final class LegacyInventory {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final int LIMIT=1000;
    private static final long BYTES=256L*1024*1024;
    private final String tenant;
    private final CatalogStore store;
    private final DocumentRegistry documents;
    private final IngestionJobStore jobs;
    private final DocumentSourceStore sources;

    LegacyInventory(String tenant,CatalogStore store,DocumentRegistry documents,IngestionJobStore jobs,
                    DocumentSourceStore sources) {
        this.tenant=tenant;
        this.store=store;
        this.documents=documents;
        this.jobs=jobs;
        this.sources=sources;
    }

    record Status(String generation,long epoch,long sequence,long readFence,String profile,String gate,long pending) {}
    record Report(Status status,int live,int tombstones,int tasks,int unsettled,int inconsistent,
                  int verifiedSources,int brokenSources,int unmatchedReservations,String manifest,boolean empty) {}
    private record Snapshot(Status status,Map<String,DocumentInfo> docs,Map<String,IngestionJob> tasks,Map<String,String> reservations) {}

    Status status() {
        var status = routingStatus();
        if (status.generation().isEmpty() && store.read(LegacyBootstrap.MARKER) != null)
            return new Status("",0,0,0,"","BOOTSTRAP",status.pending());
        return status;
    }

    // 候选进度不属于原始存量输入，不能因自身写入导致批准摘要漂移。
    private Status routingStatus() {
        var raw=store.read("route");
        long pending=Long.parseLong(Objects.toString(store.read(ManagedAdmission.PENDING),"0"));
        if (pending<0) throw invalid();
        if (raw==null) return new Status("",0,0,0,"","UNINITIALIZED",pending);
        var route=JSON.readValue(raw,GenerationRoute.class);
        if (!tenant.equals(route.partition())) throw invalid();
        return new Status(route.generation(),route.epoch(),route.sequence(),route.readFence(),route.spec().fingerprint(),route.gate().name(),pending);
    }

    private Snapshot snapshot() {
        var docs=new TreeMap<String,DocumentInfo>();
        var tasks=new TreeMap<String,IngestionJob>();
        for (var doc:documents.inventory(tenant,LIMIT)) {
            if (!tenant.equals(doc.tenantId()) || docs.put(doc.docId(),doc)!=null) throw invalid();
        }
        for (var job:jobs.inventory(tenant,LIMIT)) {
            if (!tenant.equals(job.tenantId()) || tasks.put(job.jobId(),job)!=null) throw invalid();
        }
        return new Snapshot(routingStatus(),docs,tasks,new TreeMap<>(store.reservations()));
    }

    /** 旧任务没有可信原件时记录缺口，绝不拿搜索片段代替原件。 */
    Report inspect() { return verified().report(); }

    record Verified(Report report,Map<String,DocumentInfo> documents,Map<String,IngestionJob> jobs,
                    boolean reserved,String contentManifest) {}

    /** 直接交付本次核验过的清单，避免盘点后再查一次取到不同版本。 */
    Verified verified() {
        RequestDeadlineContext.requireActive();
        var frozen=snapshot();
        var fields=new ArrayList<String>();
        var current=new HashMap<String,IngestionJob>();
        int unsettled=0, inconsistent=0, verified=0, broken=0, tombstones=0;
        long remaining=BYTES;
        for (var job:frozen.tasks.values()) {
            fields.add(GenerationSpec.hash(List.of(job.jobId(),job.documentId(),Long.toString(job.documentVersion()),
                    job.status().name(),Long.toString(job.revision()),JSON.writeValueAsString(job.source()))));
            if (job.status()!=IngestionStatus.READY && job.status()!=IngestionStatus.DELETED) unsettled++;
            var doc=frozen.docs.get(job.documentId());
            if (doc==null || doc.version()<job.documentVersion()) inconsistent++;
            else if (doc.version()==job.documentVersion() && current.put(job.documentId(),job)!=null) throw invalid();
        }
        for (var doc:frozen.docs.values()) {
            RequestDeadlineContext.requireActive();
            fields.add(JSON.writeValueAsString(doc));
            var job=current.get(doc.docId());
            if (doc.deleted()) {
                tombstones++;
                if (job==null || job.status()!=IngestionStatus.DELETED) inconsistent++;
                continue;
            }
            if (job==null || job.status()!=IngestionStatus.READY || !job.displayName().equals(doc.displayName())
                    || !Objects.equals(job.category(),doc.category()) || !job.source().contentType().equals(doc.contentType())
                    || job.source().size()!=doc.sizeBytes()) {
                inconsistent++;
                continue;
            }
            if (job.source().size()>remaining) throw new IllegalStateException("INDEX_INVENTORY_LIMIT");
            remaining-=job.source().size();
            if (verifySource(job.source())) verified++; else broken++;
        }
        // SQL 提交前退出会留下只有目录、没有任务的保留。只报告差异，不擅自释放写资格。
        var status=frozen.status;
        var byRequest=new HashMap<String,IngestionJob>();
        frozen.tasks.values().forEach(job->byRequest.put(ManagedAdmission.field(job),job));
        int unmatched=0, pending=0;
        var route=status.generation().isEmpty()?null:new ProjectionCatalog(store,tenant).current();
        for (var entry:frozen.reservations.entrySet()) {
            fields.add(entry.getKey());
            fields.add(entry.getValue());
            var job=byRequest.get(entry.getKey());
            if (entry.getValue().startsWith("published:")) {
                if (job==null || !entry.getValue().equals("published:"+job.jobId())) unmatched++;
            } else if (entry.getValue().startsWith("withdrawn:")) {
                // 恢复旧 SQL 备份后可能缺少核销记录，此时不能把目录零未决误判为一致。
                String digest=entry.getKey().substring("admission:".length());
                String fingerprint=entry.getValue().substring("withdrawn:".length());
                if (job!=null || !digest.matches("[0-9a-f]{64}") || !fingerprint.matches("[0-9a-f]{64}")
                        || !jobs.withdrawn(tenant,digest,fingerprint)) unmatched++;
            } else {
                pending++;
                if (job==null || route==null || !entry.getValue().equals(ManagedAdmission.fingerprint(job,route))
                        || job.status()==IngestionStatus.READY || job.status()==IngestionStatus.DELETED) unmatched++;
            }
        }
        if (status.pending()!=pending) inconsistent++;
        boolean empty=frozen.reservations.isEmpty() && frozen.docs.isEmpty() && frozen.tasks.isEmpty() && status.pending()==0
                && status.generation().isEmpty() && store.read(LegacyBootstrap.MARKER)==null && store.documents().isEmpty();
        if (!frozen.equals(snapshot())) throw invalid();
        // 灾备提升纪元后，仍需独立核对业务输入。原始盘点的摘要格式保持不变。
        var inputs=new ArrayList<>(List.of("recovery-content/1",tenant));
        inputs.addAll(fields);
        fields.addAll(0,List.of("inventory/1",tenant,JSON.writeValueAsString(frozen.status)));
        var report=new Report(status,frozen.docs.size()-tombstones,tombstones,frozen.tasks.size(),unsettled,inconsistent,
                verified,broken,unmatched,GenerationSpec.hash(fields),empty);
        return new Verified(report,Map.copyOf(frozen.docs),Map.copyOf(current),!frozen.reservations.isEmpty(),
                GenerationSpec.hash(inputs));
    }

    private boolean verifySource(DocumentSourceRef source) {
        try (var input=sources.open(tenant,source)) {
            var digest=MessageDigest.getInstance("SHA-256");
            byte[] buffer=new byte[65536];
            long remaining=source.size();
            while (remaining>0) {
                RequestDeadlineContext.requireActive();
                int n=input.read(buffer,0,(int)Math.min(buffer.length,remaining));
                if (n<=0) return false;
                digest.update(buffer,0,n);
                remaining-=n;
            }
            return input.read()==-1 && source.contentHash().equals("sha256:"+HexFormat.of().formatHex(digest.digest()));
        } catch (IOException missing) { return false; }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static IllegalStateException invalid() { return new IllegalStateException("INDEX_INVENTORY_CHANGED"); }
}
