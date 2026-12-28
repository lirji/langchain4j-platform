package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.authz.*;
import com.lrj.platform.knowledge.evidence.*;
import com.lrj.platform.knowledge.graph.JdbcGraphStore;
import com.lrj.platform.knowledge.graph.mapper.*;
import com.lrj.platform.knowledge.ingest.job.*;
import com.lrj.platform.knowledge.lifecycle.*;
import com.lrj.platform.migrations.*;
import com.lrj.platform.persistence.PlusMapperFactory;
import com.lrj.platform.security.TenantContext;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.AdditionalAnswers;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import software.amazon.awssdk.auth.credentials.*;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.ObjectMapper;
import static com.lrj.platform.knowledge.generation.ProjectionCatalog.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 两跳可达性来自真实证据，授权撤回、未登记边和版本替换均不能继续扩展。 */
class GenerationGraphV9Test {
    @TempDir Path root;
    private final String tenant="graph-a", h="7".repeat(64);
    private final DocumentParsingProperties limits=new DocumentParsingProperties();
    private final DocumentSplitterFactory splitter=new DocumentSplitterFactory("recursive","chars",120,2,0,null,
            "recursive",120,0,1,95,120,0,null);
    private final InMemoryDocumentRegistry docs=new InMemoryDocumentRegistry();
    private final List<GenerationGraph.Chunk> scope=List.of(new GenerationGraph.Chunk("a",0),
            new GenerationGraph.Chunk("b",0),new GenerationGraph.Chunk("c",0));
    private final Set<String> seed=Set.of("设备");
    private final TenantContext.Tenant previous=TenantContext.captureRaw();

    private void owner() {
        TenantContext.set(new TenantContext.Tenant(tenant,"owner",Set.of("ingest","v9.graph.project")));
    }
    private void reader() {
        TenantContext.set(new TenantContext.Tenant(tenant,"reader",Set.of("chat","v9.graph.read")));
    }
    @AfterEach void cleanup() { TenantContext.set(previous); }

    @Test void h2() throws Exception {
        var db=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1","sa","");
        var blobs=new HashMap<String,byte[]>();
        var receipts=new EvidenceReceipts() {
            final Map<String,Snapshot> saved=new HashMap<>();
            public String issue(String owner,Snapshot snapshot) {
                String id=GenerationSpec.hash(List.of(UUID.randomUUID().toString()));
                saved.put(owner+id,snapshot);
                return id;
            }
            public Snapshot lookup(String owner,String id) { return saved.get(owner+id); }
        };
        var auth=new NoopKnowledgeAuthz() {
            final Set<String> hidden=new HashSet<>();
            @Override public AuthzMode mode() { return AuthzMode.ENFORCE; }
            @Override public void revokeDocumentViewer(String tenant,String doc,String user) { hidden.add(doc); }
            @Override public void grantDocumentViewer(String tenant,String doc,String user) { hidden.remove(doc); }
            @Override public boolean checkDocument(String tenant,String user,String doc,String permission) { return !hidden.contains(doc); }
        };
        exercise(db,new CatalogStore.Memory(),auth,(s,r,b)->blobs.put(s+r.hash(),b),(s,r)->blobs.get(s+r.hash()),receipts,false);
    }

    @Test @EnabledIfEnvironmentVariable(named="V9_GRAPH_TEST_DB_URL",matches=".+")
    void mysqlEvidence() throws Exception {
        String url=System.getenv("V9_GRAPH_TEST_DB_URL");
        assertTrue(url.startsWith("jdbc:mysql://127.0.0.1:") && url.contains("/lc4j_mp_it_") && url.contains("_graph?"));
        assertTrue(System.getenv("V9_AUTH_URL").matches("http://127[.]0[.]0[.]1:[0-9]+"));
        var db=new DriverManagerDataSource(url,System.getenv("MP_TEST_DB_USER"),System.getenv("MP_TEST_DB_PASSWORD"));
        var conn=new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("V9_REDIS_PORT")));
        conn.afterPropertiesSet();
        conn.start();
        var redis=new StringRedisTemplate(conn);
        String bucket="graph-"+UUID.randomUUID(), prefix=bucket+":";
        var creds=AwsBasicCredentials.create(System.getenv("V9_MINIO_USER"),System.getenv("V9_MINIO_PASSWORD"));
        try (var s3=S3Client.builder().forcePathStyle(true).region(Region.US_EAST_1)
                .endpointOverride(URI.create("http://127.0.0.1:"+System.getenv("V9_MINIO_PORT")))
                .credentialsProvider(StaticCredentialsProvider.create(creds)).build()) {
            s3.createBucket(b->b.bucket(bucket));
            var auth=new RealKnowledgeAuthz(new com.lrj.authz.sdk.RemoteAuthzEngine(
                    System.getenv("V9_AUTH_URL"),System.getenv("AUTHZ_SERVER_TOKEN")));
            exercise(db,new CatalogStore.Redis(redis,prefix,tenant),auth,S3EvidenceObjects.writer(s3,bucket),
                    S3EvidenceObjects.reader(s3,bucket),new EvidenceReceipts.Redis(redis,prefix),true);
        } finally { conn.destroy(); }
    }

    private void exercise(DriverManagerDataSource db,CatalogStore store,KnowledgeAuthz auth,EvidenceArchive.Writer writer,
                          EvidenceArchive.Reader reader,EvidenceReceipts receipts,boolean physical) throws Exception {
        SchemaMigrationRunner.migrate(db,SchemaName.KNOWLEDGE_GRAPH);
        var mapper=PlusMapperFactory.create(db,GraphStoreMapper.class);
        var graph=new GenerationGraph(store,tenant,mapper,auth,docs,reader,receipts);
        limits.setTempRoot(root);
        var spec=GenerationSpec.from(splitter,limits,new GenerationSpec.Artifacts(h,h,h,h,h,h,h,
                new GenerationSpec.Space("fixture",h,h,h,"q","d",16,true,"cosine")));
        var catalog=new ProjectionCatalog(store,tenant);
        catalog.initialize(new GenerationRoute(tenant,"G0",4,0,0,GenerationRoute.Gate.OPEN,false,spec),"init",h);
        var input=List.of("设备|归属|采购部","采购部|位于|一号楼","一号楼|位于|园区");
        try (var preview=new ChunkingPreview(limits)) {
            owner();
            for (int i=0;i<scope.size();i++) {
                var chunk=scope.get(i);
                publish(store,catalog,preview,writer,chunk.document(),1,input.get(i));
                auth.onDocumentCreated(tenant,chunk.document(),"owner","sales");
                auth.grantDocumentViewer(tenant,chunk.document(),"reader");
                graph.project(chunk);
                graph.project(chunk);
            }
            // 旧图入口无法枚举或读取代次专用的边。
            assertEquals(0,new JdbcGraphStore(db).size());
            reader();
            var one=graph.query(scope,seed,1);
            assertEquals(1,one.groups().size());
            var two=graph.query(scope,seed,2);
            assertEquals(input.subList(0,2),two.groups().stream().map(g->g.entries().getFirst().text()).toList());
            var three=graph.query(scope,seed,3);
            assertEquals(3,three.groups().size());
            assertEquals(1,graph.query(List.of(scope.getFirst(),scope.getLast()),seed,3).groups().size());
            assertThrows(IllegalStateException.class,()->graph.query(scope,seed,4));
            assertThrows(GenerationStores.Denied.class,()->graph.project(scope.getFirst()));
            TenantContext.set(new TenantContext.Tenant("other","reader",Set.of("chat","v9.graph.read")));
            assertThrows(GenerationStores.Denied.class,()->graph.query(scope,seed,2));
            reader();
            // 真实检查在加载前、第一跳、第二跳分别运行，第二跳开始前撤销桥接来源。
            var checks=new AtomicInteger();
            var intercepted=mock(KnowledgeAuthz.class,AdditionalAnswers.delegatesTo(auth));
            doAnswer(call->{
                if (checks.incrementAndGet()==3) auth.revokeDocumentViewer(tenant,"b","reader");
                return auth.checkDocument(tenant,"reader","b","view");
            }).when(intercepted).checkDocument(tenant,"reader","b","view");
            var racing=new GenerationGraph(store,tenant,mapper,intercepted,docs,reader,receipts);
            assertThrows(GenerationStores.Denied.class,()->racing.query(scope,seed,3));
            assertEquals(3,checks.get());
            var verifier=new VerifiedEvidenceQuery(catalog,auth,reader,receipts);
            assertThrows(SecurityException.class,()->verifier.verify(two.proof(),()->{}));
            auth.grantDocumentViewer(tenant,"b","reader");
            var missing=mock(GraphStoreMapper.class,AdditionalAnswers.delegatesTo(mapper));
            doReturn(List.of()).when(missing).generationEdges(anyString(),anyString(),anyString(),anyList(),anyInt());
            assertThrows(IllegalStateException.class,()->new GenerationGraph(store,tenant,missing,auth,docs,reader,receipts)
                    .query(scope,seed,2));
            owner();
            publish(store,catalog,preview,writer,"a",2,"设备|归属|财务部");
            reader();
            assertThrows(IllegalStateException.class,()->graph.query(scope,seed,3));
            assertThrows(SecurityException.class,()->verifier.verify(two.proof(),()->{}));
            owner();
            graph.project(scope.getFirst());
            reader();
            var updated=graph.query(scope,seed,3);
            assertEquals(1,updated.groups().size());
            assertEquals(2,updated.groups().getFirst().version());
            assertEquals("设备|归属|财务部",updated.groups().getFirst().entries().getFirst().text());
            if (physical && Boolean.getBoolean("v9.export.synthetic"))
                new ObjectMapper().writeValue(Path.of("target","v9-graph.json").toFile(),
                        Map.of("hops",List.of(one.groups().size(),two.groups().size(),three.groups().size()),
                                "authorityChecks",checks.get(),"after",updated.groups().size(),
                                "version",updated.groups().getFirst().version(),"production","HOLD"));
        }
    }

    private void publish(CatalogStore store,ProjectionCatalog catalog,ChunkingPreview preview,EvidenceArchive.Writer writer,
                         String id,int version,String text) throws Exception {
        var bytes=text.getBytes(StandardCharsets.UTF_8);
        var plan=splitter.plan(preview.inspect(new ByteArrayInputStream(bytes),"fact.txt"),Map.of(),
                new IngestionModelWork(new IngestionResourceProperties(),()->{}));
        var active=catalog.current();
        var old=version==1 ? null : new ChangeReplay(store).current(id);
        String revision=GenerationSpec.hash(List.of(id,text));
        var doc=new Document(id,version,revision,active.sequence()+1,false);
        var projection=new Projection(tenant,active.generation(),active.spec().fingerprint(),id,version,revision,
                GenerationSpec.hash(List.of(revision,active.generation())),1,1);
        var root=EvidenceArchive.write(projection.identity(),plan,writer,()->{});
        catalog.publish(active,old,doc,projection.bind(root),"publish"+id+version,h);
        docs.put(new DocumentInfo(id,tenant,"fact.txt","text/plain",bytes.length,1,version,Instant.now(),null));
    }
}
