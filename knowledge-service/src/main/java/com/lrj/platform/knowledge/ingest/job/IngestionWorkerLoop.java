package com.lrj.platform.knowledge.ingest.job;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;

/** 独立有界执行池；持久数据库是等待队列，线程真正运行后才申请跨副本租约。 */
public class IngestionWorkerLoop implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(IngestionWorkerLoop.class);
    private final IngestionJobWorker worker;
    private final IngestionReconciler reconciler;
    private final int batchSize;
    private final ThreadPoolExecutor executor;
    private final Semaphore slots;
    private final Duration shutdownTimeout;
    private volatile boolean closed;
    private final RebuildBackoff rebuildBackoff;
    private Runnable rebuild;
    private ThreadPoolExecutor background;

    /** 仅专用重建副本装配。单线程零队列，调度线程永不代跑；下一次轮询从持久状态继续。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void enableRebuild(@org.springframework.beans.factory.annotation.Qualifier("generationRebuildPage") Runnable task) {
        rebuild = task;
        background = new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new SynchronousQueue<>(),
                Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false).name("knowledge-rebuild-",0).factory(),
                new ThreadPoolExecutor.AbortPolicy());
    }

    private void scheduleRebuild() {
        if (closed || background == null) return;
        // 退避发生在申请线程和数据库额度之前。在线任务仍按原调度周期领取。
        if (rebuildBackoff.blocked(System.nanoTime())) {
            if (meters!=null) meters.counter("knowledge.rebuild.page.backoff").increment();
            return;
        }
        try {
            background.execute(IngestionExecutionContext.wrap(() -> {
                if (closed || rebuildBackoff.blocked(System.nanoTime())) return;
                try {
                    rebuild.run();
                    rebuildBackoff.succeeded();
                } catch (RuntimeException failure) {
                    rebuildBackoff.failed(System.nanoTime());
                    log.warn("knowledge rebuild page stopped type={}",failure.getClass().getSimpleName());
                    if (meters != null) meters.counter("knowledge.rebuild.page.failed").increment();
                }
            }));
        } catch (RejectedExecutionException busy) {
            if (meters != null) meters.counter("knowledge.rebuild.page.busy").increment();
        }
    }
    private io.micrometer.core.instrument.MeterRegistry meters;

    public IngestionWorkerLoop(IngestionJobStore store, IngestionJobWorker worker,
                               IngestionReconciler reconciler, int batchSize) {
        this(store,worker,reconciler,batchSize,new IngestionJobProperties());
    }

    /** 零等待队列避免在内存持有任务和租约；拒绝不退回提交线程执行。 */
    public IngestionWorkerLoop(IngestionJobStore store, IngestionJobWorker worker,
                               IngestionReconciler reconciler, int batchSize, IngestionJobProperties properties) {
        Objects.requireNonNull(store);
        this.worker = Objects.requireNonNull(worker);
        this.reconciler = Objects.requireNonNull(reconciler);
        properties.validateRecovery();
        rebuildBackoff=new RebuildBackoff(properties);
        if (batchSize < 1) throw new IngestionResourceException(IngestionResourceError.ADMISSION_CONFIG);
        this.batchSize = batchSize;
        int count = properties.getWorkerConcurrency();
        slots = new Semaphore(count);
        shutdownTimeout = properties.getWorkerShutdownTimeout();
        executor = new ThreadPoolExecutor(count,count,0,TimeUnit.MILLISECONDS,new SynchronousQueue<>(),
                Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false).name("knowledge-ingestion-",0).factory(),
                new ThreadPoolExecutor.AbortPolicy());
    }

    /** 低基数线程池监控；数据库积压/等待指标仍由既有 ingestion 指标提供。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMeters(io.micrometer.core.instrument.MeterRegistry meters) {
        this.meters = meters;
        io.micrometer.core.instrument.Gauge.builder("knowledge.ingestion.executor.active",executor,ThreadPoolExecutor::getActiveCount).register(meters);
        io.micrometer.core.instrument.Gauge.builder("knowledge.ingestion.executor.available",slots,Semaphore::availablePermits).register(meters);
    }

    /** 调度线程只做短维护和提交，不执行文档解析或模型调用。 */
    @Scheduled(fixedDelayString = "${app.rag.ingestion.worker-poll-delay:1000}",
            initialDelayString = "${app.rag.ingestion.worker-initial-delay:1000}")
    public void poll() {
        if (closed) return;
        try {
            reconciler.reconcile();
            for (int index = 0; index < batchSize && !closed; index++) {
                if (!slots.tryAcquire()) break;
                try {
                    executor.execute(IngestionExecutionContext.wrap(() -> {
                        long started = System.nanoTime();
                        try { if (!closed) worker.processNext(); }
                        catch (RuntimeException failure) { log.error("knowledge ingestion execution failed",failure); }
                        finally {
                            slots.release();
                            if (meters != null) meters.timer("knowledge.ingestion.executor.duration").record(System.nanoTime()-started,TimeUnit.NANOSECONDS);
                        }
                    }));
                } catch (RuntimeException failure) {
                    slots.release();
                    if (!(failure instanceof RejectedExecutionException)) throw failure;
                    if (meters != null) meters.counter("knowledge.ingestion.executor.rejected").increment();
                    // 未运行的任务没有从数据库领取，下一次轮询可安全重试。
                    break;
                }
            }
            scheduleRebuild();
        } catch (RuntimeException failure) { log.error("knowledge ingestion worker poll failed",failure); }
    }

    /** Spring 先销毁依赖 worker 的本对象；超时中断后未完成租约由持久恢复链路接管。 */
    @Override
    public void close() {
        closed = true;
        if (background != null) background.shutdownNow();
        executor.shutdown();
        try {
            if (background != null) background.awaitTermination(shutdownTimeout.toMillis(),TimeUnit.MILLISECONDS);
            if (!executor.awaitTermination(shutdownTimeout.toMillis(),TimeUnit.MILLISECONDS)) executor.shutdownNow();
        } catch (InterruptedException failure) {
            executor.shutdownNow(); Thread.currentThread().interrupt();
        }
    }
}
