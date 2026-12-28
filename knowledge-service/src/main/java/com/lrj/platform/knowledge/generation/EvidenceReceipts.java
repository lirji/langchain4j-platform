package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.evidence.EvidenceArchive.Identity;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;

/** 独立的短期回执目录。只保留视图、投影身份、主体绑定与摘要，不保存正文或授权结论。 */
interface EvidenceReceipts {
    record Claim(Identity identity, String digest) {}
    record Snapshot(String subject, GenerationRoute.ReadView view, Map<String,Claim> claims) {
        public Snapshot { claims = Map.copyOf(claims); }
    }

    String issue(String owner, Snapshot snapshot);
    Snapshot lookup(String owner, String receipt);

    /** 每主体至多 32 份，服务端时间统一计量。读取和复核均不延长有效期。 */
    final class Redis implements EvidenceReceipts {
        private static final ObjectMapper JSON = new ObjectMapper();
        private static final SecureRandom RANDOM = new SecureRandom();
        private static final DefaultRedisScript<Long> CREATE = new DefaultRedisScript<>("""
                local t = redis.call('TIME')
                local now = tonumber(t[1])*1000 + math.floor(tonumber(t[2])/1000)
                redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
                if redis.call('ZCARD', KEYS[1]) >= 32 then return 0 end
                local saved = redis.call('SET', KEYS[2], ARGV[1], 'NX', 'EX', 180)
                if not saved then return 0 end
                redis.call('ZADD', KEYS[1], now + 180000, KEYS[2])
                redis.call('EXPIRE', KEYS[1], 181)
                return 1
                """, Long.class);
        private final StringRedisTemplate redis;
        private final String prefix;

        Redis(StringRedisTemplate redis, String prefix) {
            if (!prefix.matches("[a-zA-Z0-9:_-]{0,128}")) throw new IllegalArgumentException("invalid prefix");
            this.redis = redis;
            this.prefix = prefix + "rag:v9:receipts:";
        }

        private String base(String owner) {
            GenerationSpec.checkDigest(owner);
            return prefix + "{" + owner + "}:";
        }

        private String key(String owner, String receipt) {
            return base(owner) + GenerationSpec.hash(List.of(receipt));
        }

        /** 同一主体的限额与回执使用相同 Redis 槽。 */
        @Override public String issue(String owner, Snapshot snapshot) {
            String payload = JSON.writeValueAsString(snapshot);
            if (payload.getBytes(StandardCharsets.UTF_8).length > 32768)
                throw new IllegalStateException("EVIDENCE_RECEIPT_LIMIT");
            byte[] bytes = new byte[32];
            RANDOM.nextBytes(bytes);
            String receipt = HexFormat.of().formatHex(bytes);
            Long saved = redis.execute(CREATE, List.of(base(owner) + "live", key(owner, receipt)), payload);
            if (!Long.valueOf(1).equals(saved)) throw new IllegalStateException("EVIDENCE_RECEIPT_LIMIT");
            return receipt;
        }

        /** 不存在或过期统一交给上层拒绝。 */
        @Override public Snapshot lookup(String owner, String receipt) {
            String payload = redis.opsForValue().get(key(owner, receipt));
            return payload == null ? null : JSON.readValue(payload, Snapshot.class);
        }
    }
}
