package com.lrj.platform.knowledge.graph;

import java.util.List;
import java.util.Set;

/**
 * GraphRAG 三元组存储与图遍历接口：写入三元组、从种子实体做多跳邻域遍历（{@link #neighbors}）、
 * 列出实体、按 sourceId 前缀删除、统计规模；所有操作按 tenantId（及可选 category）隔离。
 * 实现有内存版 {@link InMemoryGraphStore} 与 JDBC 版 {@link JdbcGraphStore}。
 */
public interface GraphStore {

    void add(List<Triple> triples);

    List<Triple> neighbors(Set<String> seedSurfaces, int maxHops, String tenantId, String category);

    /** 集合外的边不能作为多跳遍历的中转。未适配的存储不返回集合结果。 */
    default List<Triple> neighbors(Set<String> seeds, int hops, String tenant, String category, Set<String> documents) {
        return documents == null ? neighbors(seeds, hops, tenant, category) : List.of();
    }

    /** 历史无版本来源的边无法证明归属，集合查询必须排除。 */
    static boolean inScope(Triple triple, Set<String> documents) {
        if (documents == null) return true;
        var source = GraphSourceId.parse(triple.sourceId());
        return source.hasProvenance() && documents.contains(source.docId());
    }

    Set<String> entities(String tenantId, String category);

    int removeBySourcePrefix(String tenantId, String sourceIdPrefix);

    int size();
}
