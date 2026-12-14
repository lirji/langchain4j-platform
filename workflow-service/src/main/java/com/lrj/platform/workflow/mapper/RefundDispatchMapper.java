package com.lrj.platform.workflow.mapper;

import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 仅调度已通过签名校验的退款，使用同一事务内的行锁交接执行权。 */
public interface RefundDispatchMapper {
    /** 待执行数据与凭据分开，终态不再需要原文。 */
    class Intent {
        public String dispatchId, tenantId, userId, department, dedupeId, requestHash, seal, messageText, status;
        public long expiresAt;
        public long nextAttemptAt;
        public int attempts;
    }

    /** 唯一键冲突时不修改原始载荷或授权期限。 */
    int enqueue(@Param("row") Intent row, @Param("now") long now);
    /** 只扫描有界批次，候选行仍须加锁复查。 */
    List<String> due(@Param("now") long now);
    /** 事务提交或连接中断后释放执行权。 */
    Intent lock(@Param("id") String id);
    /** 只允许待处理意图转为终态。 */
    int finish(@Param("id") String id, @Param("status") String status, @Param("now") long now);
    /** 回滚后用版本条件记录失败，不能覆盖另一执行器的进度。 */
    int retry(@Param("id") String id, @Param("attempts") int attempts, @Param("now") long now,
              @Param("due") long due, @Param("review") boolean review);
}
