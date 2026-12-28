package com.lrj.platform.knowledge.lifecycle;

import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * 持久化的 {@link DocumentRegistry}（{@code app.rag.registry.store=redis}）。
 *
 * <p>数据模型：每租户一个 Redis Hash {@code rag:docs:<tenantId>}，field=docId，value=DocumentInfo 的 JSON。
 * 天然 per-tenant 隔离（key 里带 tenantId），列表 = {@code HVALS}，详情 = {@code HGET}，删除 = {@code HDEL}。
 *
 * <p>跟持久化向量库（Milvus / PGVector）配套：重启 / 多实例后 {@code GET /rag/documents} 仍列得出
 * —— 解决"向量还在但列表空"的割裂。{@link RedisChatMemoryStore} 同款 {@link StringRedisTemplate} 思路。
 */
@Component
@ConditionalOnProperty(name = "app.rag.registry.store", havingValue = "redis")
public class RedisDocumentRegistry implements DocumentRegistry {

    private static final Logger log = LoggerFactory.getLogger(RedisDocumentRegistry.class);
    private static final String KEY_PREFIX = "rag:docs:";
    // 默认空前缀保持旧部署兼容；共享 Redis 使用项目前缀隔离持久业务键。
    @org.springframework.beans.factory.annotation.Value("${platform.redis.key-prefix:}")
    private String projectPrefix = "";

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    private final RedisDocumentPageIndex pages;
    private String generation = "";

    /** 空值不启用分页索引。所有读写实例须使用相同代号，回滚后重启索引需换代。 */
    @org.springframework.beans.factory.annotation.Value("${app.rag.registry.page-index-generation:}")
    void setPageIndexGeneration(String value) {
        if (!value.matches("[A-Za-z0-9_-]{0,64}")) throw new IllegalArgumentException("invalid page index generation");
        generation = value;
    }

    public RedisDocumentRegistry(StringRedisTemplate redis, ObjectMapper mapper) {
        this.redis = redis;
        this.pages = new RedisDocumentPageIndex(redis);
        this.mapper = mapper;
        log.info("DocumentRegistry: redis (key prefix={})", KEY_PREFIX);
    }

    private String pageKey(String tenant) {
        return projectPrefix + "rag:doc-pages:" + generation + ":" + tenant;
    }

    // 服务异常退出时自动释放。外部写入分阶段续期，不能靠超时后的旧令牌提交变更。
    private static final String WRITE_LEASE_SECONDS = "300";

    private String writeGuardKey(String tenant, String doc) {
        // 延用已有删除锁键，滚动升级时旧实例仍能识别占用。
        return projectPrefix + "rag:deleting:" + tenant.length() + ":" + tenant + ":" + doc;
    }

    private List<String> writeKeys(String tenant, String doc) {
        return generation.isEmpty() ? List.of(key(tenant), writeGuardKey(tenant, doc))
                : List.of(key(tenant), writeGuardKey(tenant, doc), pageKey(tenant));
    }

    /** 使用独立键空间，避免索引被文档维护任务当成 Hash 扫描。 */
    @Override
    public Optional<PagedDocuments> indexedPage(String tenant, int page, int size) {
        if (generation.isEmpty()) return Optional.empty();
        return Optional.of(pages.page(key(tenant), pageKey(tenant), page, size,
                () -> list(tenant), this::fromJson));
    }

    @Override
    public void put(DocumentInfo info) {
        var script = new org.springframework.data.redis.core.script.DefaultRedisScript<Long>("""
                if redis.call('EXISTS', KEYS[2]) == 1 then return 0 end
                local raw = redis.call('HGET', KEYS[1], ARGV[1])
                if raw and cjson.decode(raw).deleted == true then return 0 end
                if KEYS[3] then redis.call('UNLINK', KEYS[3]) end
                redis.call('HSET', KEYS[1], ARGV[1], ARGV[2]); return 1
                """, Long.class);
        if (!Long.valueOf(1).equals(redis.execute(script, writeKeys(info.tenantId(), info.docId()), info.docId(), toJson(info))))
            throw new IllegalStateException("document retired or busy");
    }

    /** Redis Lua 在同一原子操作中读取版本并提交；同版本返回原始 JSON，由 Java 精确核对时间和完整元数据。 */
    @Override
    public boolean commitVersion(DocumentInfo info) {
        if (info.deleted() || info.version() < 1) return false;
        var script = new DefaultRedisScript<String>("""
                if redis.call('EXISTS', KEYS[2]) == 1 then return 'rejected' end
                local raw = redis.call('HGET', KEYS[1], ARGV[1])
                local version = 0
                if raw then
                    local current = cjson.decode(raw)
                    if current.deleted == true then return 'rejected' end
                    version = tonumber(current.version)
                end
                local incoming = tonumber(ARGV[2])
                if version == incoming then return raw end
                if version + 1 ~= incoming then return 'rejected' end
                if KEYS[3] then redis.call('UNLINK', KEYS[3]) end
                redis.call('HSET', KEYS[1], ARGV[1], ARGV[3])
                return 'committed'
                """, String.class);
        String result = redis.execute(script, writeKeys(info.tenantId(), info.docId()),
                info.docId(), Integer.toString(info.version()), toJson(info));
        if (result == null || "rejected".equals(result)) return false;
        return "committed".equals(result) || info.equals(fromJson(result));
    }

    /** Lua同一原子操作保存版本墓碑；重放删除成功，但不能删除已经推进的新版本。 */
    @Override
    public boolean retireVersion(String tenantId, String docId, long expectedVersion) {
        var script = new org.springframework.data.redis.core.script.DefaultRedisScript<Long>("""
                if redis.call('EXISTS', KEYS[2]) == 1 then return 0 end
                local raw = redis.call('HGET', KEYS[1], ARGV[1])
                if not raw then return 0 end
                local current = cjson.decode(raw)
                if tonumber(current.version) ~= tonumber(ARGV[2]) then return 0 end
                current.deleted = true
                if KEYS[3] then redis.call('UNLINK', KEYS[3]) end
                redis.call('HSET', KEYS[1], ARGV[1], cjson.encode(current)); return 1
                """, Long.class);
        return Long.valueOf(1).equals(redis.execute(script, writeKeys(tenantId, docId), docId, Long.toString(expectedVersion)));
    }

    @Override
    public Optional<DocumentInfo> get(String tenantId, String docId) {
        Object json = redis.opsForHash().get(key(tenantId), docId);
        return json == null ? Optional.empty() : Optional.of(fromJson(json.toString())).filter(info -> !info.deleted());
    }

    /** 单租户 HMGET 分批读取，限制一次响应的元数据量。按返回位置对齐，空字段不能导致后续错位。 */
    @Override
    public Map<String, Integer> committedVersions(String tenantId, Set<String> docIds) {
        var ids = List.copyOf(docIds);
        var versions = new LinkedHashMap<String, Integer>();
        final int batchSize = 64;
        for (int start = 0; start < ids.size(); start += batchSize) {
            com.lrj.platform.security.RequestDeadlineContext.requireActive();
            var batch = ids.subList(start, Math.min(ids.size(), start + batchSize));
            var values = redis.<String, String>opsForHash().multiGet(key(tenantId), batch);
            if (values == null || values.size() != batch.size()) {
                throw new IllegalStateException("incomplete registry version response");
            }
            for (int i = 0; i < batch.size(); i++) {
                if (values.get(i) == null) continue;
                var info = fromJson(values.get(i));
                if (!tenantId.equals(info.tenantId()) || !batch.get(i).equals(info.docId())) {
                    throw new IllegalStateException("registry document identity mismatch");
                }
                if (!info.deleted()) versions.put(info.docId(), info.version());
            }
        }
        return versions;
    }

    /** 只扫描已授权租户的哈希，重复条目必须一致，未完整扫描绝不返回部分清单。 */
    @Override
    public List<DocumentInfo> inventory(String tenant,int limit) {
        if (limit<1 || limit>10000) throw new IllegalArgumentException("INDEX_INVENTORY_LIMIT");
        var options=org.springframework.data.redis.core.ScanOptions.scanOptions().count(128).build();
        var docs=new java.util.TreeMap<String,DocumentInfo>();
        var hash=redis.<String,String>opsForHash();
        String name=key(tenant);
        long before=hash.size(name);
        if (before>limit) throw new IllegalStateException("INDEX_INVENTORY_LIMIT");
        try(var scan=hash.scan(name,options)) {
            while (scan.hasNext()) {
                com.lrj.platform.security.RequestDeadlineContext.requireActive();
                var pair=scan.next();
                var doc=fromJson(pair.getValue());
                var prior=docs.putIfAbsent(doc.docId(),doc);
                if (docs.size()>limit || !tenant.equals(doc.tenantId()) || !pair.getKey().equals(doc.docId())
                        || prior!=null && !prior.equals(doc)) throw new IllegalStateException("INDEX_INVENTORY_CHANGED");
            }
        }
        if (before!=docs.size() || before!=hash.size(name)) throw new IllegalStateException("INDEX_INVENTORY_CHANGED");
        return List.copyOf(docs.values());
    }

    @Override
    public List<DocumentInfo> list(String tenantId) {
        List<Object> values = redis.opsForHash().values(key(tenantId));
        List<DocumentInfo> out = new ArrayList<>(values.size());
        for (Object v : values) {
            DocumentInfo info = fromJson(v.toString());
            if (!info.deleted()) out.add(info);
        }
        return out;
    }

    // 比对原始字节串，兼容历史 JSON 字段顺序和纳秒时间；不能用 Lua 浮点数比较时间。
    private static final DefaultRedisScript<Long> CLAIM = new DefaultRedisScript<>("""
            if (redis.call('HGET', KEYS[1], ARGV[1]) or '') ~= ARGV[2] then return 0 end
            if redis.call('SET', KEYS[2], ARGV[3], 'NX', 'EX', ARGV[4]) then return 1 end
            return 0
            """, Long.class);
    private static final DefaultRedisScript<Long> RENEW = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[2]) ~= ARGV[3] then return 0 end
            if (redis.call('HGET', KEYS[1], ARGV[1]) or '') ~= ARGV[2] then return 0 end
            return redis.call('EXPIRE', KEYS[2], ARGV[4])
            """, Long.class);
    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
            return 0
            """, Long.class);
    private static final DefaultRedisScript<Long> FINISH = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[2]) ~= ARGV[3] then return 0 end
            if (redis.call('HGET', KEYS[1], ARGV[1]) or '') ~= ARGV[2] then return 0 end
            if ARGV[5] == 'stage' then return redis.call('DEL', KEYS[2]) end
            if KEYS[4] then redis.call('UNLINK', KEYS[4]) end
            if ARGV[4] == '' then
                redis.call('HDEL', KEYS[3], ARGV[1])
                redis.call('HDEL', KEYS[1], ARGV[1])
            else
                redis.call('HSET', KEYS[1], ARGV[1], ARGV[4])
            end
            redis.call('DEL', KEYS[2])
            return 1
            """, Long.class);

    /** 空串代表不存在的字段，合法文档始终是非空 JSON。占用与提交都核对原始快照。 */
    @Override
    public boolean withGuard(Change change, GuardedWrite write, boolean publish) {
        return guarded(change,write,publish,change.after());
    }

    @Override
    public boolean retireIfCurrent(DocumentInfo observed, GuardedWrite beforeRetire) {
        return guarded(new Change(observed,null),beforeRetire,true,observed.tombstone());
    }

    private boolean guarded(Change change, GuardedWrite write, boolean publish, DocumentInfo result) {
        String tenant = change.target().tenantId();
        String doc = change.target().docId();
        String guard = writeGuardKey(tenant, doc);
        Object json = redis.opsForHash().get(key(tenant), doc);
        if (json == null ? change.before() != null : !fromJson(json.toString()).equals(change.before())) return false;
        String raw = json == null ? "" : json.toString();
        String replacement = result == null ? "" : toJson(result);
        String token = UUID.randomUUID().toString();
        var keys = List.of(key(tenant), guard);
        if (!Long.valueOf(1).equals(redis.execute(CLAIM, keys, doc, raw, token, WRITE_LEASE_SECONDS))) return false;
        try {
            write.run(() -> {
                if (!Long.valueOf(1).equals(redis.execute(RENEW, keys, doc, raw, token, WRITE_LEASE_SECONDS)))
                    throw new IllegalStateException("document write ownership lost");
            });
            var finishKeys = generation.isEmpty() ? List.of(key(tenant), guard, gcKey(tenant))
                    : List.of(key(tenant), guard, gcKey(tenant), pageKey(tenant));
            if (!Long.valueOf(1).equals(redis.execute(FINISH, finishKeys, doc, raw, token, replacement,
                    publish ? "publish" : "stage")))
                throw new IllegalStateException("document write could not be confirmed");
            return true;
        } catch (RuntimeException | Error failure) {
            try {
                redis.execute(RELEASE, List.of(guard), token);
            } catch (RuntimeException releaseFailure) {
                failure.addSuppressed(releaseFailure);
            }
            throw failure;
        }
    }

    /** debug-only：SCAN 出所有 {@code rag:docs:*} key。生产别频繁调（keyspace 扫描）。 */
    @Override
    public Map<String, Collection<DocumentInfo>> snapshotAll() {
        Map<String, Collection<DocumentInfo>> out = new LinkedHashMap<>();
        Set<String> keys = redis.keys(projectPrefix + KEY_PREFIX + "*");
        if (keys == null) return out;
        for (String k : keys) {
            out.put(k.substring(projectPrefix.length() + KEY_PREFIX.length()), list(k.substring(projectPrefix.length() + KEY_PREFIX.length())));
        }
        return out;
    }

    /** SCAN/HSCAN每次只发一个扫描命令；COUNT是Redis提示，返回页保留到逐条消费完毕。 */
    @Override
    public MaintenanceScan maintenanceScan(int pageSize) {
        if (pageSize < 1) throw new IllegalArgumentException("positive page size required");
        return new MaintenanceScan() {
            private String keyCursor = "0", hashCursor = "0", currentKey;
            private boolean started;
            private final java.util.ArrayDeque<String> keys = new java.util.ArrayDeque<>();
            public boolean exhausted() { return started && "0".equals(keyCursor) && keys.isEmpty() && currentKey == null; }
            public List<DocumentInfo> nextPage() {
                if (exhausted()) return List.of();
                if (currentKey == null && keys.isEmpty()) {
                    var result = scan("SCAN", keyCursor, "MATCH", projectPrefix + KEY_PREFIX + "*", "COUNT", Integer.toString(pageSize));
                    keyCursor = string(result.get(0)); started = true;
                    for (Object key : (List<?>) result.get(1)) keys.add(string(key));
                    return List.of();
                }
                if (currentKey == null) { currentKey = keys.removeFirst(); hashCursor = "0"; }
                var result = scan("HSCAN", currentKey, hashCursor, "COUNT", Integer.toString(pageSize));
                var fields = (List<?>) result.get(1);
                var page = new ArrayList<DocumentInfo>();
                for (int i = 1; i < fields.size(); i += 2) page.add(fromJson(string(fields.get(i))));
                hashCursor = string(result.get(0));
                if ("0".equals(hashCursor)) currentKey = null;
                return List.copyOf(page);
            }
        };
    }

    @Override
    public long cleanedThrough(String tenant, String doc) {
        Object value = redis.opsForHash().get(gcKey(tenant), doc);
        return value == null ? 0 : Long.parseLong(value.toString());
    }

    @Override
    public boolean markCleaned(DocumentInfo observed, long previous, long next) {
        // 旧记录可缺少 deleted，Lua 重编码也会改变字段顺序。先比较完整业务快照，
        // 再将本次读取的原文交给 Lua 原子核对，避免读后发生的变更被旧执行器覆盖。
        String docs = key(observed.tenantId());
        String raw = redis.<String, String>opsForHash().get(docs, observed.docId());
        if (raw == null || !observed.equals(fromJson(raw))) return false;
        var script = new org.springframework.data.redis.core.script.DefaultRedisScript<Long>("""
                local raw = redis.call('HGET', KEYS[1], ARGV[1])
                if not raw or raw ~= ARGV[2] then return 0 end
                local old = tonumber(redis.call('HGET', KEYS[2], ARGV[1]) or '0')
                if old ~= tonumber(ARGV[3]) or tonumber(ARGV[4]) ~= old + 1 then return 0 end
                redis.call('HSET', KEYS[2], ARGV[1], ARGV[4]); return 1
                """, Long.class);
        return Long.valueOf(1).equals(redis.execute(script, List.of(docs, gcKey(observed.tenantId())),
                observed.docId(), raw, Long.toString(previous), Long.toString(next)));
    }

    private String gcKey(String tenant) { return projectPrefix + "rag:gc:" + tenant; }
    private List<?> scan(String command, String... args) {
        // 显式MULTI结果类型保留SCAN的嵌套数组；低层execute默认字节响应会丢失游标结构。
        if ("HSCAN".equals(command)) {
            return redis.execute(new org.springframework.data.redis.core.script.DefaultRedisScript<List>(
                    "return redis.call('HSCAN', KEYS[1], ARGV[1], 'COUNT', ARGV[2])", List.class),
                    List.of(args[0]), args[1], args[3]);
        }
        return redis.execute(new org.springframework.data.redis.core.script.DefaultRedisScript<List>(
                "return redis.call('SCAN', ARGV[1], 'MATCH', ARGV[2], 'COUNT', ARGV[3])", List.class),
                List.of(), args[0], args[2], args[4]);
    }

    private static String string(Object value) {
        return value instanceof byte[] bytes ? new String(bytes, java.nio.charset.StandardCharsets.UTF_8) : value.toString();
    }

    private String key(String tenantId) {
        return projectPrefix + KEY_PREFIX + tenantId;
    }

    private String toJson(DocumentInfo info) {
        try {
            return mapper.writeValueAsString(info);
        } catch (Exception e) {
            throw new IllegalStateException("failed to serialize DocumentInfo " + info.docId(), e);
        }
    }

    private DocumentInfo fromJson(String json) {
        try {
            return mapper.readValue(json, DocumentInfo.class);
        } catch (Exception e) {
            throw new IllegalStateException("failed to deserialize DocumentInfo", e);
        }
    }
}
