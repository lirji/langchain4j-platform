package com.lrj.platform.conversation;

import org.junit.jupiter.api.Test;

import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

/** 常规 CI 只校验口径，不依赖本机的调度速度。 */
class ChatHttpBenchmarkTest {
    @Test
    void nearestRankUsesSuccessfulSamples() {
        long[] ns = LongStream.rangeClosed(1, 48).map(i -> i * 1_000_000).toArray();
        assertEquals(24, ChatHttpBenchmark.percentile(ns, 50));
        assertEquals(46, ChatHttpBenchmark.percentile(ns, 95));
        assertTrue(Double.isNaN(ChatHttpBenchmark.percentile(new long[0], 95)));
    }

    @Test
    void invalidResultsCannotImproveLatencyByDroppingRequests() {
        assertThrows(AssertionError.class, () -> ChatHttpBenchmark.verify(2, 1, 2, 2));
        assertThrows(AssertionError.class, () -> ChatHttpBenchmark.verify(1, 0, 0, 1));
        assertThrows(AssertionError.class, () -> ChatHttpBenchmark.verify(1, 0, 1, 2));
    }

    @Test
    void rejectsWrongEvidenceEvenWhenResponseTenantMatches() {
        var benchmark = new ChatHttpBenchmark();
        String payload = """
                {"reply":"proof-t0-0","tenantId":"t0","chatId":"c","userId":"reader"}
                """;
        assertTrue(benchmark.valid(200, payload, "t0", 0, "c"));
        assertFalse(benchmark.valid(200, payload.replace("proof-t0", "proof-t1"), "t0", 0, "c"));
        assertFalse(benchmark.valid(200, payload, "t0", 1, "c"));
        assertFalse(benchmark.valid(200, payload, "t0", 0, "other"));
        assertFalse(benchmark.valid(429, payload, "t0", 0, "c"));
        assertFalse(benchmark.valid(200, "{", "t0", 0, "c"));
        assertFalse(benchmark.valid(200, "{}", "t0", 0, "c"));
    }
}
