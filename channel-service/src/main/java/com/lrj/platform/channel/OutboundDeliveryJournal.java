package com.lrj.platform.channel;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import com.lrj.platform.channel.mapper.OutboundDeliveryMapper;
import com.lrj.platform.channel.mapper.OutboundDeliveryMapper.Entry;
import com.lrj.platform.persistence.PlusMapperFactory;
import com.lrj.platform.protocol.channel.ChannelCallbackRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** 一条 Kafka 事件对应一次外部投递。事务外的单条 SQL 先提交占位，禁止超时接管。 */
@Component
@ConditionalOnProperty(name = "channel.delivery.enabled", havingValue = "true")
final class OutboundDeliveryJournal {
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    private final OutboundDeliveryMapper db;
    private final ChannelCallbackService callbacks;

    OutboundDeliveryJournal(DataSource source, ChannelCallbackService callbacks) {
        this.callbacks = callbacks;
        db = PlusMapperFactory.create(source, OutboundDeliveryMapper.class);
        // 缺失迁移时在开始消费前失败。
        db.find(hash(""), hash(""));
    }

    void deliver(ChannelCallbackRequest request, String tenant, String eventId, String traceId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("outbound delivery requires committed reservation");
        }
        String messageId = ChannelCallbackService.messageId(request, tenant, eventId);
        String owner = hash(tenant);
        String key = hash(owner + eventId);
        String fingerprint;
        try {
            fingerprint = hash(JSON.writeValueAsString(request));
        } catch (JacksonException ex) {
            throw new DeliveryReviewRequired("CHANNEL_DELIVERY_REJECTED");
        }
        String trace = traceId != null && traceId.matches("[a-zA-Z0-9_.:-]{1,128}") ? traceId : null;
        int attempt = reserve(owner, new Entry(key, fingerprint, messageId, trace, "SENDING", 1,
                System.currentTimeMillis()));
        if (attempt == 0) return;
        String result;
        try {
            result = callbacks.sendEvent(request, tenant, messageId);
        } catch (DeliveryReviewRequired ex) {
            finish(owner, key, attempt, "UNKNOWN");
            throw ex;
        }
        finish(owner, key, attempt, result);
    }

    private int reserve(String owner, Entry entry) {
        try {
            if (db.insert(owner, entry) != 1) throw new IllegalStateException("delivery insert failed");
            return 1;
        } catch (DuplicateKeyException duplicate) {
            Entry prior = db.find(owner, entry.deliveryKey());
            if (prior == null || !prior.payloadHash().equals(entry.payloadHash())
                    || !prior.messageId().equals(entry.messageId())) {
                throw new DeliveryReviewRequired("CHANNEL_DELIVERY_CONFLICT");
            }
            if ("SENT".equals(prior.statusCode()) || "ACCEPTED".equals(prior.statusCode())) return 0;
            if ("READY".equals(prior.statusCode()) && db.claim(owner, entry.deliveryKey(), prior.attempt(),
                    System.currentTimeMillis()) == 1) return prior.attempt() + 1;
            throw new DeliveryReviewRequired("CHANNEL_DELIVERY_UNCONFIRMED");
        }
    }

    private void finish(String owner, String key, int attempt, String status) {
        try {
            if (db.finish(owner, key, attempt, status, System.currentTimeMillis()) == 1) return;
        } catch (RuntimeException ignored) {
            // 数据库确认结果未知，保留已提交的登记，不能再触发发送。
        }
        throw new DeliveryReviewRequired("CHANNEL_CONFIRMATION_UNKNOWN");
    }

    List<Entry> list(String tenant, String status, int limit) {
        return db.list(hash(tenant), status, Math.clamp(limit, 1, 100));
    }

    boolean review(String tenant, String key, int attempt, boolean delivered, String reviewer, String evidence) {
        return db.review(hash(tenant), key, attempt, delivered ? "SENT" : "READY",
                System.currentTimeMillis(), hash(reviewer), evidence) == 1;
    }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
