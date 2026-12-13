package com.lrj.platform.eventbus;

import java.time.Duration;
import java.util.UUID;
import java.util.function.LongSupplier;

/** 单次领取的身份与有效期。领取、发送前和回写时使用同一时钟，数据库条件更新仍是最终裁决。 */
public final class OutboxLease {
    private final LongSupplier clock;
    private final long start;
    private final long ttl;
    private final String owner;

    /** 每次领取生成新身份，避免同一进程重新领取后旧调用覆盖新结果。 */
    public OutboxLease(String prefix, Duration duration, LongSupplier clock) {
        this.clock = clock;
        owner = prefix + UUID.randomUUID();
        ttl = duration == null || !duration.isPositive() ? 120_000L : Math.max(1_000L, duration.toMillis());
        start = clock.getAsLong();
    }

    public String owner() { return owner; }
    public long start() { return start; }
    public long ttl() { return ttl; }
    public long now() { return clock.getAsLong(); }

    /** 到期即停止发起新的外部调用，已发出的请求由接收方按稳定事件 ID 去重。 */
    public boolean expired() { return now() >= start + ttl; }
}
