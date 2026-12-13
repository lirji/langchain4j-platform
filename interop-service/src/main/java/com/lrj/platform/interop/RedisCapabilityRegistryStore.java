package com.lrj.platform.interop;

import com.lrj.platform.protocol.interop.AgentCapabilityRegistry;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

/** Redis-backed last-known-good registry shared by all interop replicas. */
public class RedisCapabilityRegistryStore implements CapabilityRegistryStore {

    // 原键仍是无过期的 v1 JSON。旁键只为完全相同的内容证明剩余有效期，旧实例改写后自动失配。
    private static final DefaultRedisScript<List> READ = new DefaultRedisScript<>("""
            local raw = redis.call('GET', KEYS[1])
            if not raw then return {} end
            local token = redis.sha1hex(raw)
            local ttl = 0
            if redis.call('GET', KEYS[2]) == token then
                ttl = math.max(0, redis.call('PTTL', KEYS[2]))
            end
            return {raw, ttl, token}
            """, List.class);
    private static final DefaultRedisScript<Long> PUBLISH = new DefaultRedisScript<>("""
            local raw = redis.call('GET', KEYS[1])
            local token = raw and redis.sha1hex(raw) or ''
            if token ~= ARGV[1] then return 0 end
            if redis.call('GET', KEYS[2]) == token and redis.call('PTTL', KEYS[2]) > 0 then return 0 end
            redis.call('SET', KEYS[1], ARGV[2])
            redis.call('SET', KEYS[2], redis.sha1hex(ARGV[2]), 'PX', ARGV[3])
            return 1
            """, Long.class);

    private final List<String> keys;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final String key;

    public RedisCapabilityRegistryStore(StringRedisTemplate redis, ObjectMapper json, String key) {
        this.redis = redis;
        this.json = json;
        this.key = key;
        // 无显式 hash tag 时用原键作为旁键的 tag，保留项目 ACL 前缀与 Redis 槽位。
        this.keys = List.of(key, key + ":fresh" + (key.contains("{") ? "" : ":{" + key + "}"));
    }

    /** 同一次 Lua 读取目录、内容指纹和剩余 TTL，损坏的 JSON 只能由后续有效发现替换。 */
    @Override
    public Snapshot snapshot() {
        List<?> result = redis.execute(READ, keys);
        if (result == null || result.isEmpty()) return new Snapshot(Optional.empty(), 0, "");
        String token = (String) result.get(2);
        try {
            var registry = json.readValue((String) result.get(0), AgentCapabilityRegistry.class);
            return new Snapshot(Optional.ofNullable(registry), (Long) result.get(1), token);
        } catch (JacksonException invalid) {
            return new Snapshot(Optional.empty(), 0, token);
        }
    }

    /** 较慢实例不能覆盖另一实例在发现期间发布的结果。 */
    @Override
    public boolean publish(Snapshot observed, AgentCapabilityRegistry registry, long ttlMillis) {
        return Long.valueOf(1).equals(redis.execute(PUBLISH, keys, observed.token(),
                json.writeValueAsString(registry), Long.toString(Math.max(1L, ttlMillis))));
    }

    @Override
    public Optional<AgentCapabilityRegistry> load() {
        String value = redis.opsForValue().get(key);
        if (value == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(json.readValue(value, AgentCapabilityRegistry.class));
        } catch (JacksonException exception) {
            throw new IllegalStateException("invalid persisted capability registry", exception);
        }
    }

    @Override
    public void save(AgentCapabilityRegistry registry) {
        try {
            redis.opsForValue().set(key, json.writeValueAsString(registry));
        } catch (JacksonException exception) {
            throw new IllegalStateException("capability registry serialization failed", exception);
        }
    }
}
