package com.lrj.platform.order;

import com.lrj.platform.protocol.order.OrderView;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * 订单只读查询端点。{@code GET /orders/{orderNo}} → 命中返回 {@link OrderView}，未命中 404。
 *
 * <p>只读接口不设 scope 门禁（对齐 vision/analytics 只读风格）：任何过了边缘鉴权的合法租户即可查。
 * controller 不感知租户 —— 租户隔离沿用过滤器链注入的 {@code TenantContext}，由 {@link JdbcOrderStore}
 * 在 SQL 层按 {@code tenant_id} 过滤（别的租户查同一订单号得 404）。
 */
@RestController
public class OrderController {

    private final OrderStore store;

    public OrderController(OrderStore store) {
        this.store = store;
    }

    @GetMapping("/orders/{orderNo}")
    public ResponseEntity<OrderView> getOrder(@PathVariable String orderNo) {
        // 在相同租户过滤路径测量数据库读取与映射，不暴露 SQL、订单号或租户标识。
        long start = System.nanoTime();
        var result = store.findByOrderNo(orderNo);
        String timing = String.format(java.util.Locale.ROOT, "order-store;dur=%.3f",
                (System.nanoTime() - start) / 1_000_000.0);
        return ResponseEntity.status(result.isPresent() ? 200 : 404)
                .header("Server-Timing", timing).body(result.orElse(null));
    }
}
