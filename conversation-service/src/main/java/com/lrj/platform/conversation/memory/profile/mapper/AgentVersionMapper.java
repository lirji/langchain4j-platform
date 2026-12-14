package com.lrj.platform.conversation.memory.profile.mapper;

import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 个人模板按所有者与版本读取。唯一键保护同一基线只能提交一次。 */
public interface AgentVersionMapper {
    /** 只列每个智能体的最新版本。 */
    List<Version> latest(@Param("owner") String owner, @Param("offset") int offset);

    /** 指定版本之前的历史，首次查询传最大值。 */
    List<Version> history(@Param("owner") String owner, @Param("id") String id, @Param("before") long before);

    /** 最新发布版不随草稿变化。 */
    Version published(@Param("owner") String owner, @Param("id") String id);

    /** 不覆盖历史，冲突由数据库主键裁决。 */
    int append(@Param("owner") String owner, @Param("v") Version version);

    record Version(String id, long revision, String name, String capability, String prompt,
                   boolean published, long createdAt) {}
}
