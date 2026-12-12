package com.lrj.platform.interop.a2a;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 以旧节点的载荷回放 A2A 状态，并核对交给 Redis 脚本的版本、密文和时间。 */
class RedisA2aJsonTest {
    @Test
    @SuppressWarnings("unchecked")
    void readsOldStateAndWritesCompatibleCasArguments() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var legacy = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var now = Instant.parse("2026-01-02T03:04:05.123Z");
        var expires = Instant.now().plusSeconds(600);
        var old = record(3, now, expires);
        when(values.get("fixture:t:task")).thenReturn(legacy.writeValueAsString(old));
        var repository = new RedisA2aStateRepository(redis, JsonMapper.builder().build(), "fixture");
        assertThat(repository.get("t", "task")).contains(old);
        assertThat(repository.get("other", "task")).isEmpty();

        var payload = ArgumentCaptor.forClass(String.class);
        when(redis.execute(any(RedisScript.class), eq(List.of("fixture:t:task")),
                eq("3"), payload.capture(), anyString())).thenReturn(1L);
        var next = record(4, now, expires);
        assertThat(repository.compareAndSet(next, 3L)).isTrue();
        assertThat(legacy.readValue(payload.getValue(), A2aTaskContextRecord.class)).isEqualTo(next);
    }

    private static A2aTaskContextRecord record(long revision, Instant now, Instant expires) {
        return new A2aTaskContextRecord("v1", revision, "t", "reader", "task", "context", "chat",
                "m", null, "fixture-ciphertext", "push", now, now, expires);
    }
}
