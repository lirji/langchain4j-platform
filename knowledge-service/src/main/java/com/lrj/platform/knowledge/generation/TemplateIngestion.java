package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.EvidencePlan;
import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.ChunkingPreview;
import com.lrj.platform.knowledge.lifecycle.DocumentParsingProperties;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.*;
import static com.lrj.platform.knowledge.generation.TableTemplateRegistry.check;

/** v9 受控准备入口。任务只携带标识，导入类型由服务端配置，解析结果不直接发布。 */
final class TemplateIngestion implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final CatalogStore store;
    private final String partition;
    private final TableTemplateRegistry registry;
    /** 按当前权限复核文档和任务，返回已批准的服务端导入类型。拒绝时必须失败关闭。 */
    interface JobAccess {
        String requireSource(IngestionJob job);
    }

    private final JobAccess jobAccess;
    private final IngestionJobStore jobs;
    private final DocumentSourceStore sources;
    private final DocumentSplitterFactory splitter;
    private final ChunkingPreview parser;
    private final DocumentParsingProperties limits;
    private final GenerationSpec.Artifacts artifacts;

    TemplateIngestion(CatalogStore store, String partition, TableTemplateRegistry.Access access,
                      JobAccess jobAccess, IngestionJobStore jobs, DocumentSourceStore sources, DocumentSplitterFactory splitter,
                      DocumentParsingProperties limits, GenerationSpec.Artifacts artifacts) {
        this.store = store;
        this.partition = partition;
        this.registry = new TableTemplateRegistry(store, partition, access, Clock.systemUTC());
        this.jobAccess = Objects.requireNonNull(jobAccess);
        this.jobs = jobs;
        this.sources = sources;
        this.splitter = splitter;
        this.parser = new ChunkingPreview(limits);
        this.limits = limits;
        this.artifacts = artifacts;
    }

    record Pin(String partition, String job, String input, String source, int revision, String digest,
               String generation, long epoch, long readFence, String profile) {}

    /** 在一个目录脚本内核实代次和审批。重放不能把同一个任务迁到另一代。 */
    Pin bind(String jobId) {
        var job = job(jobId);
        String source = authorizedSource(job);
        var approved = registry.resolve(source, artifacts.templates());
        var route = new ProjectionCatalog(store, partition).current();
        var pin = pin(job, source, approved.revision(), route);
        String key = field(jobId);
        if (store.read(key) == null) {
            check(route.gate() == GenerationRoute.Gate.OPEN);
            var expected = new HashMap<>(approved.conditions());
            expected.put("route", JSON.writeValueAsString(route));
            expected.put(key, "");
            String operation = GenerationSpec.hash(List.of(partition, key));
            store.commit(new CatalogStore.Change(operation, pin.input, expected,
                    Map.of(key, JSON.writeValueAsString(pin)), pin.digest));
        }
        verify(pin);
        return pin;
    }

    /** 只从权威任务和原件仓重开数据。调用方的工作预算负责租约与取消检查。 */
    EvidencePlan prepare(Pin pin, IngestionModelWork work) throws IOException {
        work.checkpoint();
        var job = verify(pin).job();
        var hash = sha256();
        ChunkingPreview.Preview input;
        try (var stream = new DigestInputStream(sources.open(partition, job.source()), hash)) {
            input = parser.inspect(stream, job.displayName());
        }
        check(job.source().contentHash().equals("sha256:" + HexFormat.of().formatHex(hash.digest())));
        // 子进程运行期间可能撤权或停读，在进入可能调用模型的切片阶段前重新校验。
        work.checkpoint();
        var approved = verify(pin).approved();
        var plan = splitter.planTables(input, approved.policy(), GenerationSpec.from(splitter, limits, artifacts), work);
        work.checkpoint();
        verify(pin);
        return plan;
    }

    /** 已冻结准备快照可以跨租约恢复，任务身份与模板条件仍须原子复核。 */
    Map<String,String> conditions(Pin pin) {
        var expected=new HashMap<>(verify(pin).approved().conditions());
        expected.put(field(pin.job),JSON.writeValueAsString(pin));
        return Map.copyOf(expected);
    }

    private record Verified(IngestionJob job, TableTemplateRegistry.Approved approved) {}

    private Verified verify(Pin pin) {
        check(partition.equals(pin.partition) && artifacts.templates().equals(pin.digest));
        var job = job(pin.job);
        check(pin.source.equals(authorizedSource(job)));
        var approved = registry.resolve(pin.source, pin.digest);
        var route = new ProjectionCatalog(store, partition).current();
        check(route.gate() == GenerationRoute.Gate.OPEN || route.gate() == GenerationRoute.Gate.DRAINING && !route.blocked());
        check(pin.equals(pin(job, pin.source, approved.revision(), route))
                && JSON.writeValueAsString(pin).equals(store.read(field(pin.job))));
        return new Verified(job, approved);
    }

    private String authorizedSource(IngestionJob job) {
        String source = jobAccess.requireSource(job);
        if (source == null || source.isBlank()) throw new SecurityException("TABLE_ACCESS_DENIED");
        return source;
    }

    private IngestionJob job(String id) {
        var job = jobs.find(partition, id).orElseThrow(() -> new IllegalStateException("TABLE_JOB_MISSING"));
        check(job.tenantId().equals(partition) && job.jobId().equals(id)
                && (job.status() == IngestionStatus.RECEIVED || job.status() == IngestionStatus.PROCESSING)
                && job.source().contentHash().matches("sha256:[0-9a-f]{64}"));
        return job;
    }

    private Pin pin(IngestionJob job, String source, int revision, GenerationRoute route) {
        var spec = GenerationSpec.from(splitter, limits, artifacts);
        check(spec.equals(route.spec()));
        // 重试时允许租约及任务修订变化，但不允许替换文档、原件、解析文件名或提交者。
        return new Pin(partition, job.jobId(), revisionOf(job), source, revision, artifacts.templates(),
                route.generation(), route.epoch(), route.readFence(), spec.fingerprint());
    }

    static String revisionOf(IngestionJob job) {
        return GenerationSpec.hash(List.of(job.documentId(), Long.toString(job.documentVersion()),
                job.userId(), job.idempotencyKey(), job.displayName(), JSON.writeValueAsString(job.source())));
    }

    private static String field(String id) { return "templates:job:" + GenerationSpec.hash(List.of(id)); }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    /** 释放共享的解析进程池。 */
    @Override public void close() { parser.close(); }
}
