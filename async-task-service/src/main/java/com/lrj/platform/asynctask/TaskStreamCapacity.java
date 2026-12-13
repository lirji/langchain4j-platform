package com.lrj.platform.asynctask;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;

/** 每个 HTTP 订阅占一个名额，包含历史回放和正在阻塞的写入。指标不带任务或租户标签。 */
@Component
final class TaskStreamCapacity {
    private final Semaphore slots;
    private final int capacity;
    private final Counter rejected;
    private final Counter overflow;

    TaskStreamCapacity(MeterRegistry meters,
                       @Value("${app.async-task.sse.max-connections:128}") int connections,
                       @Value("${app.async-task.sse.queue-capacity:64}") int capacity) {
        if (connections < 1 || capacity < 1 || capacity == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("invalid async-task SSE capacity");
        }
        this.capacity = capacity;
        slots = new Semaphore(connections);
        meters.gauge("async_task_sse_active", slots, s -> connections - s.availablePermits());
        rejected = meters.counter("async_task_sse_rejected_total");
        overflow = meters.counter("async_task_sse_overflow_total");
    }

    Optional<SseEmitter> open() {
        if (!slots.tryAcquire()) {
            rejected.increment();
            return Optional.empty();
        }
        return Optional.of(new Stream());
    }

    /** 回放首个快照后切换到单写者。独立监视器不与 Spring 写锁竞争，预留一个结束信号位置。 */
    final class Stream extends SseEmitter {
        private final SseEventBuilder end = event();
        private final ArrayBlockingQueue<SseEventBuilder> frames = new ArrayBlockingQueue<>(capacity + 1);
        private boolean live;
        private boolean closing;
        private Throwable failure;

        private Stream() {
            super(0L);
            onCompletion(this::abort);
            onTimeout(this::abort);
            onError(ignored -> abort());
        }

        void startLive() throws IOException {
            synchronized (frames) {
                if (closing) throw new IOException("stream closed");
                Thread.ofVirtual().name("task-sse-writer").inheritInheritableThreadLocals(false).start(this::drain);
                live = true;
            }
        }

        /** 首次历史回放在任务锁外直接刷出。实时队列满时只中断本连接，客户端按已收到的 ID 重连。 */
        @Override
        public void send(SseEventBuilder frame) throws IOException {
            synchronized (frames) {
                if (closing) throw new IOException("stream closed");
                if (live) {
                    if (frames.remainingCapacity() == 1) {
                        overflow.increment();
                        closeQueue(null, true);
                        throw new IOException("stream backlog exceeded");
                    }
                    frames.add(frame);
                    return;
                }
            }
            super.send(frame);
        }

        /** 终态必须排在所有已接收的事件之后。 */
        @Override
        public void complete() {
            if (closeQueue(null, false)) super.complete();
        }

        @Override
        public void completeWithError(Throwable error) {
            if (closeQueue(error, true)) super.completeWithError(error);
        }

        private void abort() {
            closeQueue(null, true);
        }

        // 仅未启动写线程时由调用方完成响应并归还名额。
        private boolean closeQueue(Throwable error, boolean discard) {
            synchronized (frames) {
                if (closing) return false;
                closing = true;
                if (!live) {
                    slots.release();
                    return true;
                }
                failure = error;
                if (discard) frames.clear();
                frames.add(end);
                return false;
            }
        }

        private void drain() {
            try {
                SseEventBuilder frame;
                while ((frame = frames.take()) != end) super.send(frame);
                if (failure == null) super.complete();
                else super.completeWithError(failure);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                super.completeWithError(interrupted);
            } catch (IOException | RuntimeException error) {
                super.completeWithError(error);
            } finally {
                abort();
                slots.release();
            }
        }
    }
}
