package com.lrj.platform.knowledge.es;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.apache.http.Header;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.message.BasicHeader;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.ResponseException;
import org.elasticsearch.client.RestClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * ES 网关真实现（阶段3，es-hybrid-rerank）。刻意用低层 {@link RestClient} + 手工 JSON（非强类型 client），
 * API 面小、稳定，便于在无真实 ES 环境下可靠编译；行为验证走 fake 单测 + 可选真实 ES smoke。
 */
public class ElasticsearchEsGateway implements EsGateway, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ElasticsearchEsGateway.class);

    private final RestClient client;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String index;
    private final String analyzer;

    public ElasticsearchEsGateway(EsRagProperties props) {
        this.index = props.getIndexName();
        this.analyzer = props.getAnalyzer();
        this.client = buildClient(props);
    }

    private static RestClient buildClient(EsRagProperties props) {
        HttpHost[] hosts = parseHosts(props.getUris());
        var builder = RestClient.builder(hosts);
        boolean hasApiKey = props.getApiKey() != null && !props.getApiKey().isBlank();
        if (hasApiKey) {
            builder.setDefaultHeaders(new Header[]{new BasicHeader("Authorization", "ApiKey " + props.getApiKey())});
        } else if (props.getUsername() != null && !props.getUsername().isBlank()) {
            CredentialsProvider cp = new BasicCredentialsProvider();
            cp.setCredentials(AuthScope.ANY, new UsernamePasswordCredentials(props.getUsername(), props.getPassword()));
            builder.setHttpClientConfigCallback(hc -> hc.setDefaultCredentialsProvider(cp));
        }
        builder.setRequestConfigCallback(rc -> rc
                .setConnectTimeout(props.getConnectTimeoutMs())
                .setSocketTimeout(props.getSocketTimeoutMs()));
        return builder.build();
    }

    private static HttpHost[] parseHosts(String uris) {
        List<HttpHost> hosts = new ArrayList<>();
        for (String raw : uris.split(",")) {
            String u = raw.trim();
            if (u.isEmpty()) {
                continue;
            }
            URI uri = URI.create(u);
            String scheme = uri.getScheme() == null ? "http" : uri.getScheme();
            int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(scheme) ? 443 : 9200);
            hosts.add(new HttpHost(uri.getHost() == null ? "localhost" : uri.getHost(), port, scheme));
        }
        if (hosts.isEmpty()) {
            hosts.add(new HttpHost("localhost", 9200, "http"));
        }
        return hosts.toArray(new HttpHost[0]);
    }

    /** JSON 解析异常在 Jackson 3 中不再继承 IOException，维持既有网关错误契约。 */
    private static UncheckedIOException transportFailure(Exception failure) {
        return new UncheckedIOException(failure instanceof IOException io
                ? io : new IOException("ES JSON processing failed", failure));
    }

    @Override
    public void ensureIndex() {
        try {
            Response resp = client.performRequest(new Request("HEAD", "/" + index));
            if (resp.getStatusLine().getStatusCode() == 200) {
                ensureProvenanceMapping();
                return;
            }
        } catch (ResponseException e) {
            if (e.getResponse().getStatusLine().getStatusCode() != 404) {
                throw new UncheckedIOException(new IOException("ES index HEAD failed", e));
            }
        } catch (IOException | tools.jackson.core.JacksonException e) {
            throw transportFailure(e);
        }
        ObjectNode properties = mapper.createObjectNode();
        for (String field : List.of("tenantId", "docId", "displayName", "category", "index", "version")) {
            properties.set(field, mapper.createObjectNode().put("type", "keyword"));
        }
        properties.set("createdAt", mapper.createObjectNode().put("type", "long"));
        properties.set("text", mapper.createObjectNode().put("type", "text").put("analyzer", analyzer));
        properties.set("sourceMetadata", mapper.createObjectNode().put("type", "object").put("enabled", false));
        ObjectNode body = mapper.createObjectNode();
        body.set("mappings", mapper.createObjectNode().set("properties", properties));
        try {
            Request create = new Request("PUT", "/" + index);
            create.setJsonEntity(mapper.writeValueAsString(body));
            client.performRequest(create);
            log.info("created ES index {} analyzer={}", index, analyzer);
        } catch (ResponseException e) {
            // #3：只吞并发下的 resource_already_exists；analyzer 缺失/mapping 非法等其它 400 必须暴露清晰错误。
            String errBody = responseBody(e);
            if (errBody.contains("resource_already_exists_exception")) {
                return;
            }
            throw new UncheckedIOException(new IOException(
                    "ES index create failed (analyzer=" + analyzer + " 插件是否已装? mapping 是否合法?): " + errBody, e));
        } catch (IOException | tools.jackson.core.JacksonException e) {
            throw transportFailure(e);
        }
    }

    /** 已由发布流程预建字段时只读检查，写入 worker 不必永久持有 mapping 管理权限。 */
    private void ensureProvenanceMapping() throws IOException {
        Response response = client.performRequest(new Request("GET", "/" + index + "/_mapping"));
        JsonNode mappings = mapper.readTree(response.getEntity().getContent());
        boolean missing = mappings.isEmpty();
        for (JsonNode mapping : mappings) {
            JsonNode field = mapping.path("mappings").path("properties").path("sourceMetadata");
            if (field.isMissingNode()) missing = true;
            else if (!"object".equals(field.path("type").asString("")) || field.path("enabled").asBoolean(true)) {
                throw new IOException("ES sourceMetadata mapping is incompatible; provision a compatible index before ingestion");
            }
        }
        if (missing) {
            // 加法扩展不回填或重建旧文档；不存在时要求管理权限，失败由既有 fail-fast 策略处理。
            Request request = new Request("PUT", "/" + index + "/_mapping");
            request.setJsonEntity("{\"properties\":{\"sourceMetadata\":{\"type\":\"object\",\"enabled\":false}}}");
            client.performRequest(request);
        }
    }

    private static String responseBody(ResponseException e) {
        try {
            return new String(e.getResponse().getEntity().getContent().readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            return "";
        }
    }

    @Override
    public void bulkUpsert(List<EsSegmentDocument> docs) {
        if (docs == null || docs.isEmpty()) {
            return;
        }
        StringBuilder ndjson = new StringBuilder();
        try {
            for (EsSegmentDocument d : docs) {
                ObjectNode meta = mapper.createObjectNode();
                meta.put("_index", index).put("_id", d.id());
                ndjson.append(mapper.writeValueAsString(mapper.createObjectNode().set("index", meta))).append('\n');
                ObjectNode src = mapper.createObjectNode();
                src.put("tenantId", d.tenantId());
                src.put("docId", d.docId());
                src.put("displayName", d.displayName());
                src.put("category", d.category());
                src.put("index", d.index());
                src.put("version", d.version());
                src.put("text", d.text());
                src.put("createdAt", d.createdAt());
                src.set("sourceMetadata", mapper.valueToTree(d.sourceMetadata()));
                ndjson.append(mapper.writeValueAsString(src)).append('\n');
            }
            Request req = new Request("POST", "/_bulk");
            // 受管发布要求写入得到逐项确认并跨过刷新屏障，旧请求保留原刷新策略。
            boolean managed=docs.stream().anyMatch(doc->doc.sourceMetadata().containsKey("v9_artifact"));
            if (managed) req.addParameter("refresh","wait_for");
            req.setEntity(new StringEntity(ndjson.toString(),
                    ContentType.create("application/x-ndjson", StandardCharsets.UTF_8)));
            Response resp = client.performRequest(req);
            JsonNode root = mapper.readTree(resp.getEntity().getContent());
            if (managed) {
                var items=root.path("items");
                if (!items.isArray() || items.size()!=docs.size()) throw new IllegalStateException("INDEX_BULK_INCOMPLETE");
                for (int i=0;i<docs.size();i++) {
                    var item=items.path(i).path("index");
                    int status=item.path("status").asInt(0);
                    if ((status!=200 && status!=201) || !docs.get(i).id().equals(item.path("_id").asText()))
                        throw new IllegalStateException("INDEX_BULK_INCOMPLETE");
                }
            }
            if (root.path("errors").asBoolean(false)) {
                throw new IllegalStateException("ES bulk had item errors: " + firstError(root));
            }
        } catch (ResponseException e) {
            throw new UncheckedIOException(new IOException("ES bulk failed", e));
        } catch (IOException | tools.jackson.core.JacksonException e) {
            throw transportFailure(e);
        }
    }

    private static String firstError(JsonNode root) {
        for (JsonNode item : root.path("items")) {
            JsonNode err = item.path("index").path("error");
            if (!err.isMissingNode()) {
                return err.toString();
            }
        }
        return "unknown";
    }

    @Override
    public void deleteByDoc(String tenantId, String docId) {
        deleteByFilters(tenantId, docId, null);
    }

    @Override
    public void deleteByDocVersion(String tenantId, String docId, long version) {
        deleteByFilters(tenantId, docId, Long.toString(version));
    }

    private void deleteByFilters(String tenantId, String docId, String version) {
        requireTenant(tenantId);
        ArrayNode filter = mapper.createArrayNode();
        filter.add(mapper.createObjectNode().set("term", mapper.createObjectNode().put("tenantId", tenantId)));
        filter.add(mapper.createObjectNode().set("term", mapper.createObjectNode().put("docId", docId)));
        if (version != null) {
            filter.add(mapper.createObjectNode().set(
                    "term", mapper.createObjectNode().put("version", version)));
        }
        ObjectNode body = mapper.createObjectNode();
        body.set("query", mapper.createObjectNode().set("bool", mapper.createObjectNode().set("filter", filter)));
        try {
            Request req = new Request("POST", "/" + index + "/_delete_by_query");
            req.addParameter("refresh", "true");
            req.setJsonEntity(mapper.writeValueAsString(body));
            client.performRequest(req);
        } catch (ResponseException e) {
            if (e.getResponse().getStatusLine().getStatusCode() == 404) {
                return;
            }
            throw new UncheckedIOException(new IOException("ES delete_by_query failed", e));
        } catch (IOException | tools.jackson.core.JacksonException e) {
            throw transportFailure(e);
        }
    }

    @Override
    public List<EsSearchHit> search(String tenantId, String category, String queryText, int limit) {
        return search(tenantId, category, queryText, limit, null);
    }

    @Override
    public List<EsSearchHit> search(String tenantId, String category, String queryText, int limit,
                                    java.util.Set<String> documentIds) {
        if (documentIds != null && documentIds.isEmpty()) return List.of();
        return executeSearch(buildSearchBody(mapper,tenantId,category,queryText,limit,documentIds),tenantId,limit,null);
    }

    /** 为每个文档分别绑定版本，防止旧版占满 topK 或交叉匹配其他文档的合法版本。 */
    @Override
    public List<EsSearchHit> searchStrict(String tenantId,String query,int limit,java.util.Map<String,String> versions) {
        var fixed=java.util.Map.copyOf(versions);
        if (fixed.isEmpty() || fixed.size()>64 || limit<1 || limit>64 || query.isBlank()
                || com.lrj.platform.knowledge.PublicKb.isPublic(tenantId))
            throw new IllegalArgumentException("INDEX_STRICT_SEARCH_INVALID");
        var body=buildSearchBody(mapper,tenantId,null,query,limit,fixed.keySet());
        var clauses=mapper.createArrayNode();
        new java.util.TreeMap<>(fixed).forEach((id,version)->{
            if (id.isBlank() || !version.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException("INDEX_STRICT_SEARCH_INVALID");
            var pair=mapper.createArrayNode();
            pair.add(mapper.createObjectNode().set("term",mapper.createObjectNode().put("docId",id)));
            pair.add(mapper.createObjectNode().set("term",mapper.createObjectNode().put("version",version)));
            clauses.add(mapper.createObjectNode().set("bool",mapper.createObjectNode().set("filter",pair)));
        });
        var scope=mapper.createObjectNode().put("minimum_should_match",1);
        scope.set("should",clauses);
        ((ArrayNode)body.path("query").path("bool").path("filter")).add(mapper.createObjectNode().set("bool",scope));
        return executeSearch(body,tenantId,limit,fixed);
    }

    /** 历史在线召回保留 404 降级行为。验收路径严格检查分片、范围和身份，不能把后端异常当成无命中。 */
    private List<EsSearchHit> executeSearch(ObjectNode body,String tenantId,int limit,java.util.Map<String,String> versions) {
        try {
            Request req = new Request("POST", "/" + index + "/_search");
            if (versions!=null) req.addParameter("allow_partial_search_results","false");
            req.setJsonEntity(mapper.writeValueAsString(body));
            Response resp = client.performRequest(req);
            JsonNode root = mapper.readTree(resp.getEntity().getContent());
            if (versions!=null) verifyComplete(root,tenantId,index,limit,versions);
            List<EsSearchHit> out = new ArrayList<>();
            for (JsonNode hit : root.path("hits").path("hits")) {
                JsonNode src = hit.path("_source");
                double score = hit.path("_score").asDouble(0.0);
                out.add(new EsSearchHit(
                        text(src, "docId"), text(src, "displayName"), text(src, "category"),
                        text(src, "index"), text(src, "version"), text(src, "text"), score, sourceMetadata(src)));
            }
            return out;
        } catch (ResponseException e) {
            if (versions==null && e.getResponse().getStatusLine().getStatusCode() == 404) {
                return List.of();
            }
            throw new UncheckedIOException(new IOException("ES search failed", e));
        } catch (IOException | tools.jackson.core.JacksonException e) {
            throw transportFailure(e);
        }
    }

    static void verifyComplete(JsonNode root,String tenant,String index,int limit,java.util.Map<String,String> versions) {
        var shards=root.path("_shards");
        var hits=root.path("hits").path("hits");
        if (!root.path("timed_out").isBoolean() || root.path("timed_out").asBoolean()
                || root.has("terminated_early") && (!root.path("terminated_early").isBoolean() || root.path("terminated_early").asBoolean())
                || !shards.path("total").isIntegralNumber() || shards.path("total").asLong()<=0
                || !shards.path("successful").equals(shards.path("total"))
                || !shards.path("failed").isIntegralNumber() || shards.path("failed").asLong()!=0
                || !hits.isArray() || hits.size()>limit)
            throw new IllegalStateException("INDEX_STRICT_SEARCH_PARTIAL");
        for (var hit:hits) {
            var src=hit.path("_source");
            var doc=src.path("docId").asString("");
            if (!index.equals(hit.path("_index").asString("")) || !tenant.equals(src.path("tenantId").asString(""))
                    || !src.path("docId").isString() || !versions.containsKey(doc) || !src.path("version").isString()
                    || !versions.get(doc).equals(src.path("version").asString(""))
                    || !src.path("index").isString() || !src.path("text").isString()
                    || !hit.path("_score").isNumber() || !Double.isFinite(hit.path("_score").asDouble())
                    || hit.path("_score").asDouble()<0)
                throw new IllegalStateException("INDEX_STRICT_SEARCH_MISMATCH");
        }
    }

    /** 历史文档无该字段时为空，只接收字符串；未知类型不传播到业务 metadata。 */
    private static java.util.Map<String,String> sourceMetadata(JsonNode source) {
        var values = new java.util.LinkedHashMap<String,String>();
        var node = source.path("sourceMetadata");
        if (node.isObject()) node.properties().forEach(entry -> {
            if (entry.getValue().isString()) values.put(entry.getKey(),entry.getValue().asString(""));
        });
        return values;
    }

    /**
     * 构造 _search 请求体。<strong>租户 term 无条件加入</strong>（租户隔离的唯一入口，不可省略）；
     * category 存在时叠加。提取为静态方法便于纯单元断言"tenant term 恒在"（无需真实 ES）。
     * tenantId 为空/空白时 fail-fast 抛出，绝不发出无租户过滤的查询。
     */
    static ObjectNode buildSearchBody(ObjectMapper mapper, String tenantId, String category, String queryText, int limit) {
        return buildSearchBody(mapper, tenantId, category, queryText, limit, null);
    }

    static ObjectNode buildSearchBody(ObjectMapper mapper, String tenantId, String category, String queryText,
                                      int limit, java.util.Set<String> documentIds) {
        requireTenant(tenantId);
        ArrayNode filter = mapper.createArrayNode();
        filter.add(mapper.createObjectNode().set("term", mapper.createObjectNode().put("tenantId", tenantId)));
        if (category != null && !category.isBlank()) {
            filter.add(mapper.createObjectNode().set("term", mapper.createObjectNode().put("category", category)));
        }
        // 与租户及类目取交集，BM25 只在集合内取前 N 个片段。
        if (documentIds != null) {
            ArrayNode ids = mapper.createArrayNode();
            documentIds.forEach(ids::add);
            filter.add(mapper.createObjectNode().set("terms", mapper.createObjectNode().set("docId", ids)));
        }
        ObjectNode bool = mapper.createObjectNode();
        bool.set("must", mapper.createObjectNode().set("match", mapper.createObjectNode().put("text", queryText)));
        bool.set("filter", filter);
        ObjectNode body = mapper.createObjectNode();
        body.put("size", Math.max(1, limit));
        body.set("query", mapper.createObjectNode().set("bool", bool));
        return body;
    }

    /** 租户隔离前置条件：ES 查询/删除必须带非空 tenantId，缺失即 fail-closed。 */
    static void requireTenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("ES 查询/删除要求非空 tenantId（租户隔离不可省略）");
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isNull() || v.isMissingNode() ? null : v.asString("");
    }

    @Override
    public void close() {
        try {
            client.close();
        } catch (IOException e) {
            log.warn("ES client close failed: {}", e.toString());
        }
    }
}
