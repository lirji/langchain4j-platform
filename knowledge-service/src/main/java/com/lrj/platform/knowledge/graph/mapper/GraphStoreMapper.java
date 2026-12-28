package com.lrj.platform.knowledge.graph.mapper;

import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 类型化持久化入口；SQL在同名XML，调用者不能传入SQL文本。 */
public interface GraphStoreMapper {
    /** 不可变边幂等写入，冲突时不能覆盖已有归属或复活删除记录。 */
    int addGenerationEdges(@Param("tenant") String tenant,@Param("generation") String generation,
                           @Param("profile") String profile,@Param("edges") List<GraphEdgeRow> edges);

    /** 只按当前授权来源集合读取并设置硬上限，不扫描其他版本、代次或旧图表。 */
    List<GraphEdgeRow> generationEdges(@Param("tenant") String tenant,@Param("generation") String generation,
                                      @Param("profile") String profile,@Param("sources") List<String> sources,
                                      @Param("limit") int limit);

    /** 保留原readInit1操作的条件与影响行数契约。 */
    List<GraphStoreRow> readInit1();
    /** 保留原writeAdd2操作的条件与影响行数契约。 */
    int writeAdd2(
        @Param("graphId") String graphId,
        @Param("tenantId") String tenantId,
        @Param("category") String category,
        @Param("subjectText") String subjectText,
        @Param("subjectKey") String subjectKey,
        @Param("relationText") String relationText,
        @Param("objectText") String objectText,
        @Param("objectKey") String objectKey,
        @Param("sourceId") String sourceId,
        @Param("createdAt") Long createdAt);
    /** 保留原readEntities1操作的条件与影响行数契约。 */
    List<GraphStoreRow> readEntities1(@Param("tenantId") String tenantId);
    /** 保留原readEntities2操作的条件与影响行数契约。 */
    List<GraphStoreRow> readEntities2(@Param("tenantId") String tenantId, @Param("category") String category);
    /** 保留原writeRemoveBySourcePrefix1操作的条件与影响行数契约。 */
    int writeRemoveBySourcePrefix1(@Param("tenantId") String tenantId, @Param("sourceId") String sourceId);
    /** 保留原readSize1操作的条件与影响行数契约。 */
    List<Integer> readSize1();
    /** 按实体首次命中位置排序，跨多个种子命中的边只返回一次。 */
    List<GraphStoreRow> readNeighbors(@Param("tenantId") String tenantId,
                                      @Param("category") String category,
                                      @Param("keys") List<String> keys);
}
