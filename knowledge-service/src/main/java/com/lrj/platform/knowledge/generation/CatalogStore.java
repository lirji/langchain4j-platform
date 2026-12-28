package com.lrj.platform.knowledge.generation;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/** 单分区有界条件提交。服务层构造命令，调用者无法指定物理键或执行脚本。 */
interface CatalogStore {
    String read(String field);
    String commit(Change change);

    /** 空字符串代表字段尚不存在，写入值永远非空。回执与所有变动一起落下。 */
    record Change(String operation,String fingerprint,Map<String,String> expected,Map<String,String> updates,
                  String result) {
        public Change {
            GenerationSpec.checkDigest(fingerprint);
            expected = Map.copyOf(expected);
            updates = Map.copyOf(updates);
            // 上游请求摘要之外再绑定实际写集，避免错误复用请求号时返回他人的结果。
            var fields = new ArrayList<>(List.of(fingerprint,result));
            new java.util.TreeMap<>(updates).forEach((name,value) -> {
                fields.add(name);
                // 派生计数随其他文档登记变化，不属于请求输入。
                if (!name.startsWith("builds:")) fields.add(value);
            });
            fingerprint = GenerationSpec.hash(fields);
            if (!operation.matches("[a-zA-Z0-9_-]{1,64}") || !expected.containsKey("route")
                    || expected.size() > 32 || updates.isEmpty() || !expected.keySet().containsAll(updates.keySet())
                    || result.isBlank() || result.length() > 4096) throw new IllegalArgumentException("invalid change");
            for (var entry : expected.entrySet()) {
                String field = entry.getKey();
                if (field.startsWith("result:") || field.isBlank() || field.length() > 1024
                        || entry.getValue().length() > 65536) throw new IllegalArgumentException("invalid comparison");
            }
            for (var value : updates.values()) {
                if (value.isEmpty() || value.length() > 65536) throw new IllegalArgumentException("invalid update");
            }
        }
        String receipt() { return "result:" + operation; }
        String recorded() { return fingerprint + result; }
        String resolve(String stored) {
            if (stored == null || !stored.startsWith(fingerprint)) throw new IllegalStateException("INDEX_STATE_CONFLICT");
            return stored.substring(64);
        }
    }

    /** 同一契约供无外部依赖的单元测试使用。 */
    final class Memory implements CatalogStore {
        private final Map<String,String> state = new HashMap<>();
        public synchronized String read(String field) { return state.get(field); }
        public synchronized String commit(Change change) {
            var saved = read(change.receipt());
            if (saved != null) return change.resolve(saved);
            change.expected.forEach((key,value) -> {
                if (!Objects.equals(value,state.getOrDefault(key,""))) throw new IllegalStateException("INDEX_STATE_CONFLICT");
            });
            state.putAll(change.updates);
            state.put(change.receipt(),change.recorded());
            return change.result;
        }
    }

    /** 脚本仅比较字节，长整型纪元和序号不经过 Lua 浮点数转换。 */
    final class Redis implements CatalogStore {
        private static final DefaultRedisScript<String> APPLY = new DefaultRedisScript<>("""
                local prior = redis.call('HGET',KEYS[1],ARGV[1])
                if prior then return prior end
                local last = 3+2*tonumber(ARGV[3])
                for i=4,last,2 do
                    local current = redis.call('HGET',KEYS[1],ARGV[i]) or ''
                    if current ~= ARGV[i+1] then return '' end
                end
                redis.call('HSET',KEYS[1],ARGV[1],ARGV[2],unpack(ARGV,last+1))
                return ARGV[2]
                """,String.class);
        private final StringRedisTemplate redis;
        private final String key;

        Redis(StringRedisTemplate redis,String prefix,String partition) {
            if (!prefix.matches("[a-zA-Z0-9:_-]{0,128}") || partition.isBlank() || partition.length()>128
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(partition))
                throw new IllegalArgumentException("invalid partition");
            this.redis = redis;
            this.key = prefix + "rag:v9:{" + Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(partition.getBytes(StandardCharsets.UTF_8)) + "}:catalog";
        }
        public String read(String field) { return (String)redis.opsForHash().get(key,field); }
        public String commit(Change change) {
            var args = new ArrayList<>(List.of(change.receipt(),change.recorded(),Integer.toString(change.expected.size())));
            change.expected.forEach((key,value) -> { args.add(key); args.add(value); });
            change.updates.forEach((key,value) -> { args.add(key); args.add(value); });
            String stored = redis.execute(APPLY,List.of(key),args.toArray());
            if (stored == null) throw new IllegalStateException("INDEX_RESULT_UNKNOWN");
            return change.resolve(stored);
        }
    }
}
