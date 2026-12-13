package com.lrj.platform.asynctask;

import com.lrj.platform.protocol.asynctask.AsyncTask;
import com.lrj.platform.protocol.asynctask.AsyncTaskStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AsyncTaskSseServiceTest：验证 {@link AsyncTaskSseService} 的历史重放语义——按 Last-Event-ID 只重放其后的事件、
 * 忽略非法 lastEventId，以及有界历史窗口（保留最近 {@code HISTORY_LIMIT} 条）下的裁剪行为。
 */
class AsyncTaskSseServiceTest {

    @Test
    void replaysEventsAfterLastEventId() {
        AsyncTaskStore store = new AsyncTaskStore(Duration.ofHours(1));
        AsyncTask task = task("task-1", AsyncTaskStatus.PENDING);
        store.put(task);
        AsyncTaskSseService sse = new AsyncTaskSseService(store);

        sse.onTaskEvent(new AsyncTaskEvent(task));
        sse.onTaskEvent(new AsyncTaskEvent(task("task-1", AsyncTaskStatus.RUNNING)));
        sse.onTaskEvent(new AsyncTaskEvent(task("task-1", AsyncTaskStatus.SUCCEEDED)));

        var replay = sse.eventsAfter("task-1", "1");

        assertThat(replay).hasSize(2);
        assertThat(replay).extracting(event -> event.task().status())
                .containsExactly(AsyncTaskStatus.RUNNING, AsyncTaskStatus.SUCCEEDED);
        assertThat(replay).extracting(AsyncTaskSseService.AsyncTaskSseEvent::id)
                .containsExactly("2", "3");
    }

    @Test
    void ignoresInvalidLastEventId() {
        AsyncTaskStore store = new AsyncTaskStore(Duration.ofHours(1));
        AsyncTask task = task("task-1", AsyncTaskStatus.PENDING);
        store.put(task);
        AsyncTaskSseService sse = new AsyncTaskSseService(store);
        sse.onTaskEvent(new AsyncTaskEvent(task));

        assertThat(sse.eventsAfter("task-1", "bad")).isEmpty();
    }

    @Test
    void keepsOnlyRecentHistoryWindow() {
        AsyncTaskStore store = new AsyncTaskStore(Duration.ofHours(1));
        AsyncTask task = task("task-1", AsyncTaskStatus.PENDING);
        store.put(task);
        AsyncTaskSseService sse = new AsyncTaskSseService(store);

        for (int i = 0; i < 70; i++) {
            sse.onTaskEvent(new AsyncTaskEvent(task("task-1", AsyncTaskStatus.RUNNING)));
        }

        var replay = sse.eventsAfter("task-1", "0");

        assertThat(replay).hasSize(64);
        assertThat(replay.getFirst().id()).isEqualTo("7");
        assertThat(replay.getLast().id()).isEqualTo("70");
    }

    @Test
    void publicPayloadRedactsPiiAndReplacesRawFailure() {
        AsyncTask failed = new AsyncTask(
                "task-1",
                "acme",
                "alice",
                "agent.run",
                AsyncTaskStatus.FAILED,
                Map.of("email", "alice@example.com"),
                Map.of("phone", "13812345678"),
                "provider-key=must-not-leak",
                null,
                Instant.now(),
                Instant.now(),
                Instant.now());
        AsyncTaskSseService sse = new AsyncTaskSseService(
                new AsyncTaskStore(Duration.ofHours(1)));

        Object payload = sse.publicTaskPayload(failed);

        assertThat(payload.toString())
                .contains("[REDACTED-email]", "[REDACTED-phone]", "ASYNC_TASK_EXECUTION_FAILED")
                .doesNotContain("alice@example.com", "13812345678", "provider-key");
    }

    @Test
    void terminalEventsReleaseLocksEvenWithoutSubscribers() throws Exception {
        var sse = new AsyncTaskSseService(new AsyncTaskStore(Duration.ofHours(1)));
        for (int i = 0; i < 10_000; i++) {
            var done = task("done-" + i, AsyncTaskStatus.SUCCEEDED);
            var event = new AsyncTaskStreamEvent(done.taskId(), 1, "done", "SUCCEEDED", done, Instant.now(), null);
            sse.onTaskEvent(new AsyncTaskEvent(done, event));
        }
        assertThat(entries(sse, "taskLocks").size()).isZero();
    }

    @Test
    void terminalEventReleasesAllSubscribersBeforeContainerCallbacks() throws Exception {
        var store = new AsyncTaskStore(Duration.ofHours(1));
        store.put(task("one", AsyncTaskStatus.RUNNING));
        var sse = new AsyncTaskSseService(store);
        sse.subscribe("one").orElseThrow();
        sse.subscribe("one").orElseThrow();
        sse.onTaskEvent(new AsyncTaskEvent(task("one", AsyncTaskStatus.SUCCEEDED)));
        assertThat(entries(sse, "emitters")).isEmpty();
        assertThat(entries(sse, "watermarks")).isEmpty();
        assertThat(entries(sse, "taskLocks")).isEmpty();
    }

    @Test
    void reconnectReadsEveryPageAfterTheLastReceivedId() throws Exception {
        var store = new AsyncTaskStore(Duration.ofHours(1));
        store.put(task("one", AsyncTaskStatus.RUNNING));
        var cursors = new java.util.ArrayList<Long>();
        var journal = new InMemoryAsyncTaskEventJournal() {
            @Override
            public List<AsyncTaskStreamEvent> eventsAfter(String id, long cursor) {
                cursors.add(cursor);
                return super.eventsAfter(id, cursor);
            }
        };
        int size = AsyncTaskEventJournal.PAGE_SIZE;
        for (int i = 0; i < 2 * size + 4; i++) {
            journal.append("one", "e" + i, "RUNNING", Map.of(), null, Instant.now());
        }
        var sse = new AsyncTaskSseService(store, journal);
        var emitter = sse.subscribe("one", "3").orElseThrow();
        assertThat(cursors).containsExactly(3L, 3L + size, 3L + 2 * size);
        assertThat(entries(sse, "watermarks").get(emitter)).isEqualTo(2L * size + 4);
    }

    @Test
    void failedReplayReleasesSubscriptionAndLock() throws Exception {
        var store = new AsyncTaskStore(Duration.ofHours(1));
        store.put(task("one", AsyncTaskStatus.RUNNING));
        var journal = new InMemoryAsyncTaskEventJournal() {
            @Override
            public List<AsyncTaskStreamEvent> eventsAfter(String taskId, long sequence) {
                throw new IllegalStateException("journal unavailable");
            }
        };
        journal.append("one", "started", "RUNNING", Map.of(), null, Instant.now());
        var sse = new AsyncTaskSseService(store, journal);
        assertThatThrownBy(() -> sse.subscribe("one")).hasMessage("journal unavailable");
        assertThat(entries(sse, "emitters")).isEmpty();
        assertThat(entries(sse, "watermarks")).isEmpty();
        assertThat(entries(sse, "taskLocks")).isEmpty();
    }

    @Test
    void terminalPublicationDuringSubscriptionCannotLeaveAnOpenStream() throws Exception {
        var store = new AsyncTaskStore(Duration.ofHours(1));
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var journal = new InMemoryAsyncTaskEventJournal() {
            @Override
            public List<AsyncTaskStreamEvent> eventsAfter(String taskId, long sequence) {
                started.countDown();
                try {
                    assertThat(resume.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                return List.of();
            }
        };
        journal.append("one", "started", "RUNNING", Map.of(), null, Instant.now());
        var sse = new AsyncTaskSseService(store, journal);
        store.put(task("one", AsyncTaskStatus.RUNNING));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var subscribed = pool.submit(() -> sse.subscribe("one"));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            var done = task("one", AsyncTaskStatus.SUCCEEDED);
            store.put(done);
            var published = pool.submit(() -> sse.onTaskEvent(new AsyncTaskEvent(done)));
            // 同一任务等待回放，其他任务仍可独立结束。
            pool.submit(() -> sse.onTaskEvent(new AsyncTaskEvent(task("two", AsyncTaskStatus.SUCCEEDED))))
                    .get(5, TimeUnit.SECONDS);
            assertThat(published.isDone()).isFalse();
            resume.countDown();
            assertThat(subscribed.get(5, TimeUnit.SECONDS)).isPresent();
            published.get(5, TimeUnit.SECONDS);
        }
        assertThat(entries(sse, "emitters")).isEmpty();
        assertThat(entries(sse, "watermarks")).isEmpty();
        assertThat(entries(sse, "taskLocks")).isEmpty();
    }

    @Test
    void stalledHttpWriterDoesNotBlockTerminalDeliveryOrReleaseItsSlotEarly() throws Exception {
        var meters = new SimpleMeterRegistry();
        var capacity = new TaskStreamCapacity(meters, 2, 2);
        var store = new AsyncTaskStore(Duration.ofHours(1));
        store.put(task("one", AsyncTaskStatus.RUNNING));
        var service = new AsyncTaskSseService(store, (AsyncTaskEventJournal) null,
                com.lrj.platform.security.PublicPayloadRedactor.standalone(), capacity);
        var slow = service.openHttpStream().orElseThrow();
        var fast = service.openHttpStream().orElseThrow();
        assertThat(service.openHttpStream()).isEmpty();
        assertThat(meters.get("async_task_sse_rejected_total").counter().count()).isEqualTo(1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var blocked = org.mockito.Mockito.mock(SseEmitter.SseEventBuilder.class);
        org.mockito.Mockito.when(blocked.build()).thenAnswer(call -> {
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("writer timed out");
            return SseEmitter.event().data("blocked").build();
        });
        var active = meters.get("async_task_sse_active").gauge();
        try {
            service.subscribe("one", null, slow);
            slow.send(blocked);
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            slow.send(SseEmitter.event().data("queued1"));
            slow.send(SseEmitter.event().data("queued2"));
            service.subscribe("one", null, fast);
            service.onTaskEvent(new AsyncTaskEvent(task("one", AsyncTaskStatus.SUCCEEDED)));
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(3)).until(() -> active.value() == 1);
            assertThat(meters.get("async_task_sse_overflow_total").counter().count()).isEqualTo(1);
            var sent = (java.util.Set<?>) org.springframework.test.util.ReflectionTestUtils
                    .getField(fast, "earlySendAttempts");
            assertThat(sent.stream().map(item -> ((SseEmitter.DataWithMediaType) item).getData())
                    .filter(String.class::isInstance).map(Object::toString).toList())
                    .filteredOn(line -> line.contains("event:"))
                    .satisfiesExactly(first -> assertThat(first).contains("RUNNING"),
                            last -> assertThat(last).contains("SUCCEEDED"));
            assertThat(entries(service, "watermarks")).isEmpty();
        } finally {
            release.countDown();
        }
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(3)).until(() -> active.value() == 0);
        var next = service.openHttpStream().orElseThrow();
        next.complete();
        next.complete();
        assertThat(active.value()).isZero();
    }

    private static Map<?, ?> entries(AsyncTaskSseService service, String name) throws Exception {
        var field = AsyncTaskSseService.class.getDeclaredField(name);
        field.setAccessible(true);
        return (Map<?, ?>) field.get(service);
    }

    private static AsyncTask task(String taskId, AsyncTaskStatus status) {
        Instant now = Instant.now();
        return new AsyncTask(
                taskId,
                "acme",
                "alice",
                "agent.run",
                status,
                Map.of(),
                null,
                null,
                null,
                now,
                now,
                status.isTerminal() ? now : null);
    }
}
