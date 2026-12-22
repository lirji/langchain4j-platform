package com.lrj.platform.asynctask;

import com.lrj.platform.protocol.asynctask.AsyncTask;
import com.lrj.platform.protocol.asynctask.AsyncTaskStatus;
import com.lrj.platform.security.PublicPayloadRedactor;
import org.springframework.context.event.EventListener;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 异步任务的 SSE 流式推送服务。监听 {@link AsyncTaskEvent}，把每次任务状态变更广播给该任务的所有
 * {@link SseEmitter} 订阅者，并维护一段有界历史（{@code HISTORY_LIMIT}）以支持按 Last-Event-ID
 * 断点续传（{@link #eventsAfter}）；任务进入终态时自动 complete 并清理订阅。由 {@link AsyncTaskController}
 * 的 {@code /async/tasks/{id}/stream} 调用。公开帧递归脱敏且失败详情只保留稳定错误码；订阅者
 * 断开不会改变权威任务状态，取消必须走显式 DELETE。
 */
@Service
public class AsyncTaskSseService {

    private static final int HISTORY_LIMIT = 64;

    private final TaskStreamCapacity capacity;
    private final AsyncTaskStore store;
    private final AsyncTaskEventJournal journal;
    private final PublicPayloadRedactor redactor;
    private final ConcurrentMap<String, CopyOnWriteArrayList<SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Deque<AsyncTaskSseEvent>> history = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, TaskLock> taskLocks = new ConcurrentHashMap<>();
    private final ConcurrentMap<SseEmitter, Long> watermarks = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();

    public AsyncTaskSseService(AsyncTaskStore store) {
        this(store, (AsyncTaskEventJournal) null,
                PublicPayloadRedactor.standalone());
    }

    /** 兼容手工装配，HTTP 容量采用单实例默认值。 */
    public AsyncTaskSseService(AsyncTaskStore store,
                               ObjectProvider<AsyncTaskEventJournal> journal,
                               PublicPayloadRedactor redactor) {
        this(store, journal == null ? null : journal.getIfAvailable(), redactor);
    }

    @Autowired
    AsyncTaskSseService(AsyncTaskStore store, ObjectProvider<AsyncTaskEventJournal> journal,
                        PublicPayloadRedactor redactor, TaskStreamCapacity capacity) {
        this(store, journal == null ? null : journal.getIfAvailable(), redactor, capacity);
    }

    AsyncTaskSseService(AsyncTaskStore store, AsyncTaskEventJournal journal) {
        this(store, journal, PublicPayloadRedactor.standalone());
    }

    AsyncTaskSseService(AsyncTaskStore store,
                        AsyncTaskEventJournal journal,
                        PublicPayloadRedactor redactor) {
        this(store, journal, redactor, new TaskStreamCapacity(
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), 128, 64));
    }

    AsyncTaskSseService(AsyncTaskStore store, AsyncTaskEventJournal journal,
                        PublicPayloadRedactor redactor, TaskStreamCapacity capacity) {
        this.capacity = capacity;
        this.store = store;
        this.journal = journal;
        this.redactor = redactor;
    }

    Optional<SseEmitter> openHttpStream() {
        return capacity.open();
    }

    public Optional<SseEmitter> subscribe(String taskId) {
        return subscribe(taskId, null);
    }

    /** 同一任务的回放与实时推送串行，等待者也持有引用，避免清理时产生第二把锁。 */
    private static final class TaskLock {
        // Java 21 的虚拟线程若在 synchronized 内等待日志 IO，会固定载体线程并饿死其他任务。
        final java.util.concurrent.locks.ReentrantLock mutex = new java.util.concurrent.locks.ReentrantLock();
        int users;
    }

    private TaskLock acquire(String taskId) {
        return taskLocks.compute(taskId, (id, current) -> {
            TaskLock lock = current == null ? new TaskLock() : current;
            lock.users++;
            return lock;
        });
    }

    private void release(String taskId) {
        taskLocks.compute(taskId, (id, lock) -> --lock.users == 0 ? null : lock);
    }

    /** 在同一把锁内读取任务状态并订阅，避免错过并发发布的终态。 */
    public Optional<SseEmitter> subscribe(String taskId, String lastEventId) {
        return register(taskId, lastEventId, new SseEmitter(0L));
    }

    /** HTTP 入口传入已由 MVC 初始化的 emitter，避免所有历史页滞留在 earlySendAttempts。 */
    Optional<SseEmitter> subscribe(String taskId, String lastEventId, SseEmitter emitter) throws IOException {
        long cursor = parseSequence(lastEventId);
        if (journal != null) {
            // 首次快照内的历史独立发送，不阻塞发布者。尚未加入实时列表，无需共享水位。
            long upper = journal.latest(taskId).map(AsyncTaskStreamEvent::sequence).orElse(0L);
            if (upper > cursor) {
                cursor = replayPages(taskId, cursor, upper, event -> write(emitter, event));
                lastEventId = Long.toString(cursor);
            }
        }
        // 在锁内重新读取任务状态和日志高水位，补齐快照之后的间隙。
        return register(taskId, lastEventId, emitter);
    }

    private Optional<SseEmitter> register(String taskId, String lastEventId, SseEmitter emitter) {
        AsyncTask task;
        TaskLock lock = acquire(taskId);
        lock.mutex.lock();
        try {
            task = store.get(taskId).orElse(null);
            if (task == null) return Optional.empty();
            if (!task.status().isTerminal()) return initializeSubscription(task, lastEventId, emitter);
        } finally {
            lock.mutex.unlock();
            release(taskId);
        }
        // 终态不再加入实时列表，补发最后一页时无需占用任务锁。
        return initializeSubscription(task, lastEventId, emitter);
    }

    private Optional<SseEmitter> initializeSubscription(AsyncTask task, String lastEventId, SseEmitter emitter) {
        String taskId = task.taskId();
        try {
            if (!task.status().isTerminal()) {
                emitters.compute(taskId, (id, current) -> {
                    var subscribers = current == null ? new CopyOnWriteArrayList<SseEmitter>() : current;
                    subscribers.add(emitter);
                    return subscribers;
                });
            }
            watermarks.put(
                    emitter,
                    lastEventId == null || lastEventId.isBlank()
                            ? -1L
                            : parseSequence(lastEventId));
            emitter.onCompletion(() -> remove(taskId, emitter));
            emitter.onTimeout(() -> remove(taskId, emitter));
            emitter.onError(ignored -> remove(taskId, emitter));
            // 实时阶段只在锁内排队，水位表示已入队的序号，重连仍以客户端收到的 ID 为准。
            if (!task.status().isTerminal() && emitter instanceof TaskStreamCapacity.Stream stream) {
                stream.startLive();
            }
            List<AsyncTaskSseEvent> replay = eventsAfter(taskId, lastEventId);
            if (journal != null) {
                long after = parseSequence(lastEventId);
                replayJournal(task, after, emitter);
            } else if (replay.isEmpty()) {
                send(emitter, latestEvent(taskId).orElseGet(() -> snapshotEvent(task)));
            } else {
                replay.forEach(event -> send(emitter, event));
            }
            if (task.status().isTerminal()) {
                emitter.complete();
                remove(taskId, emitter);
            }
        } catch (IOException failure) {
            remove(taskId, emitter);
            emitter.completeWithError(failure);
        } catch (RuntimeException failure) {
            remove(taskId, emitter);
            throw failure;
        }
        return Optional.of(emitter);
    }

    /** 固定回放上界，后续发布由实时监听接管，避免持续写入导致回放永不结束。 */
    private void replayJournal(AsyncTask task, long cursor, SseEmitter emitter) throws IOException {
        var latest = journal.latest(task.taskId());
        if (latest.isEmpty()) {
            send(emitter, snapshotStreamEvent(task));
            return;
        }
        replayPages(task.taskId(), cursor, latest.get().sequence(), event -> {
            write(emitter, event);
            watermarks.replace(emitter, event.sequence());
        });
    }

    @FunctionalInterface
    private interface EventWriter {
        void send(AsyncTaskStreamEvent event) throws IOException;
    }

    /** 仅推进成功写出的游标。清理并发导致快照消失时中止连接，不能静默跳到后续实时事件。 */
    private long replayPages(String taskId, long cursor, long upper, EventWriter writer) throws IOException {
        while (cursor < upper) {
            var page = journal.eventsAfter(taskId, cursor);
            if (page.isEmpty()) throw new IOException("task event history expired");
            for (var event : page) {
                if (event.sequence() > upper || event.sequence() <= cursor) {
                    throw new IOException("invalid task event cursor");
                }
                writer.send(event);
                cursor = event.sequence();
                if (cursor == upper) break;
            }
        }
        return cursor;
    }

    /** 按任务串行发送实时事件。 */
    @EventListener
    public void onTaskEvent(AsyncTaskEvent event) {
        String taskId = event.task().taskId();
        TaskLock lock = acquire(taskId);
        lock.mutex.lock();
        try {
            publishLocked(taskId, event);
        } finally {
            lock.mutex.unlock();
            release(taskId);
        }
    }

    private void publishLocked(String taskId, AsyncTaskEvent event) {
        var persisted = event.streamEvent();
        var local = persisted == null ? appendHistory(event.task()) : null;
        var current = emitters.get(taskId);
        if (current == null) {
            return;
        }
        for (SseEmitter emitter : current) {
            if (persisted != null) {
                send(emitter, persisted);
            } else {
                send(emitter, local);
            }
        }
        completeTerminal(event.task());
    }

    List<AsyncTaskSseEvent> eventsAfter(String taskId, String lastEventId) {
        Deque<AsyncTaskSseEvent> events = history.get(taskId);
        if (events == null || events.isEmpty() || lastEventId == null || lastEventId.isBlank()) {
            return List.of();
        }
        long after;
        try {
            after = Long.parseLong(lastEventId.trim());
        } catch (NumberFormatException ex) {
            return List.of();
        }
        List<AsyncTaskSseEvent> replay = new ArrayList<>();
        synchronized (events) {
            for (AsyncTaskSseEvent event : events) {
                if (Long.parseLong(event.id()) > after) {
                    replay.add(event);
                }
            }
        }
        return replay;
    }

    private AsyncTaskSseEvent appendHistory(AsyncTask task) {
        AsyncTaskSseEvent event = new AsyncTaskSseEvent(String.valueOf(sequence.incrementAndGet()), task);
        Deque<AsyncTaskSseEvent> events = history.computeIfAbsent(task.taskId(), ignored -> new ArrayDeque<>());
        synchronized (events) {
            events.addLast(event);
            while (events.size() > HISTORY_LIMIT) {
                events.removeFirst();
            }
        }
        return event;
    }

    private Optional<AsyncTaskSseEvent> latestEvent(String taskId) {
        Deque<AsyncTaskSseEvent> events = history.get(taskId);
        if (events == null || events.isEmpty()) {
            return Optional.empty();
        }
        synchronized (events) {
            return Optional.ofNullable(events.peekLast());
        }
    }

    private AsyncTaskSseEvent snapshotEvent(AsyncTask task) {
        return new AsyncTaskSseEvent(String.valueOf(sequence.incrementAndGet()), task);
    }

    private void send(SseEmitter emitter, AsyncTaskSseEvent event) {
        long sequence = Long.parseLong(event.id());
        if (sequence <= watermarks.getOrDefault(emitter, 0L)) {
            return;
        }
        try {
            emitter.send(SseEmitter.event()
                    .id(event.id())
                    .name(event.task().status().name())
                    .data(publicTaskPayload(event.task())));
            watermarks.replace(emitter, sequence);
        } catch (IOException | IllegalStateException ex) {
            remove(event.task().taskId(), emitter);
            emitter.complete();
        }
    }

    private void send(SseEmitter emitter, AsyncTaskStreamEvent event) {
        if (event.sequence() <= watermarks.getOrDefault(emitter, 0L)) {
            return;
        }
        try {
            write(emitter, event);
            watermarks.replace(emitter, event.sequence());
        } catch (IOException | IllegalStateException ex) {
            remove(event.taskId(), emitter);
            emitter.complete();
        }
    }

    private void write(SseEmitter emitter, AsyncTaskStreamEvent event) throws IOException {
        emitter.send(SseEmitter.event()
                .id(String.valueOf(event.sequence()))
                .name(event.event())
                .data(redactor.redact(event.data())));
    }

    Object publicTaskPayload(AsyncTask task) {
        Object redacted = redactor.redact(task);
        if (!(redacted instanceof Map<?, ?> values)) {
            return redacted;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        values.forEach((key, value) -> payload.put(String.valueOf(key), value));
        if (task.status() == AsyncTaskStatus.FAILED) {
            payload.put("error", publicFailureCode(task.error()));
        }
        return payload;
    }

    private static String publicFailureCode(String error) {
        if (error != null && error.matches("[A-Z][A-Z0-9_]{2,63}")) {
            return error;
        }
        return "ASYNC_TASK_EXECUTION_FAILED";
    }

    private AsyncTaskStreamEvent snapshotStreamEvent(AsyncTask task) {
        return new AsyncTaskStreamEvent(
                task.taskId(),
                0,
                "snapshot",
                task.status().name(),
                task,
                task.updatedAt(),
                null);
    }

    private static long parseSequence(String lastEventId) {
        if (lastEventId == null || lastEventId.isBlank()) {
            return 0;
        }
        try {
            return Math.max(0, Long.parseLong(lastEventId.trim()));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private void completeTerminal(AsyncTask task) {
        if (!task.status().isTerminal()) {
            return;
        }
        var current = emitters.remove(task.taskId());
        if (current != null) {
            // 容器完成回调可能延后，终态时主动释放所有订阅水位。
            current.forEach(watermarks::remove);
            current.forEach(SseEmitter::complete);
        }
    }

    private void remove(String taskId, SseEmitter emitter) {
        watermarks.remove(emitter);
        // 容器回调不等待正在发送的线程，按任务原子地移除空列表。
        emitters.computeIfPresent(taskId, (id, current) -> {
            current.remove(emitter);
            return current.isEmpty() ? null : current;
        });
    }

    record AsyncTaskSseEvent(String id, AsyncTask task) {
    }
}
