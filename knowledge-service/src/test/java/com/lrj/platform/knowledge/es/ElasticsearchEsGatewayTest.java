package com.lrj.platform.knowledge.es;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ES 查询体安全单测：租户 term <strong>恒在</strong>、category 可选、空 tenant fail-fast。
 * 直接断言 {@link ElasticsearchEsGateway#buildSearchBody} 生成的 JSON，无需真实 ES。
 */
class ElasticsearchEsGatewayTest {

    private static final ObjectMapper M = new ObjectMapper();

    @Test void strictSearchRejectsPartialCrossScopeAndMalformedResults() {
        String json="""
                {"timed_out":false,"_shards":{"total":2,"successful":2,"failed":0},
                 "hits":{"hits":[{"_index":"private","_score":0.4,
                  "_source":{"tenantId":"A","docId":"doc","version":"2","index":"0","text":"abc"}}]}}
                """;
        var approved=java.util.Map.of("doc","2");
        ElasticsearchEsGateway.verifyComplete(M.readTree(json),"A","private",1,approved);
        for (var other:java.util.List.of(json.replace("false","true"),json.replace("successful","missing"),
                json.replace("total","unknown"),json.replace("failed","unknown"),json.replace("hits","partial"),
                json.replace("private","other"),json.replace("A","B"),json.replace("0.4","null"),
                json.replace("\"2\"","\"1\""),json.replace("docId","otherId")))
            assertThrows(IllegalStateException.class,()->ElasticsearchEsGateway.verifyComplete(
                    M.readTree(other),"A","private",1,approved));
    }

    private static JsonNode filters(ObjectNode body) {
        return body.path("query").path("bool").path("filter");
    }

    @Test
    void collectionDoesNotReplaceTenantOrCategory() {
        var body = ElasticsearchEsGateway.buildSearchBody(M, "acme", "客服", "退款", 1, java.util.Set.of("a","b"));
        var filter = filters(body);
        assertEquals(3, filter.size());
        assertEquals("acme", filter.get(0).path("term").path("tenantId").asText());
        assertEquals("客服", filter.get(1).path("term").path("category").asText());
        var ids = filter.get(2).path("terms").path("docId");
        assertEquals(2, ids.size());
        assertEquals(1, body.path("size").asInt());
    }

    @Test
    void alwaysIncludesTenantTermAsFirstFilter() {
        ObjectNode body = ElasticsearchEsGateway.buildSearchBody(M, "acme", null, "退款", 10);
        JsonNode filter = filters(body);
        assertTrue(filter.isArray());
        assertEquals("acme", filter.path(0).path("term").path("tenantId").asString(""));
    }

    @Test
    void addsCategoryTermWhenPresent() {
        ObjectNode body = ElasticsearchEsGateway.buildSearchBody(M, "acme", "客服", "退款", 10);
        JsonNode filter = filters(body);
        assertEquals(2, filter.size());
        assertEquals("acme", filter.path(0).path("term").path("tenantId").asString(""));
        assertEquals("客服", filter.path(1).path("term").path("category").asString(""));
    }

    @Test
    void omitsCategoryTermWhenBlank() {
        JsonNode filter = filters(ElasticsearchEsGateway.buildSearchBody(M, "acme", "  ", "q", 10));
        assertEquals(1, filter.size());
        assertEquals("acme", filter.path(0).path("term").path("tenantId").asString(""));
    }

    @Test
    void sizeIsAtLeastOne() {
        assertEquals(1, ElasticsearchEsGateway.buildSearchBody(M, "acme", null, "q", 0).path("size").asInt());
        assertEquals(7, ElasticsearchEsGateway.buildSearchBody(M, "acme", null, "q", 7).path("size").asInt());
    }

    @Test
    void failsFastOnBlankTenant() {
        assertThrows(IllegalArgumentException.class, () -> ElasticsearchEsGateway.buildSearchBody(M, "", null, "q", 10));
        assertThrows(IllegalArgumentException.class, () -> ElasticsearchEsGateway.buildSearchBody(M, null, null, "q", 10));
        assertThrows(IllegalArgumentException.class, () -> ElasticsearchEsGateway.requireTenant("  "));
    }
}
