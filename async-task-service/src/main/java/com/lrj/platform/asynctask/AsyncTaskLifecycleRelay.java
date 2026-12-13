package com.lrj.platform.asynctask;

import tools.jackson.databind.ObjectMapper;
import com.lrj.platform.eventbus.EventPublisher;
import com.lrj.platform.protocol.event.AsyncTaskLifecycleMessage;
import com.lrj.platform.protocol.event.EventTopics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.List;
import java.util.function.LongSupplier;
import com.lrj.platform.eventbus.OutboxLease;

/**
 * 生命周期事件 Kafka relay（A1）。定时扫 {@link AsyncTaskLifecycleOutbox} 里到期的 PENDING 行，
 * 反序列化其快照并经 {@link EventPublisher} 发往 {@link EventTopics#ASYNCTASK_LIFECYCLE}（key=tenantId），
 * 成功后标 DELIVERED；失败按退避重投、耗尽进 DEAD。
 *
 * <p>outbox 行由 {@link JdbcAsyncTaskStore#update} 在终态更新<b>同一事务</b>内原子写入，故「终态提交 ⇔ 有 PENDING 行」；
 * 本 relay 保证至少一次发布，消费侧（channel-service）按稳定 eventId 去重 → 端到端 effective exactly-once。
 * 取代了原「{@code @EventListener} 提交后直发」——那条路径在提交后崩溃会丢事件且无兜底记录。
 *
 * <p>装配：由 {@link AsyncTaskJdbcConfig} 在 {@code store=jdbc + transport=kafka} 时以 {@code @Bean} 创建。
 */
public class AsyncTaskLifecycleRelay {

    private static final Logger log = LoggerFactory.getLogger(AsyncTaskLifecycleRelay.class);

    private final AsyncTaskLifecycleOutbox outbox;
    private final EventPublisher eventPublisher;
    private final ObjectMapper mapper;
    private final AsyncTaskWebhookProperties props;

    public AsyncTaskLifecycleRelay(AsyncTaskLifecycleOutbox outbox,
                                   EventPublisher eventPublisher,
                                   ObjectMapper mapper,
                                   AsyncTaskWebhookProperties props) {
        this.outbox = outbox;
        this.eventPublisher = eventPublisher;
        this.mapper = mapper;
        this.props = props;
    }

    @Scheduled(fixedDelayString = "${app.async-task.webhook.poll-interval-ms:30000}", initialDelay = 30_000)
    public void dispatch() {
        dispatch(System::currentTimeMillis);
    }

    void dispatch(LongSupplier clock) {
        var lease = new OutboxLease("async-task-lifecycle-", props.getClaimTtl(), clock);
        List<AsyncTaskLifecycleOutbox.Row> due = outbox.claimDue(
                lease.start(),
                Math.max(1, props.getBatchSize()),
                lease.owner(),
                lease.ttl());
        if (due.isEmpty()) {
            return;
        }
        int delivered = 0, dead = 0, retried = 0, stale = 0;
        for (AsyncTaskLifecycleOutbox.Row row : due) {
            if (lease.expired() || Thread.currentThread().isInterrupted()) break;
            try {
                switch (relayOne(row, lease)) {
                    case DELIVERED -> delivered++;
                    case DEAD -> dead++;
                    case RETRY -> retried++;
                    case STALE -> stale++;
                }
            } catch (Exception e) {
                log.warn("async lifecycle relay: eventId {} 发布异常：{}", row.eventId(), e.toString());
            }
        }
        log.info("async lifecycle relay: 到期 {} 条 → delivered={} retry={} dead={} stale={}",
                due.size(), delivered, retried, dead, stale);
    }

    private Outcome relayOne(AsyncTaskLifecycleOutbox.Row row, OutboxLease lease) {
        try {
            AsyncTaskLifecycleMessage msg = mapper.readValue(row.payloadJson(), AsyncTaskLifecycleMessage.class);
            if (lease.expired()) return Outcome.STALE;
            eventPublisher.publish(EventTopics.ASYNCTASK_LIFECYCLE, row.tenantId(), msg);
            return outbox.markDelivered(row.eventId(), row.claimOwner(), lease.now())
                    ? Outcome.DELIVERED
                    : Outcome.STALE;
        } catch (Exception e) {
            long now = lease.now();
            int attemptsAfter = row.attempts() + 1;
            AsyncTaskLifecycleOutbox.Decision d = AsyncTaskLifecycleOutbox.schedule(
                    attemptsAfter, Math.max(1, props.getMaxAttempts()), now, Math.max(0, props.getBackoff().toMillis()));
            if (d.dead()) {
                return outbox.markDead(
                        row.eventId(), row.claimOwner(), attemptsAfter, e.toString(), now)
                        ? Outcome.DEAD
                        : Outcome.STALE;
            }
            return outbox.markRetry(
                    row.eventId(),
                    row.claimOwner(),
                    attemptsAfter,
                    d.nextAttemptAt(),
                    e.toString(),
                    now)
                    ? Outcome.RETRY
                    : Outcome.STALE;
        }
    }

    private enum Outcome { DELIVERED, DEAD, RETRY, STALE }
}
