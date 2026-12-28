package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.*;
import com.lrj.platform.migrations.*;
import com.lrj.platform.security.TenantContext;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.ObjectMapper;
import static com.lrj.platform.knowledge.generation.GenerationRoute.Gate.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** SQL 短事务与目录 CAS 间断线，必须能恢复且不能复活原请求。 */
class ManagedWithdrawalV9Test {
    private static final String H="1".repeat(64);
    private final String tenant="admission-"+UUID.randomUUID();
    private final GenerationSpec spec=new GenerationSpec(Map.of("limit","512"),H,H,H,
            new GenerationSpec.Space("local",H,H,H,"q","d",16,true,"cosine"));
    private final GenerationRoute route=new GenerationRoute(tenant,"G0",7,0,0,OPEN,false,spec);
    private final CatalogStore local=spy(new CatalogStore.Memory());
    private final ManagedAdmission admission=new ManagedAdmission(local,tenant);

    @BeforeEach void init() { new ProjectionCatalog(local,tenant).initialize(route,"init",H); }
    @AfterEach void clear() { TenantContext.clear(); }

    private IngestionJob job(String request,String document) {
        return IngestionJob.received(UUID.randomUUID().toString(),request,tenant,"user",Set.of("ingest"),"team","trace",
                document,"notice",null,1,true,new DocumentSourceRef("test",tenant+"/doc","sha256:"+H,"text/plain",1),
                Set.of(IngestionSink.REGISTRY),Instant.now());
    }

    private void as(String user) {
        TenantContext.set(new TenantContext.Tenant(tenant,user,Set.of(AdmissionWithdrawal.SCOPE)));
    }

    private AdmissionWithdrawal proof(IngestionJob job,long until) {
        return new AdmissionWithdrawal(tenant,job.idempotencyKey(),job.documentId(),
                ManagedAdmission.fingerprint(job,route),"operator","reviewer","cancel",until);
    }

    private AdmissionWithdrawal review(ManagedAdmission service,CatalogStore store,IngestionJob job) {
        var proof=proof(job,store.nowMillis()+60000);
        as("reviewer");
        service.review(proof);
        as("operator");
        return proof;
    }

    private LegacyInventory inventory(CatalogStore store,IngestionJobStore jobs) {
        return new LegacyInventory(tenant,store,new InMemoryDocumentRegistry(),jobs,new InMemoryDocumentSourceStore());
    }

    @Test void staleReviewerOrChangedOperationCannotWithdraw() {
        var jobs=new InMemoryIngestionJobStore();
        var orphan=job("orphan","doc");
        admission.reserve(orphan);
        long future=local.nowMillis()+60000;
        var proof=proof(orphan,future);
        assertThrows(IngestionAuthorizationException.class,()->new AdmissionWithdrawal(tenant,"orphan","doc",
                proof.fingerprint(),"same","same","cancel",future));
        as("operator");
        assertThrows(IngestionAuthorizationException.class,()->admission.review(proof));
        assertThrows(IngestionJobConflictException.class,()->admission.withdraw(jobs,proof));
        as("reviewer");
        assertThrows(IngestionAuthorizationException.class,()->admission.review(proof(orphan,1)));
        assertThrows(IllegalStateException.class,()->admission.review(proof(job("orphan","wrong"),future)));
        admission.review(proof);
        assertThrows(IngestionAuthorizationException.class,()->admission.withdraw(jobs,proof));
        assertThrows(IllegalStateException.class,()->admission.review(proof(orphan,future+1)));
        TenantContext.set(new TenantContext.Tenant(tenant,"operator",Set.of("ingest")));
        assertThrows(IngestionAuthorizationException.class,()->admission.withdraw(jobs,proof));
        TenantContext.set(new TenantContext.Tenant("other","operator",Set.of(AdmissionWithdrawal.SCOPE)));
        assertThrows(IngestionAuthorizationException.class,()->admission.withdraw(jobs,proof));
        as("operator");
        assertThrows(IngestionJobConflictException.class,()->admission.withdraw(jobs,proof(orphan,future+1)));
        assertFalse(jobs.withdrawn(tenant,proof.requestDigest(),proof.fingerprint()));
        assertEquals("1",local.read(ManagedAdmission.PENDING));
    }

    @Test void acceptedJobWinsEvenIfSqlResponseWasLost() {
        var jobs=spy(new InMemoryIngestionJobStore());
        var accepted=job("accepted","doc");
        admission.reserve(accepted);
        var proof=review(admission,local,accepted);
        doAnswer(call->{
            call.callRealMethod();
            throw new IllegalStateException("lost SQL response");
        }).doCallRealMethod().when(jobs).createReserved(any(),any(),anyString());
        assertThrows(IllegalStateException.class,()->admission.submit(jobs,accepted,0L));
        assertFalse(admission.withdraw(jobs,proof));
        var replay=admission.submit(jobs,job("accepted","doc"),0L).orElseThrow();
        assertEquals(accepted.jobId(),replay.jobId());
        assertEquals("1",local.read(ManagedAdmission.PENDING));
        assertFalse(jobs.withdrawn(tenant,proof.requestDigest(),proof.fingerprint()));
        assertEquals(0,inventory(local,jobs).inspect().unmatchedReservations());
        assertThrows(IngestionJobConflictException.class,()->jobs.createReserved(accepted,null,"2".repeat(64)));
    }

    @Test void replayAfterLostDirectoryResponseDecrementsOnlyItsOwnCounters() {
        var jobs=new InMemoryIngestionJobStore();
        var orphan=job("orphan","doc");
        admission.reserve(orphan);
        admission.reserve(job("other","keep"));
        var proof=review(admission,local,orphan);
        doAnswer(call->{
            call.callRealMethod();
            throw new IllegalStateException("lost directory response");
        }).doCallRealMethod().when(local).commit(any());
        assertThrows(IllegalStateException.class,()->admission.withdraw(jobs,proof));
        assertTrue(admission.withdraw(jobs,proof));
        assertEquals("1",local.read(ManagedAdmission.PENDING));
        assertEquals("1",local.read("writer:count"));
        assertEquals(1,inventory(local,jobs).inspect().unmatchedReservations());
        assertEquals(2,inventory(local,new InMemoryIngestionJobStore()).inspect().unmatchedReservations());
        assertThrows(IngestionJobConflictException.class,()->admission.withdraw(new InMemoryIngestionJobStore(),proof));
        assertThrows(IngestionJobConflictException.class,()->admission.reserve(orphan));
        admission.reserve(job("replacement","doc"));
        assertEquals("2",local.read(ManagedAdmission.PENDING));
    }

    private JdbcIngestionJobStore database() {
        if (System.getenv("V9_QDRANT_PORT")!=null) return ManagedStoresV9Test.isolatedJobs();
        var db=new DriverManagerDataSource("jdbc:h2:mem:"+tenant+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        SchemaMigrationRunner.migrate(db,SchemaName.KNOWLEDGE_INGESTION);
        return new JdbcIngestionJobStore(db,new ObjectMapper());
    }

    @Test void requestLockSelectsExactlyOneWinner() throws Exception {
        var submitter=database();
        var controller=database();
        try (var pool=Executors.newFixedThreadPool(2)) {
            for (int i=0;i<12;i++) {
                var request=job("concurrent-"+i,"doc-"+i);
                var proof=proof(request,local.nowMillis()+60000);
                var start=new CyclicBarrier(2);
                var submit=pool.submit(()->{
                    start.await(10,TimeUnit.SECONDS);
                    try {
                        return submitter.createReserved(request,null,proof.fingerprint()).isPresent();
                    } catch (IngestionJobConflictException denied) {
                        assertEquals("INDEX_REQUEST_FENCE_CONFLICT",denied.getMessage());
                        return false;
                    }
                });
                var withdraw=pool.submit(()->{
                    start.await(10,TimeUnit.SECONDS);
                    return controller.withdrawIfAbsent(tenant,proof.request(),proof.fingerprint());
                });
                boolean created=submit.get(15,TimeUnit.SECONDS);
                assertNotEquals(created,withdraw.get(15,TimeUnit.SECONDS));
                assertEquals(created,controller.findByIdempotency(tenant,proof.request()).isPresent());
                assertNotEquals(created,submitter.withdrawn(tenant,proof.requestDigest(),proof.fingerprint()));
                assertThrows(IngestionJobConflictException.class,
                        ()->controller.withdrawIfAbsent(tenant,proof.request(),"2".repeat(64)));
                if (created) {
                    var now=Instant.now();
                    var running=IngestionJobStateMachine.beginSink(IngestionJobStateMachine.start(request,now),IngestionSink.REGISTRY,now);
                    submitter.save(IngestionJobStateMachine.sinkSucceeded(running,IngestionSink.REGISTRY,now),request.revision());
                } else {
                    assertThrows(IngestionJobConflictException.class,()->submitter.createReserved(request,null,proof.fingerprint()));
                }
            }
        }
    }

    private Map<String,Object> crashBetweenStores(CatalogStore store) {
        var catalog=new ProjectionCatalog(store,tenant);
        var service=new ManagedAdmission(store,tenant);
        var orphan=job("orphan","doc");
        service.reserve(orphan);
        var jobs=database();
        var before=inventory(store,jobs).inspect();
        assertEquals(1,before.unmatchedReservations());
        assertThrows(IllegalStateException.class,()->catalog.move(route,route.transition(DRAINING),"early",H));
        var proof=review(service,store,orphan);
        doThrow(new IllegalStateException("SQL committed before directory")).doCallRealMethod().when(store).commit(any());
        assertThrows(IllegalStateException.class,()->service.withdraw(jobs,proof));
        var restarted=database();
        boolean closed=restarted.withdrawn(tenant,proof.requestDigest(),proof.fingerprint());
        assertTrue(closed);
        assertThrows(IngestionJobConflictException.class,()->restarted.createReserved(orphan,null,proof.fingerprint()));
        assertThrows(IngestionJobConflictException.class,()->service.submit(restarted,orphan,0L));
        var pending=inventory(store,restarted).status().pending();
        assertEquals(1,pending);
        var recovery=new ManagedAdmission(store,tenant);
        assertTrue(recovery.withdraw(restarted,proof));
        assertTrue(recovery.withdraw(restarted,proof));
        var after=inventory(store,restarted).inspect();
        assertEquals(0,after.inconsistent());
        assertEquals(0,after.unmatchedReservations());
        assertEquals(0,after.status().pending());
        assertEquals(0,after.tasks());
        catalog.move(route,route.transition(DRAINING),"drain",H);
        return Map.of("before",before.unmatchedReservations(),"closed",closed,"pendingAtCrash",pending,
                "pendingAfterRetry",after.status().pending(),"unmatched",after.unmatchedReservations(),
                "writers",Long.parseLong(store.read("writer:count")),"jobs",after.tasks(),
                "gate",catalog.current().gate(),"production","HOLD");
    }

    @Test void sqlTombstonePrecedesDirectoryRelease() { crashBetweenStores(local); }

    @Test @EnabledIfEnvironmentVariable(named="V9_QDRANT_PORT",matches="[0-9]+")
    void mysqlRedisRecovery() throws Exception {
        var connection=new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("V9_REDIS_PORT")));
        connection.afterPropertiesSet();
        try {
            var store=spy(new CatalogStore.Redis(new StringRedisTemplate(connection),tenant+":",tenant));
            new ProjectionCatalog(store,tenant).initialize(route,"init",H);
            var result=crashBetweenStores(store);
            if (Boolean.getBoolean("v9.export.synthetic"))
                new ObjectMapper().writeValue(java.nio.file.Path.of("target","v9-withdrawal.json").toFile(),result);
        } finally { connection.destroy(); }
    }
}
