package com.lrj.platform.knowledge.ingest.job;

import com.lrj.platform.knowledge.lifecycle.DocumentInfo;
import com.lrj.platform.migrations.SchemaMigrationRunner;
import com.lrj.platform.migrations.SchemaName;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

/** 独立可变组织目录与实际 JDBC 任务，所有主体均为合成身份。 */
class ExecutionIdentityV9Test {
    private static final Instant NOW=Instant.parse("2026-12-29T00:00:00Z");
    private final Clock clock=Clock.fixed(NOW,ZoneOffset.UTC);
    private final ObjectMapper mapper=new ObjectMapper();
    private final DriverManagerDataSource source=source();
    private final Directory directory=new Directory();
    private final AtomicInteger writes=new AtomicInteger();

    private static DriverManagerDataSource source() {
        String url=System.getenv("MP_INGEST_TEST_DB_URL");
        if (url!=null && !url.contains("/lc4j_mp_it_")) throw new IllegalArgumentException("isolated test schema required");
        var source=new DriverManagerDataSource(
                url==null ? "jdbc:h2:mem:execution-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1":url,
                url==null ? "sa":System.getenv("MP_TEST_DB_USER"),url==null ? "":System.getenv("MP_TEST_DB_PASSWORD"));
        SchemaMigrationRunner.migrate(source, SchemaName.KNOWLEDGE_INGESTION);
        return source;
    }

    private static class Directory implements IngestionExecutionAuthority {
        String department="sales",membership="7";
        boolean outage;
        Runnable during=()->{};
        @Override public Binding bind(IngestionJob job,String fingerprint) {
            return new Binding(fingerprint,"ref-"+job.jobId(),"USER","7",NOW.plusSeconds(300).toEpochMilli(),"issued");
        }
        @Override public Decision check(IngestionJob job,Binding binding,String stage) {
            if (outage) throw new IllegalStateException("sensitive message");
            during.run();
            return new Decision(binding.fingerprint(),binding.reference(),binding.kind(),membership,job.tenantId(),"alice",
                    department,Set.of("ingest"),true,"23","checked",NOW,NOW.plusSeconds(5));
        }
    }

    private JdbcIngestionJobStore secure() {
        return new JdbcIngestionJobStore(source,mapper,5,directory,clock);
    }

    private IngestionJob job() {
        String id=UUID.randomUUID().toString();
        return IngestionJob.received(id,"key-"+id,"acme-"+id,"alice",Set.of("ingest"),"sales","trace",
                "doc-"+id,"guide.txt","manual",1,true,
                new DocumentSourceRef("knowledge","acme-"+id+"/"+id,"sha256:"+id,"text/plain",5),
                Set.of(IngestionSink.VECTOR,IngestionSink.REGISTRY),NOW);
    }

    private PreparedIngestionDocument prepared(IngestionJob job) {
        return new PreparedIngestionDocument(new DocumentInfo(job.documentId(),job.tenantId(),job.displayName(),
                job.source().contentType(),job.source().size(),1,1,NOW,job.category()),
                List.of(TextSegment.from("hello")),List.of(Embedding.from(new float[]{1f})));
    }

    private IngestionJob run(IngestionJob job) {
        var store=secure();
        try (var worker=new IngestionJobWorker(store,this::prepared,(j,p,s)->writes.incrementAndGet(),clock)) {
            worker.process(job.tenantId(),job.jobId());
        }
        return store.find(job.tenantId(),job.jobId()).orElseThrow();
    }

    @Test void transferAndLegacyCannotPublish() throws Exception {
        var output=Path.of("target/v9-execution.json");
        Files.deleteIfExists(output);
        var store=secure();
        var job=store.createOrGet(job());
        var legacyStore=new JdbcIngestionJobStore(source,mapper);
        assertThatThrownBy(()->legacyStore.find(job.tenantId(),job.jobId()))
                .isInstanceOf(IngestionAuthorizationException.class);
        directory.department="Sales";
        var denied=run(job);
        assertThat(denied.status()).isEqualTo(IngestionStatus.MANUAL_REVIEW);
        assertThat(denied.execution().errorCode()).isEqualTo("EXECUTION_DENIED");
        assertThat(denied.reservesDocumentVersion()).isTrue();
        directory.department="sales";
        var legacy=run(legacyStore.createOrGet(job()));
        assertThat(legacy.execution().errorCode()).isEqualTo("EXECUTION_REVIEW_REQUIRED");
        var queued=store.createOrGet(job());
        directory.outage=true;
        var failed=run(queued);
        assertThat(failed.execution().errorCode()).isEqualTo("EXECUTION_UNAVAILABLE");
        assertThat(failed.execution().nextRetryAt()).isAfter(NOW);
        int before=writes.get();
        assertThat(before).isZero();
        directory.outage=false;
        var allowed=run(store.createOrGet(job()));
        assertThat(allowed.status()).isEqualTo(IngestionStatus.READY);
        assertThat(writes).hasValue(2);
        var evidence=Map.ofEntries(Map.entry("schema","v9-execution/1"),Map.entry("scope","SYNTHETIC"),
                Map.entry("production","HOLD"),Map.entry("before",job.status()),Map.entry("after",denied.status()),
                Map.entry("error",denied.execution().errorCode()),Map.entry("writes",before),
                Map.entry("allowedWrites",writes.get()),Map.entry("allowedState",allowed.status()),
                Map.entry("legacy",legacy.execution().errorCode()),Map.entry("timeout",failed.execution().errorCode()));
        Files.write(output,mapper.writeValueAsBytes(evidence));
    }

    @Test void newMembershipWithSameDepartmentCannotResume() {
        var job=secure().createOrGet(job());
        directory.membership="8";
        assertThat(run(job).execution().errorCode()).isEqualTo("EXECUTION_DENIED");
        assertThat(writes).hasValue(0);
    }

    @Test void oldWorkerCannotUpdateAfterDirectoryCall() {
        var store=secure();
        var job=store.createOrGet(job());
        directory.during=()->{
            var j=store.find(job.tenantId(),job.jobId()).orElseThrow();
            store.save(j.withExecution(j.execution().lease("other",NOW.plusSeconds(60))),j.revision());
        };
        assertThat(run(job).execution().leaseOwner()).isEqualTo("other");
        assertThat(writes).hasValue(0);
    }

    @Test void relationshipWriteFollowedByTransferNeedsReconciliation() {
        var store=secure();
        var original=job();
        var job=store.createOrGet(IngestionJob.received(original.jobId(),original.idempotencyKey(),original.tenantId(),
                original.userId(),original.scopes(),original.department(),original.traceId(),original.documentId(),
                original.displayName(),original.category(),1,true,original.source(),
                Set.of(IngestionSink.AUTHORIZATION,IngestionSink.REGISTRY),NOW));
        var seen=new ArrayList<IngestionSink>();
        try (var worker=new IngestionJobWorker(store,this::prepared,(j,p,s)->{
            seen.add(s);
            directory.department="engineering";
        },clock)) {
            worker.process(job.tenantId(),job.jobId());
        }
        assertThat(seen).containsExactly(IngestionSink.AUTHORIZATION);
        var current=store.find(job.tenantId(),job.jobId()).orElseThrow();
        assertThat(current.execution().errorCode()).isEqualTo("EXECUTION_RECONCILE");
        assertThat(current.status()).isEqualTo(IngestionStatus.MANUAL_REVIEW);
    }

    @Test void revokeAfterVectorBlocksRegistration() {
        var store=secure();
        var job=store.createOrGet(job());
        var seen=new ArrayList<IngestionSink>();
        try (var worker=new IngestionJobWorker(store,this::prepared,(j,p,s)->{
            seen.add(s);
            directory.department="engineering";
        },clock)) {
            worker.process(job.tenantId(),job.jobId());
        }
        assertThat(seen).containsExactly(IngestionSink.VECTOR);
        var current=store.find(job.tenantId(),job.jobId()).orElseThrow();
        assertThat(current.status()).isEqualTo(IngestionStatus.MANUAL_REVIEW);
        assertThat(current.preparation().bound()).isTrue();
    }
}
