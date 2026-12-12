package com.lrj.platform.conversation.cache;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 滚动升级期间，两个版本必须能读对方写入的租户缓存。 */
class RedisSemanticCacheJsonTest {

    @Test
    @SuppressWarnings("unchecked")
    void readsLegacyEntryAndWritesLegacyReadableValue() throws Exception {
        var legacy = new com.fasterxml.jackson.databind.ObjectMapper();
        var entry = new SemanticCacheEntry("问题🙂", new float[]{0.25f, -0.5f}, "答复\n第二行");
        var redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hash = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hash);
        when(hash.values(endsWith("tenant9"))).thenReturn(List.of(legacy.writeValueAsString(entry)));
        var store = new RedisSemanticCacheStore(redis, JsonMapper.builder().build(), Duration.ZERO, 10);
        var hit = store.findNearest("tenant9", entry.vector()).orElseThrow();
        assertThat(hit.question()).isEqualTo(entry.question());
        assertThat(hit.reply()).isEqualTo(entry.reply());
        assertThat(hit.score()).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-6));

        store.put("tenant9", entry);
        var payload = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(redis).execute(any(RedisScript.class), anyList(), anyString(), payload.capture(),
                anyString(), eq("10"), eq("0"));
        assertThat(legacy.readValue(payload.getValue(), SemanticCacheEntry.class))
                .usingRecursiveComparison().isEqualTo(entry);
    }
}
