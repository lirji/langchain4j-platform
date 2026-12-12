package com.lrj.platform.channel;

/** 投递被拒或外部副作用无法确认。仅携带稳定分类，避免在死信异常头泄露请求载荷。 */
final class DeliveryReviewRequired extends RuntimeException {
    DeliveryReviewRequired(String code) {
        super(code);
    }
}
