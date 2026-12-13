package com.lrj.platform.knowledge.lifecycle;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/** 按 Java 排序后的序号建索引，避免浮点时间戳丢失纳秒或改变同刻 ID 次序。 */
final class RedisDocumentPageIndex {
    private static final int BATCH = 256;
    // 首成员为构建令牌或 ready，文档成员统一加前缀。总数、页码和元数据同一次读取。
    private static final DefaultRedisScript<List> READ = new DefaultRedisScript<>("""
            if not redis.call('ZSCORE', KEYS[2], 'ready') then return {} end
            local total = redis.call('ZCARD', KEYS[2]) - 1
            local size = tonumber(ARGV[2])
            local pages = math.max(1, math.ceil(total / size))
            local page = math.max(1, math.min(tonumber(ARGV[1]), pages))
            local ids = redis.call('ZRANGE', KEYS[2], (page-1)*size+1, page*size)
            local result = {total, page, pages}
            for _, member in ipairs(ids) do
                local raw = redis.call('HGET', KEYS[1], string.sub(member, 2))
                if not raw or cjson.decode(raw).deleted == true then
                    redis.call('UNLINK', KEYS[2])
                    return {}
                end
                table.insert(result, raw)
            end
            return result
            """, List.class);
    private static final DefaultRedisScript<Long> CLAIM = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
            redis.call('ZADD', KEYS[1], -1, ARGV[1])
            redis.call('EXPIRE', KEYS[1], 60)
            return 1
            """, Long.class);
    // 每批校验令牌，写入失效、过期或另一实例接管后，旧快照都不能再发布。
    private static final DefaultRedisScript<Long> APPEND = new DefaultRedisScript<>("""
            if not redis.call('ZSCORE', KEYS[1], ARGV[1]) then return 0 end
            local offset = tonumber(ARGV[2])
            for i = 4, #ARGV do
                redis.call('ZADD', KEYS[1], offset+i-4, '+' .. ARGV[i])
            end
            if ARGV[3] == '1' then
                redis.call('ZADD', KEYS[1], -1, 'ready')
                redis.call('ZREM', KEYS[1], ARGV[1])
                redis.call('EXPIRE', KEYS[1], 3600)
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;

    RedisDocumentPageIndex(StringRedisTemplate redis) {
        this.redis = redis;
    }

    PagedDocuments page(String hash, String index, int page, int size,
                        Supplier<List<DocumentInfo>> load, Function<String, DocumentInfo> decode) {
        List<?> rows = redis.execute(READ, List.of(hash, index), Integer.toString(page), Integer.toString(size));
        if (rows != null && !rows.isEmpty()) {
            List<DocumentInfo> items = new ArrayList<>(rows.size() - 3);
            for (int i = 3; i < rows.size(); i++) {
                items.add(decode.apply((String) rows.get(i)));
            }
            return new PagedDocuments(List.copyOf(items), ((Long) rows.get(1)).intValue(), size,
                    (Long) rows.get(0), ((Long) rows.get(2)).intValue());
        }
        // 先领取令牌再读 Hash。未抢到的请求仅走旧路径，不等待其他实例构建。
        String token = UUID.randomUUID().toString();
        boolean owner = Long.valueOf(1).equals(redis.execute(CLAIM, List.of(index), token));
        var all = PagedDocuments.sorted(load.get());
        if (owner) publish(index, token, all);
        return PagedDocuments.slice(all, page, size);
    }

    private void publish(String index, String token, List<DocumentInfo> all) {
        int start = 0;
        do {
            int end = Math.min(start + BATCH, all.size());
            List<String> args = new ArrayList<>(BATCH + 3);
            args.add(token);
            args.add(Integer.toString(start));
            args.add(end == all.size() ? "1" : "0");
            for (int i = start; i < end; i++) args.add(all.get(i).docId());
            if (!Long.valueOf(1).equals(redis.execute(APPEND, List.of(index), args.toArray()))) return;
            start = end;
        } while (start < all.size());
    }
}
