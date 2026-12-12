package com.lrj.platform.channel.mapper;

import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 只在当前租户下按发送代次迁移状态，不在外部调用期间持有数据库锁。 */
public interface OutboundDeliveryMapper {
    /** 对外展示时排除载荷摘要。 */
    record Entry(String deliveryKey, String payloadHash, String messageId, String traceId,
                 String statusCode, int attempt, long updatedAt) {}

    /** 唯一键决定首次发送权。 */
    int insert(@Param("tenant") String tenant, @Param("entry") Entry entry);

    /** 精确查询用于重放时核对指纹。 */
    Entry find(@Param("tenant") String tenant, @Param("key") String key);

    /** 租户内最早待核对的记录优先。 */
    List<Entry> list(@Param("tenant") String tenant, @Param("status") String status, @Param("limit") int limit);

    /** 只有核对后允许重放的记录才能领取下一代。 */
    int claim(@Param("tenant") String tenant, @Param("key") String key,
              @Param("attempt") int attempt, @Param("now") long now);

    /** 仅当前发送者能回写结果。 */
    int finish(@Param("tenant") String tenant, @Param("key") String key,
               @Param("attempt") int attempt, @Param("status") String status, @Param("now") long now);

    /** 核对结论与操作人、证据引用同一次写入。 */
    int review(@Param("tenant") String tenant, @Param("key") String key, @Param("attempt") int attempt,
               @Param("status") String status, @Param("now") long now,
               @Param("reviewer") String reviewer, @Param("evidence") String evidence);
}
