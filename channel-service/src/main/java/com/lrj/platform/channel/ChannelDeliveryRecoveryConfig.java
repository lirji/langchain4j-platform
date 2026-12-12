package com.lrj.platform.channel;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;

/** 复用共享 Kafka 死信恢复器，结果未知时跳过自动重发，交由运维核对。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "platform.eventbus", name = "enabled", havingValue = "true")
class ChannelDeliveryRecoveryConfig {
    ChannelDeliveryRecoveryConfig(DefaultErrorHandler handler) {
        handler.addNotRetryableExceptions(DeliveryReviewRequired.class);
    }
}
