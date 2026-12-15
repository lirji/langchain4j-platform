package com.lrj.platform.conversation.memory.profile.mapper;

import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 资源历史不可变，发布指针由最后一个非草稿版本决定。 */
public interface WorkspaceMapper {
    record Asset(String id, long revision, String owner, String kind, String title, String payload,
                 String state, long createdAt) {}

    /** 个人读取最新编辑版，同租户成员只能读取仍有效的组织发布版。 */
    List<Asset> list(@Param("tenant") String tenant, @Param("owner") String owner,
                     @Param("kind") String kind, @Param("offset") int offset,
                     @Param("term") String term, @Param("live") boolean live, @Param("limit") int limit,
                     @Param("state") String state, @Param("sort") String sort);

    /** 查找可见的已发布应用和直接依赖该资源的智能体、模板。 */
    List<Asset> references(@Param("tenant") String tenant, @Param("owner") String owner, @Param("id") String id);

    /** 按资源定位最新版本或生效版本，调用方必须核对 owner 和可见范围。 */
    Asset latest(@Param("tenant") String tenant, @Param("id") String id, @Param("live") boolean live);

    /** 仅所有者可浏览历史。 */
    List<Asset> history(@Param("tenant") String tenant, @Param("id") String id,
                        @Param("owner") String owner, @Param("before") long before);

    /** 同一基线的并发请求只允许成功一次。 */
    int append(@Param("tenant") String tenant, @Param("v") Asset version);
}
