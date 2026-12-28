package com.lrj.platform.knowledge.generation;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.concurrent.TimeUnit;

/** 每个专用实例只处理一个固定目标。采集器只读本地快照，抓取不额外查询目录。 */
final class GenerationMetrics {
    enum Outcome { IDLE, WAITING, BUILT, REPLAYED, CANCELLED, FAILED }
    private final MeterRegistry registry;
    private final Clock clock;
    private volatile long lag, pending, scanning, since;
    private String cursor;
    private long applied = -1;

    GenerationMetrics(MeterRegistry registry, Clock clock) { this(registry,clock,false); }

    /** 方向由受信部署配置决定，不允许任务或租户标识进入标签。 */
    GenerationMetrics(MeterRegistry registry, Clock clock,boolean reverse) {
        String direction=reverse ? "reverse" : "forward";
        this.registry = registry;
        this.clock = clock;
        Gauge.builder("rag.generation.lag",this,m -> m.lag).tag("direction",direction).register(registry);
        Gauge.builder("rag.generation.pending",this,m -> m.pending).tag("direction",direction).register(registry);
        Gauge.builder("rag.generation.scanning",this,m -> m.scanning).register(registry);
        Gauge.builder("rag.generation.stalled.seconds",this,GenerationMetrics::stalled).register(registry);
    }

    private double stalled() {
        long start = since;
        return start==0 ? 0 : Math.max(0,clock.millis()-start)/1000d;
    }

    /** 日志落后与未决写入分开统计。扫描未结束时，零增量仍不代表已就绪。 */
    void sample(GenerationBuildService.Job job, long high, long reservations) {
        if (job.phase()==GenerationBuildService.Phase.CANCELLED) { clear(); return; }
        if (high<job.applied() || reservations<0) throw new IllegalStateException("INDEX_OBSERVATION_INVALID");
        lag=high-job.applied();
        pending=reservations;
        scanning=job.phase()==GenerationBuildService.Phase.SCAN ? 1 : 0;
        if (lag==0 && scanning==0) since=0;
        else if (since==0 || job.applied()!=applied || !job.cursor().equals(cursor)) since=clock.millis();
        applied=job.applied();
        cursor=job.cursor();
    }

    void clear() { paused(0); }

    /** 暂停或封签时没有正在执行的页，未完成的写入和撤权仍需报警。 */
    void paused(long reservations) { lag=0; pending=reservations; scanning=0; since=0; }

    void record(Outcome outcome, long nanos) {
        registry.timer("rag.projection.stage","purpose","rebuild","sink","page",
                "outcome",outcome.name().toLowerCase(java.util.Locale.ROOT)).record(nanos,TimeUnit.NANOSECONDS);
    }
}
