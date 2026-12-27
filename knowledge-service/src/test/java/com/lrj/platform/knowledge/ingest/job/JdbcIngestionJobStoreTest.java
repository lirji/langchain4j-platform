package com.lrj.platform.knowledge.ingest.job;

import tools.jackson.databind.ObjectMapper;
import com.lrj.platform.migrations.SchemaMigrationRunner;
import com.lrj.platform.migrations.SchemaName;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcIngestionJobStoreTest {

    private static final Instant NOW = Instant.parse("2026-07-30T00:00:00Z");
    private JdbcIngestionJobStore store;

    @BeforeEach
    void setUp() {
        String url = System.getenv("MP_INGEST_TEST_DB_URL");
        if (url != null && !url.contains("/lc4j_mp_it_")) throw new IllegalArgumentException("isolated test schema required");
        var dataSource = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                url == null ? "jdbc:h2:mem:ingest-" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1" : url,
                url == null ? "sa" : System.getenv("MP_TEST_DB_USER"),
                url == null ? "" : System.getenv("MP_TEST_DB_PASSWORD"));
        SchemaMigrationRunner.migrate(dataSource, SchemaName.KNOWLEDGE_INGESTION);
        if (url != null) new org.springframework.jdbc.core.JdbcTemplate(dataSource).update("DELETE FROM KNOWLEDGE_INGESTION_JOB");
        store = new JdbcIngestionJobStore(dataSource, new ObjectMapper());
    }

    @Test
    void versionLookupIsTenantScopedAndTracksStateChanges() {
        var first = store.createOrGet(job("job-1", "acme", "key"));
        var doc = first.documentId();
        assertThat(store.findByDocumentVersion("other", doc, 1)).isEmpty();
        assertThat(store.findByDocumentVersion("acme", "other", 1)).isEmpty();
        assertThat(store.findByDocumentVersion("acme", doc, 2)).isEmpty();
        assertThat(store.findByDocumentVersion("acme", doc, 1).orElseThrow().reservesDocumentVersion()).isTrue();
        var review = IngestionJobStateMachine.manualReview(first, NOW);
        store.save(review, first.revision());
        assertThat(store.findByDocumentVersion("acme", doc, 1).orElseThrow().reservesDocumentVersion()).isFalse();
    }

    @Test
    void persistsIdempotentlyAndIsolatesTenant() {
        IngestionJob first = store.createOrGet(job("job-1", "acme", "same"));
        IngestionJob duplicate = store.createOrGet(job("job-2", "acme", "same"));
        store.createOrGet(job("job-3", "globex", "same"));

        assertThat(duplicate.jobId()).isEqualTo(first.jobId());
        assertThat(store.find("globex", "job-1")).isEmpty();
        assertThat(store.find("globex", "job-3")).isPresent();
        IngestionJob persisted = store.find("acme", "job-1").orElseThrow();
        assertThat(persisted.scopes()).containsExactly("ingest");
        assertThat(persisted.department()).isEqualTo("dept-1");
        assertThat(persisted.traceId()).isEqualTo("trace-job-1");
    }

    @Test
    void conditionalUpdateRejectsStaleWorker() {
        IngestionJob created = store.createOrGet(job("job-1", "acme", "key"));
        IngestionJob started = store.save(
                IngestionJobStateMachine.start(created, NOW.plusSeconds(1)), 0);

        assertThat(started.revision()).isEqualTo(1);
        assertThatThrownBy(() -> store.save(
                IngestionJobStateMachine.start(created, NOW.plusSeconds(2)), 0))
                .isInstanceOf(IngestionJobConflictException.class);
        assertThat(store.find("acme", "job-1").orElseThrow().status())
                .isEqualTo(IngestionStatus.PROCESSING);
    }

    @Test
    void listsOnlyRecoverableJobs() {
        IngestionJob ready = ready(job("ready", "acme", "ready-key"));
        assertThat(ready.reservesDocumentVersion()).isFalse();
        IngestionJob processing = IngestionJobStateMachine.start(
                job("partial", "acme", "partial-key"), NOW);
        IngestionJob partial = IngestionJobStateMachine.sinkFailed(
                IngestionJobStateMachine.beginSink(processing, IngestionSink.VECTOR, NOW),
                IngestionSink.VECTOR, "timeout", NOW);
        store.createOrGet(ready);
        store.createOrGet(partial);

        assertThat(store.findRecoverable(NOW.plusSeconds(1), 10))
                .extracting(IngestionJob::jobId)
                .containsExactly("partial");
    }

    @Test
    void recoveryMetadataSurvivesReloadAndFiltersUnexpiredLeases() {
        var original = store.createOrGet(job("lease", "acme", "lease"));
        var leased = IngestionJobStateMachine.start(original, NOW).withExecution(
                new IngestionExecution(2, null, "DEPENDENCY_FAILURE", "VECTOR", "owner", NOW.plusSeconds(60)));
        var saved = store.save(leased, original.revision());
        assertThat(store.find("acme", "lease").orElseThrow().execution()).isEqualTo(saved.execution());
        assertThat(store.findRunnable(10)).isEmpty();
        assertThat(store.findRecoverable(NOW.plusSeconds(100), NOW.plusSeconds(59), 10)).isEmpty();
        assertThat(store.findRecoverable(NOW.plusSeconds(100), NOW.plusSeconds(60), 10)).hasSize(1);
        assertThat(store.countsByStatus()).containsEntry(IngestionStatus.PROCESSING, 1L);
        assertThat(store.oldestPending()).contains(NOW);
    }

    private IngestionJob ready(IngestionJob job) {
        IngestionJob current = IngestionJobStateMachine.start(job, NOW);
        current = succeed(current, IngestionSink.VECTOR);
        current = succeed(current, IngestionSink.ELASTICSEARCH);
        return succeed(current, IngestionSink.REGISTRY);
    }

    private IngestionJob succeed(IngestionJob job, IngestionSink sink) {
        return IngestionJobStateMachine.sinkSucceeded(
                IngestionJobStateMachine.beginSink(job, sink, NOW), sink, NOW);
    }

    private IngestionJob job(String id, String tenant, String idempotencyKey) {
        return IngestionJob.received(
                id, idempotencyKey, tenant, "user",
                Set.of("ingest"), "dept-1", "trace-" + id,
                "doc-" + id, id + ".txt", "manual", 1, true,
                new DocumentSourceRef(
                        "knowledge", tenant + "/" + id, "sha256:abc", "text/plain", 12),
                Set.of(IngestionSink.VECTOR, IngestionSink.ELASTICSEARCH,
                        IngestionSink.REGISTRY),
                NOW);
    }
}
