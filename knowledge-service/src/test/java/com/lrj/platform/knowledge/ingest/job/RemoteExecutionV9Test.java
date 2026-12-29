package com.lrj.platform.knowledge.ingest.job;

import com.lrj.platform.knowledge.authz.NoopKnowledgeAuthz;
import com.lrj.platform.knowledge.lifecycle.DocumentInfo;
import com.lrj.platform.knowledge.lifecycle.InMemoryDocumentRegistry;
import com.lrj.platform.migrations.SchemaMigrationRunner;
import com.lrj.platform.migrations.SchemaName;
import com.lrj.platform.security.InternalToken;
import com.lrj.platform.security.TenantContext;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

/** HTTP 与 JDBC 真实执行，源对象和外写目标为隔离观察器。 */
class RemoteExecutionV9Test {
    private final ObjectMapper json=new ObjectMapper();
    private final Clock clock=Clock.systemUTC();
    private final String file=System.getenv("V9_AUTH_READY");
    private volatile boolean revoked;

    private PreparedIngestionDocument prepare(IngestionJob job) {
        return new PreparedIngestionDocument(new DocumentInfo(job.documentId(),job.tenantId(),job.displayName(),
                job.source().contentType(),job.source().size(),1,1,Instant.now(),job.category()),
                List.of(TextSegment.from("hello")),List.of(Embedding.from(new float[]{1f})));
    }

    private final InMemoryDocumentRegistry registry = new InMemoryDocumentRegistry();

    /** 仅隔离测试驱动可开启逐步写入屏障，必须收到对应物理目标的回执才可继续。 */
    private void observe(IngestionJob job, PreparedIngestionDocument prepared, IngestionSink sink) throws Exception {
        if (file != null && "true".equals(System.getenv("V9_PHYSICAL_FIXTURE"))) {
            assertThat(job.documentId()).isIn("manual", "transferred");
            String name = job.documentId() + "-" + sink.name();
            var signal = Path.of(file).resolveSibling(name);
            Files.createFile(signal);
            var ack = signal.resolveSibling(name + ".ack");
            for (int i = 0; i < 400 && !Files.exists(ack); i++) Thread.sleep(50);
            assertThat(ack).exists();
        }
        if (sink == IngestionSink.REGISTRY) assertThat(registry.commitVersion(prepared.info())).isTrue();
    }

    private void transfer() throws Exception {
        revoked=true;
        if (file==null) return;
        Path ready=Path.of(file);
        Files.createFile(ready.resolveSibling("transfer"));
        for (int i=0;i<200;i++) {
            if (Files.exists(ready.resolveSibling("transferred"))) return;
            Thread.sleep(50);
        }
        fail("authority fixture timeout");
    }

    private IngestionJob submit(IngestionSubmissionService api,String doc) throws Exception {
        var request=new IngestionSubmissionService.SubmitRequest("key-"+doc,"unit","alice",Set.of("ingest"),
                "sales","trace",doc,"source.txt","manual",1,"text/plain");
        var content=doc.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        TenantContext.Tenant actor;
        if (file==null) {
            actor=new TenantContext.Tenant("unit","alice",Set.of("ingest"),"sales",new TenantContext.KnowledgeIntent(
                    "UPLOAD",RequestFence.digest("unit","key-"+doc),"intent",System.currentTimeMillis()+60000));
        } else {
            var tokens=json.readTree(Files.readString(Path.of(file).resolveSibling("intents.json")));
            actor=new InternalToken(tokens.get("key").asString(),Duration.ofMinutes(5)).verify(tokens.get(doc).asString());
            assertThat(actor).isNotNull();
        }
        try {
            assertThatThrownBy(()->api.submitStream(request,new ByteArrayInputStream(content),content.length))
                    .isInstanceOf(IngestionAuthorizationException.class);
            TenantContext.set(actor);
            var job=api.submitStream(request,new ByteArrayInputStream(content),content.length);
            assertThat(api.submitStream(request,new ByteArrayInputStream(content),content.length).jobId()).isEqualTo(job.jobId());
            return job;
        } finally {TenantContext.clear();}
    }

    @Test void transferAfterWrite() throws Exception {
        runTransfer(file != null && "true".equals(System.getenv("V9_AFTER_RELATION")));
    }

    @Test void localTransferAfterRelation() throws Exception {
        if (file == null) runTransfer(true);
    }

    private void runTransfer(boolean afterRelation) throws Exception {
        var source=new DriverManagerDataSource("jdbc:h2:mem:remote-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        SchemaMigrationRunner.migrate(source,SchemaName.KNOWLEDGE_INGESTION);
        var fake=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        fake.createContext("/internal/governance/v1/knowledge/",exchange->{
            var body=json.readTree(exchange.getRequestBody());
            Object result;
            if (revoked) {exchange.sendResponseHeaders(403,-1);exchange.close();return;}
            if (exchange.getRequestURI().getPath().endsWith("verify-intent")) result=Map.of("verified",true);
            else if (exchange.getRequestURI().getPath().endsWith("bindings"))
                result=new IngestionExecutionAuthority.Binding(body.get("fingerprint").asString(),"ref","USER","1",
                        System.currentTimeMillis()+60000,"issued");
            else {
                var data=json.createObjectNode().put("kind","USER").put("membership","1").put("tenant","unit")
                        .put("subject","alice").put("department","sales").put("allowed",true)
                        .put("policyRevision","1").put("decisionId","checked").put("checkedAt",Instant.now().toString())
                        .put("validUntil",Instant.now().plusSeconds(5).toString());
                data.putArray("scopes").add("ingest");
                for (String name:List.of("stage","requestId","leaseDigest","reference","fingerprint"))
                    data.set(name,body.get(name));
                result=data;
            }
            byte[] bytes=json.writeValueAsBytes(result);
            exchange.sendResponseHeaders(200,bytes.length);
            try(var out=exchange.getResponseBody()){out.write(bytes);}
        });
        fake.start();
        String origin="http://127.0.0.1:"+fake.getAddress().getPort();
        String apiKey=UUID.randomUUID().toString(), workerKey=UUID.randomUUID().toString();
        if(file!=null) {
            var data=json.readTree(Files.readString(Path.of(file)));
            origin=data.get("baseUrl").asString();
            assertThat(origin).matches("http://127[.]0[.]0[.]1:[0-9]+");
            apiKey=data.get("api").asString();
            workerKey=data.get("worker").asString();
        }
        try (var api=new RemoteExecutionAuthority(origin,apiKey); var worker=new RemoteExecutionAuthority(origin,workerKey)) {
            var jobs=new JdbcIngestionJobStore(source,json,5,api,clock);
            var execution=new JdbcIngestionJobStore(source,json,5,worker,clock);
            var submissions=new IngestionSubmissionService(new InMemoryDocumentSourceStore(),jobs,
                    registry,new NoopKnowledgeAuthz(),clock,
                    Set.of(IngestionSink.VECTOR,IngestionSink.AUTHORIZATION,IngestionSink.REGISTRY));
            var control=submit(submissions,"manual");
            var denied=submit(submissions,"transferred");
            var good=new ArrayList<String>();
            var blocked=new ArrayList<String>();
            var snapshot = new java.util.concurrent.atomic.AtomicReference<IngestionJob>();
            try (var first=new IngestionJobWorker(execution,this::prepare,(j,p,s)->{
                observe(j,p,s);
                if ("manual".equals(j.documentId())) {good.add(s.name());return;}
                blocked.add(s.name());
                if (afterRelation && s == IngestionSink.VECTOR) return;
                snapshot.set(j);
                // 关系已写时让当前 worker 自己发现撤权，禁止把已生效的关系当成未写。
                if (afterRelation) {
                    transfer();
                    return;
                }
                // 停在外写后、提交阶段前，使原领取的修订失效。
                transfer();
                var current=jobs.find("unit",j.jobId()).orElseThrow();
                jobs.save(current.withExecution(current.execution().lease("abandoned",Instant.now().minusSeconds(1))),current.revision());
            },clock)) {
                first.process("unit",control.jobId());
                first.process("unit",denied.jobId());
            }
            var ready=jobs.find("unit",control.jobId()).orElseThrow();
            assertThat(ready.status()).isEqualTo(IngestionStatus.READY);
            assertThat(good).containsExactly("VECTOR","AUTHORIZATION","REGISTRY");
            var lost=jobs.find("unit",denied.jobId()).orElseThrow();
            if (afterRelation) {
                assertThat(blocked).containsExactly("VECTOR", "AUTHORIZATION");
                assertThat(lost.status()).isEqualTo(IngestionStatus.MANUAL_REVIEW);
                assertThat(lost.execution().errorCode()).isEqualTo("EXECUTION_RECONCILE");
                assertThat(lost.preparation().bound()).isTrue();
                assertThat(lost.preparation()).isEqualTo(snapshot.get().preparation());
                assertThat(registry.get("unit","manual")).isPresent();
                assertThat(registry.get("unit","transferred")).isEmpty();
                assertThatThrownBy(() -> submissions.retry("unit","alice",Set.of("ingest"),denied.jobId()))
                        .isInstanceOf(IngestionJobConflictException.class).hasMessage("EXECUTION_RECONCILE");
                assertThat(jobs.find("unit",denied.jobId()).orElseThrow().revision()).isEqualTo(lost.revision());
                if (file != null) Files.writeString(Path.of(file).resolveSibling("result.json"),json.writeValueAsString(Map.of(
                        "schema","v9-remote-execution/1","scope","ISOLATED","production","HOLD",
                        "control",ready.status(),"controlWrites",good,"transfer",lost.status(),"transferWrites",blocked,
                        "error",lost.execution().errorCode(),"retryBlocked",true,"snapshotPreserved",true
                )),StandardOpenOption.CREATE_NEW);
                return;
            }
            assertThat(lost.execution().leaseOwner()).isEqualTo("abandoned");
            assertThat(lost.preparation().bound()).isTrue();
            // 让恢复器通过实际过期租约查询和版本条件写重新开放领取。
            assertThat(new IngestionReconciler(execution,clock,java.time.Duration.ofMinutes(5),10).reconcile()).isOne();
            boolean reclaimed;
            try (var second=new IngestionJobWorker(execution,this::prepare,(j,p,s)->{observe(j,p,s);blocked.add(s.name());},clock)) {
                reclaimed=second.process("unit",denied.jobId());
            }
            var result=jobs.find("unit",denied.jobId()).orElseThrow();
            assertThat(registry.get("unit","manual")).isPresent();
            assertThat(registry.get("unit","transferred")).isEmpty();
            assertThat(reclaimed).isTrue();
            assertThat(blocked).containsExactly("VECTOR");
            assertThat(result.status()).isEqualTo(IngestionStatus.MANUAL_REVIEW);
            assertThat(result.execution().errorCode()).isEqualTo("EXECUTION_DENIED");
            assertThat(result.preparation()).isEqualTo(lost.preparation());
            if(file!=null) Files.writeString(Path.of(file).resolveSibling("result.json"),json.writeValueAsString(Map.of(
                    "schema","v9-remote-execution/1","scope","ISOLATED","production","HOLD",
                    "control",ready.status(),"controlWrites",good,"transfer",result.status(),"transferWrites",blocked,
                    "error",result.execution().errorCode(),"reclaimed",reclaimed,"snapshotPreserved",result.preparation().equals(lost.preparation())
            )),StandardOpenOption.CREATE_NEW);
        } finally {fake.stop(0);}
    }
}
