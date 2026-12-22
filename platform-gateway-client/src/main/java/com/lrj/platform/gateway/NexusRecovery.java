package com.lrj.platform.gateway;

import java.util.OptionalLong;

/** 仅传递已由原密钥确认的用量。查到成功不代表客户端已收到答案，仍须传播原异常。 */
public final class NexusRecovery extends Exception {
    private final long tokens;

    NexusRecovery(long tokens) {
        super("已从推理网关确认用量", null, false, false);
        this.tokens = tokens;
    }

    /** SDK 可能包装底层异常。没有回执时调用方必须保留预留。 */
    public static OptionalLong usage(Throwable error) {
        for (int depth = 0; error != null && depth < 12; depth++, error = error.getCause()) {
            for (var note : error.getSuppressed()) {
                if (note instanceof NexusRecovery recovery) return OptionalLong.of(recovery.tokens);
            }
        }
        return OptionalLong.empty();
    }
}
