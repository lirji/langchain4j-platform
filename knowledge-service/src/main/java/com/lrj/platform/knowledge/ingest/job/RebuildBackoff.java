package com.lrj.platform.knowledge.ingest.job;

import java.util.concurrent.ThreadLocalRandom;

/** 仅限制后台任务的下次轮询。失败后按现有入库预算指数退避，加入抖动避免副本同时重试。 */
final class RebuildBackoff {
    private final long initialNanos;
    private final long maximumNanos;
    private record Wait(long ceiling,long until) {}
    // 写入只发生在单线程后台执行器，调度器读取一次完整快照。
    private volatile Wait delay;

    RebuildBackoff(IngestionJobProperties properties) {
        initialNanos=properties.getRetryDelay().toNanos();
        maximumNanos=properties.getMaxRetryDelay().toNanos();
    }

    /** 单调时钟允许发生有符号回绕，配置已限制在一天以内。 */
    boolean blocked(long now) {
        var current=delay;
        return current!=null && now-current.until()<0;
    }

    void failed(long now) {
        var previous=delay;
        long ceiling=previous==null?initialNanos:Math.min(maximumNanos,previous.ceiling()*2);
        long jitter=ThreadLocalRandom.current().nextLong(ceiling/4+1);
        delay=new Wait(ceiling,now+ceiling-jitter);
    }

    void succeeded() { delay=null; }
}
