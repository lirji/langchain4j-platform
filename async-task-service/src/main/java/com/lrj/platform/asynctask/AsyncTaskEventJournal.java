package com.lrj.platform.asynctask;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Task-scoped ordered event journal used by SSE replay.
 */
public interface AsyncTaskEventJournal {

    AsyncTaskStreamEvent append(String taskId,
                                String eventKey,
                                String event,
                                Object data,
                                String workerId,
                                Instant createdAt);

    /** 每页只读取游标之后的事件，避免单次查询加载整段任务历史。 */
    int PAGE_SIZE = 32;

    /** 按任务和幂等键定位原事件，不依赖回放窗口。 */
    Optional<AsyncTaskStreamEvent> findByEventKey(String taskId, String eventKey);

    /** 返回按序号升序排列的一页，下一页使用末条序号。 */
    List<AsyncTaskStreamEvent> eventsAfter(String taskId, long sequence);

    Optional<AsyncTaskStreamEvent> latest(String taskId);

    int cleanupBefore(Instant cutoff);
}
