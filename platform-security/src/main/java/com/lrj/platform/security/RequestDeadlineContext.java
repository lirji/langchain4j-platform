package com.lrj.platform.security;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** 当前请求的绝对 epoch-millis deadline；只承载控制信息，不保存业务状态。 */
public final class RequestDeadlineContext {

    private static final ThreadLocal<Long> CURRENT = new ThreadLocal<>();

    private RequestDeadlineContext() {}

    public static void set(long epochMillis) {
        CURRENT.set(epochMillis);
    }

    public static Long captureRaw() {
        return CURRENT.get();
    }

    /** 恢复进入当前作用域前的快照，空值必须清除，防止复用线程串用预算。 */
    public static void restore(Long previous) {
        if (previous == null) clear(); else set(previous);
    }

    /** 在新的昂贵步骤前检查绝对截止时间，未安装请求上下文时保留原行为。 */
    public static void requireActive() {
        remainingMillis(Long.MAX_VALUE);
    }

    /** 等待时间同时受本地上限和父请求约束，过期绝不能用零表示（部分客户端把零视为无限）。 */
    public static long remainingMillis(long limit) {
        Long deadline = CURRENT.get();
        if (deadline == null) return limit;
        long now = System.currentTimeMillis();
        if (deadline <= now) throw exceeded();
        return Math.min(limit, deadline - now);
    }

    /** 中途耗尽请求预算时沿用入口过滤器的 504 状态。 */
    public static ResponseStatusException exceeded() {
        return new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "request deadline exceeded");
    }

    public static void clear() {
        CURRENT.remove();
    }
}
