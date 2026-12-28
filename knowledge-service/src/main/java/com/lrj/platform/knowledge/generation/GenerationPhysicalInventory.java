package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.evidence.EvidenceArchive;
import com.lrj.platform.knowledge.evidence.S3EvidenceObjects;
import com.lrj.platform.security.RequestDeadlineContext;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Common;
import io.qdrant.client.grpc.Points.*;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.RestClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static com.lrj.platform.knowledge.generation.GenerationCleanup.*;
import static io.qdrant.client.ConditionFactory.*;

/** 隔离维护适配器。按受信绑定和完整投影清单逐件回收，不接受路径、查询表达式或通配符。 */
final class GenerationPhysicalInventory implements Inventory {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final int LIMIT=256;
    private static final Duration TIMEOUT=Duration.ofSeconds(10);
    private static final List<String> LABELS=List.of("tenantId","docId","version","index","v9_artifact");
    private final GenerationRoute retired;
    private final GenerationStores.Binding binding;
    private final Map<String,EvidenceArchive.Identity> owned;
    private final QdrantClient vectors;
    private final RestClient es;
    private final S3Client objects;
    private final String bucket;
    private final Predicate<GenerationRoute> release;

    GenerationPhysicalInventory(CatalogStore store,GenerationRoute retired,List<GenerationStores.Binding> bindings,
            List<EvidenceArchive.Identity> identities,QdrantClient vectors,RestClient es,S3Client objects,
            String bucket,Predicate<GenerationRoute> release) {
        this.retired=retired;
        this.vectors=vectors;
        this.es=es;
        this.objects=objects;
        this.bucket=bucket;
        this.release=release;
        var names=new HashMap<String,GenerationStores.Binding>();
        var collections=new HashSet<String>();
        var indices=new HashSet<String>();
        for (var item:bindings) require(names.put(item.generation(),item)==null &&
                collections.add(item.collection()) && indices.add(item.index()));
        var active=new ProjectionCatalog(store,retired.partition()).current();
        binding=names.get(retired.generation());
        require(binding!=null && !active.generation().equals(binding.generation()) && names.containsKey(active.generation())
                && binding.profile().equals(retired.spec().fingerprint())
                && binding.space().equals(retired.spec().space().id())
                && binding.dimension()==retired.spec().space().dimension());
        var records=new TreeMap<String,EvidenceArchive.Identity>();
        for (var id:identities) {
            GenerationSpec.checkDigest(id.artifact());
            require(id.partition().equals(retired.partition()) && id.generation().equals(binding.generation())
                    && id.profile().equals(binding.profile()) && records.put(id.artifact(),id)==null);
        }
        require(!records.isEmpty() && records.size()<=LIMIT);
        owned=Map.copyOf(records);
    }

    private static void require(boolean ok) {
        if (!ok) throw new IllegalStateException("INDEX_GC_OWNERSHIP");
    }

    @Override public boolean released(GenerationRoute route) {
        return retired.equals(route) && release.test(route);
    }

    /** 真实标识、条件版本和删除闭包只存在于本次扫描中，对外清单仅包含不可变摘要。 */
    private void add(Map<Resource,Consumer<Deletion>> items,Kind kind,List<String> key,Consumer<Deletion> delete) {
        var resource=new Resource(kind,retired.partition(),retired.generation(),GenerationSpec.hash(key));
        require(items.putIfAbsent(resource,delete)==null && items.size()<=LIMIT);
    }

    @Override public List<Resource> scan(GenerationRoute route) {
        require(released(route));
        return List.copyOf(collect().keySet());
    }

    @Override public void deleteOwned(Deletion deletion) {
        deletion.check();
        var operation=collect().get(deletion.resource());
        require(operation!=null);
        deletion.check();
        operation.accept(deletion);
    }

    private Map<Resource,Consumer<Deletion>> collect() {
        RequestDeadlineContext.requireActive();
        var items=new LinkedHashMap<Resource,Consumer<Deletion>>();
        try {
            vectors(items);
            keywords(items);
            evidence(items);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("INDEX_GC_INTERRUPTED",e);
        } catch (RuntimeException failure) { throw failure; }
        catch (Exception failure) { throw new IllegalStateException("INDEX_GC_SCAN",failure); }
        return items;
    }

    private void owner(String partition,String document,String version,String index,String artifact) {
        var id=owned.get(artifact);
        require(id!=null && id.partition().equals(partition) && id.document().equals(document)
                && Long.toString(id.version()).equals(version) && index.matches("0|[1-9][0-9]{0,8}"));
    }

    /** 同时限制物理点号、分区、文档、版本、片号和制品。集合内的其他分区不会进入可删集合。 */
    private void vectors(Map<Resource,Consumer<Deletion>> items) throws Exception {
        var payload=WithPayloadSelector.newBuilder().setInclude(PayloadIncludeSelector.newBuilder().addAllFields(LABELS));
        var query=ScrollPoints.newBuilder().setCollectionName(binding.collection()).setLimit(LIMIT+1)
                .setWithPayload(payload).setFilter(Common.Filter.newBuilder().addMust(matchKeyword("tenantId",retired.partition())));
        var rows=vectors.scrollAsync(query.build(),TIMEOUT).get(12,TimeUnit.SECONDS);
        require(!rows.hasNextPageOffset() && rows.getResultCount()<=LIMIT);
        for (var row:rows.getResultList()) {
            var values=LABELS.stream().map(name->row.getPayloadOrThrow(name).getStringValue()).toList();
            owner(values.get(0),values.get(1),values.get(2),values.get(3),values.get(4));
            String point=UUID.fromString(row.getId().getUuid()).toString();
            var guard=Common.Filter.newBuilder().addMust(hasId(row.getId()));
            for (int i=0;i<LABELS.size();i++) guard.addMust(matchKeyword(LABELS.get(i),values.get(i)));
            var command=DeletePoints.newBuilder().setCollectionName(binding.collection()).setWait(true)
                    .setPoints(PointsSelector.newBuilder().setFilter(guard)).build();
            add(items,Kind.VECTOR,List.of(binding.collection(),point,GenerationSpec.hash(values)),deletion->{
                try {
                    deletion.check();
                    require(vectors.deleteAsync(command,TIMEOUT).get(12,TimeUnit.SECONDS).getStatus()==UpdateStatus.Completed);
                } catch (InterruptedException problem) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("INDEX_GC_INTERRUPTED",problem);
                } catch (Exception problem) { throw new IllegalStateException("INDEX_GC_VECTOR",problem); }
            });
        }
    }

    /** ES 按具体索引、文档 ID、序号和主分片任期删除。重建或重写后的同名对象需另行核验。 */
    private void keywords(Map<Resource,Consumer<Deletion>> items) throws IOException {
        var body=JSON.createObjectNode().put("size",LIMIT+1).put("track_total_hits",true).put("seq_no_primary_term",true);
        body.set("_source",JSON.valueToTree(List.of("tenantId","docId","version","index","sourceMetadata.v9_artifact")));
        body.set("query",JSON.valueToTree(Map.of("term",Map.of("tenantId",retired.partition()))));
        var request=new Request("POST","/"+binding.index()+"/_search");
        request.addParameter("allow_partial_search_results","false");
        request.setJsonEntity(JSON.writeValueAsString(body));
        var result=perform(request);
        var hits=result.path("hits").path("hits");
        var shards=result.path("_shards");
        require(result.path("timed_out").isBoolean() && !result.path("timed_out").asBoolean()
                && shards.path("failed").asInt(-1)==0 && shards.path("successful").asInt(-1)>0
                && shards.path("successful").equals(shards.path("total")) && hits.isArray() && hits.size()<=LIMIT
                && "eq".equals(result.path("hits").path("total").path("relation").asString(""))
                && hits.size()==result.path("hits").path("total").path("value").asInt(-1));
        for (var hit:hits) {
            var doc=hit.path("_source");
            String tenant=doc.path("tenantId").asString(""), document=doc.path("docId").asString("");
            String version=doc.path("version").asString(""), index=doc.path("index").asString("");
            String artifact=doc.path("sourceMetadata").path("v9_artifact").asString("");
            owner(tenant,document,version,index,artifact);
            String id=hit.path("_id").asString("");
            long seq=hit.path("_seq_no").asLong(-1), term=hit.path("_primary_term").asLong(-1);
            require(hit.path("_seq_no").isIntegralNumber() && hit.path("_primary_term").isIntegralNumber()
                    && binding.index().equals(hit.path("_index").asString("")) && seq>=0 && term>0
                    && id.equals(tenant+"/"+document+"/v"+version+"/"+index));
            add(items,Kind.KEYWORD,List.of(binding.index(),id,artifact,Long.toString(seq),Long.toString(term)),deletion->{
                var action=Map.of("delete",Map.of("_id",id,"if_seq_no",seq,"if_primary_term",term));
                var remove=new Request("POST","/"+binding.index()+"/_bulk");
                remove.addParameter("refresh","wait_for");
                remove.setEntity(new StringEntity(JSON.writeValueAsString(action)+"\n",
                        ContentType.create("application/x-ndjson",java.nio.charset.StandardCharsets.UTF_8)));
                try {
                    deletion.check();
                    var outcome=perform(remove);
                    var entry=outcome.path("items").path(0).path("delete");
                    require(!outcome.path("errors").asBoolean(true) && outcome.path("items").size()==1
                            && "deleted".equals(entry.path("result").asString("")) && entry.path("status").asInt()==200
                            && entry.path("_shards").path("failed").asInt(-1)==0
                            && binding.index().equals(entry.path("_index").asString("")) && id.equals(entry.path("_id").asString("")));
                } catch (IOException e) { throw new UncheckedIOException(e); }
            });
        }
    }

    private JsonNode perform(Request request) throws IOException {
        try (var body=es.performRequest(request).getEntity().getContent()) { return JSON.readTree(body); }
    }

    /** 仅处理有版本保护的独占证据。共享原件与准备快照不在此地址空间，歧义版本停止整个回收。 */
    private void evidence(Map<Resource,Consumer<Deletion>> items) {
        require(objects.getBucketVersioning(b->b.bucket(bucket)).status()==BucketVersioningStatus.ENABLED);
        for (var identity:owned.values()) {
            RequestDeadlineContext.requireActive();
            String prefix=S3EvidenceObjects.prefix(identity);
            var result=objects.listObjectVersions(b->b.bucket(bucket).prefix(prefix).maxKeys(LIMIT+1));
            require(Boolean.FALSE.equals(result.isTruncated()) && result.deleteMarkers().isEmpty());
            for (var version:result.versions()) {
                String name=version.key(), id=version.versionId();
                require(name.startsWith(prefix) && Boolean.TRUE.equals(version.isLatest()) && id!=null
                        && !id.isBlank() && !"null".equals(id));
                var ref=new EvidenceArchive.Ref(name.substring(prefix.length()),Math.toIntExact(version.size()));
                add(items,Kind.EVIDENCE,List.of(bucket,name,id,version.eTag()),deletion->{
                    try { S3EvidenceObjects.reader(objects,bucket).get(identity.scope(),ref); }
                    catch (IOException e) { throw new UncheckedIOException(e); }
                    deletion.check();
                    objects.deleteObject(b->b.bucket(bucket).key(name).versionId(id));
                });
            }
        }
    }
}
