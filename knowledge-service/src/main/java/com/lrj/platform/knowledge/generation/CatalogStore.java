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

    /** 领取、接管及到期判定均以目录所在节点时钟为准。 */
    default long nowMillis() { return System.currentTimeMillis(); }
    String commit(Change change);

    /** 保持字段顺序与缺失占位，批内文档和投影取同一时刻的快照。 */
    default List<String> readAll(List<String> fields) { throw new UnsupportedOperationException(); }

    /** 按请求键核对未决与已发布保留。没有可靠盘点能力时禁止断言排空。 */
    default Map<String,String> reservations() { throw new UnsupportedOperationException(); }

    /** 冻结盘点不能用增量数量代替文档全集，未实现扫描的适配器拒绝验收。 */
    default java.util.Set<String> documents() { throw new UnsupportedOperationException(); }

    /** 无序遍历可能重复，调用方只在迭代成功结束后使用结果。 */
    default void visitDocuments(java.util.function.BiConsumer<String,String> visitor) {
        documents().forEach(id->visitor.accept(id,read("doc:"+id)));
    }


    /** 空字符串代表字段尚不存在，写入值永远非空。回执与所有变动一起落下。 */
    record Change(String operation,String fingerprint,Map<String,String> expected,Map<String,String> updates,
                  String result,long expiresAt) {
        Change(String operation,String fingerprint,Map<String,String> expected,Map<String,String> updates,String result) {
            this(operation,fingerprint,expected,updates,result,0);
        }
        public Change {
            if (expiresAt<0 || expiresAt>9007199254740991L) throw new IllegalArgumentException("invalid deadline");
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
        public synchronized Map<String,String> reservations() {
            var result=new HashMap<String,String>();
            state.forEach((field,value)->{
                if (field.startsWith("admission:") && !field.equals(ManagedAdmission.PENDING)) result.put(field,value);
            });
            return Map.copyOf(result);
        }
        public synchronized java.util.Set<String> documents() {
            return state.keySet().stream().filter(k -> k.startsWith("doc:")).map(k -> k.substring(4))
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        }
        public synchronized List<String> readAll(List<String> fields) {
            return fields.stream().map(state::get).toList();
        }
        public synchronized String read(String field) { return state.get(field); }
        public synchronized String commit(Change change) {
            var saved = read(change.receipt());
            if (saved != null) return change.resolve(saved);
            if (change.expiresAt>0 && System.currentTimeMillis()>=change.expiresAt)
                throw new IllegalStateException("INDEX_LEASE_EXPIRED");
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
        private static final DefaultRedisScript<Long> NOW = new DefaultRedisScript<>("""
                local t=redis.call('TIME')
                return tonumber(t[1])*1000+math.floor(tonumber(t[2])/1000)
                """,Long.class);

        public long nowMillis() { return Objects.requireNonNull(redis.execute(NOW,List.of(key))); }

        private static final DefaultRedisScript<String> APPLY = new DefaultRedisScript<>("""
                local prior = redis.call('HGET',KEYS[1],ARGV[1])
                if prior then return prior end
                local expiry=tonumber(ARGV[4])
                if expiry>0 then
                    local t=redis.call('TIME')
                    if tonumber(t[1])*1000+math.floor(tonumber(t[2])/1000)>=expiry then return 'expired' end
                end
                local last = 4+2*tonumber(ARGV[3])
                for i=5,last,2 do
                    local current = redis.call('HGET',KEYS[1],ARGV[i]) or ''
                    if current ~= ARGV[i+1] then return '' end
                end
                redis.call('HSET',KEYS[1],ARGV[1],ARGV[2],unpack(ARGV,last+1))
                return ARGV[2]
                """,String.class);
        private final StringRedisTemplate redis;
        private final String key;

        Redis(StringRedisTemplate redis,String prefix,String partition) {
            this(redis,prefix,partition,"");
        }

        private Redis(StringRedisTemplate redis,String prefix,String partition,String suffix) {
            if (!prefix.matches("[a-zA-Z0-9:_-]{0,128}") || partition.isBlank() || partition.length()>128
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(partition))
                throw new IllegalArgumentException("invalid partition");
            this.redis = redis;
            this.key = prefix + "rag:v9:{" + Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(partition.getBytes(StandardCharsets.UTF_8)) + "}:catalog"+suffix;
        }

        /** 只导出专用目录键。演练有体积上限，避免把大租户备份装进应用堆。 */
        byte[] snapshot() {
            Long size=redis.execute(new DefaultRedisScript<>("return redis.call('MEMORY','USAGE',KEYS[1])",Long.class),List.of(key));
            if (size==null || size<=0 || size>GenerationRecovery.MAX_BYTES)
                throw new IllegalStateException("INDEX_RECOVERY_SIZE");
            return Objects.requireNonNull(redis.dump(key));
        }

        /** 随机后缀永远无法由正常路由构造。RESTORE 禁用替换，原目录和其他演练均不可覆盖。 */
        static Redis isolate(StringRedisTemplate redis,GenerationRecovery.Backup image) {
            var restored=new Redis(redis,"recovery:",image.checkpoint().source().partition(),
                    ":isolated:"+java.util.UUID.randomUUID());
            redis.restore(restored.key,image.bytes(),0,java.util.concurrent.TimeUnit.MILLISECONDS,false);
            return restored;
        }
        public Map<String,String> reservations() {
            var options=org.springframework.data.redis.core.ScanOptions.scanOptions().match("admission:*").count(128).build();
            var result=new HashMap<String,String>();
            try (var cursor=redis.<String,String>opsForHash().scan(key,options)) {
                while (cursor.hasNext()) {
                    com.lrj.platform.security.RequestDeadlineContext.requireActive();
                    var pair=cursor.next();
                    if (pair.getKey().equals(ManagedAdmission.PENDING)) continue;
                    var previous=result.putIfAbsent(pair.getKey(),pair.getValue());
                    if (previous!=null && !previous.equals(pair.getValue()) || result.size()>1000)
                        throw new IllegalStateException("INDEX_ADMISSION_AUDIT");
                }
            }
            return Map.copyOf(result);
        }
        public java.util.Set<String> documents() {
            var ids=new java.util.HashSet<String>();
            visitDocuments((id,raw)->{
                ids.add(id);
                if (ids.size()>100_000) throw new IllegalStateException("INDEX_AUDIT_LIMIT");
            });
            return java.util.Set.copyOf(ids);
        }

        /** 让构建窗口直接核对 HSCAN 返回的文档序号，不为每行单独发起读取。 */
        public void visitDocuments(java.util.function.BiConsumer<String,String> visitor) {
            var options=org.springframework.data.redis.core.ScanOptions.scanOptions().match("doc:*").count(256).build();
            try (var cursor=redis.<String,String>opsForHash().scan(key,options)) {
                while (cursor.hasNext()) {
                    com.lrj.platform.security.RequestDeadlineContext.requireActive();
                    var entry=cursor.next();
                    visitor.accept(entry.getKey().substring(4),entry.getValue());
                }
            }
        }
        public List<String> readAll(List<String> fields) {
            if (fields.isEmpty() || fields.size()>129) throw new IllegalArgumentException("INDEX_BATCH_LIMIT");
            return redis.<String,String>opsForHash().multiGet(key,fields);
        }
        public String read(String field) { return (String)redis.opsForHash().get(key,field); }
        public String commit(Change change) {
            var args = new ArrayList<>(List.of(change.receipt(),change.recorded(),Integer.toString(change.expected.size()),Long.toString(change.expiresAt)));
            change.expected.forEach((key,value) -> { args.add(key); args.add(value); });
            change.updates.forEach((key,value) -> { args.add(key); args.add(value); });
            String stored = redis.execute(APPLY,List.of(key),args.toArray());
            if (stored == null) throw new IllegalStateException("INDEX_RESULT_UNKNOWN");
            if ("expired".equals(stored)) throw new IllegalStateException("INDEX_LEASE_EXPIRED");
            return change.resolve(stored);
        }
    }
}
