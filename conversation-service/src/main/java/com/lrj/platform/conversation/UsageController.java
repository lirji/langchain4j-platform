package com.lrj.platform.conversation;

import com.lrj.platform.metering.CostProperties;
import com.lrj.platform.metering.CostTracker;
import com.lrj.platform.metering.TokenBudgetProperties;
import com.lrj.platform.metering.TokenBudgetTracker;
import com.lrj.platform.security.TenantContext;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;
import java.util.stream.Stream;

/** 按登录租户读取当天模型计量，不向业务端暴露跨租户 Actuator 快照。 */
@RestController
public class UsageController {
    private final TokenBudgetTracker tokens;
    private final TokenBudgetProperties budget;
    private final Optional<CostTracker> costs;
    private final Optional<CostProperties> pricing;

    public UsageController(TokenBudgetTracker tokens, TokenBudgetProperties budget,
                           Optional<CostTracker> costs, Optional<CostProperties> pricing) {
        this.tokens = tokens;
        this.budget = budget;
        this.costs = costs;
        this.pricing = pricing;
    }

    /** 仅显式持有用量读取权限的用户可访问，禁止缓存租户用量。 */
    @GetMapping("/chat/usage")
    public ResponseEntity<Usage> usage() {
        var actor = TenantContext.current();
        if (!actor.hasScope("usage.read") || actor.tenantId() == null || actor.tenantId().isBlank()
                || TenantContext.ANONYMOUS.tenantId().equals(actor.tenantId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        String tenant = actor.tenantId();
        ZoneId zone = budget.getTimezone() == null || budget.getTimezone().isBlank()
                ? ZoneId.systemDefault() : ZoneId.of(budget.getTimezone());
        LocalDate day = LocalDate.now(zone);
        boolean priced = costs.isPresent() && pricing.filter(UsageController::hasRates).isPresent();
        Long used;
        Double usd;
        try {
            used = budget.isEnabled() ? tokens.reportedValue(tenant) : null;
            usd = priced ? costs.orElseThrow().reportedValue(tenant) : null;
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        // 避免跨午夜读到两个业务日的数据，或误报异常计数为正常用量。
        if (!day.equals(LocalDate.now(zone)) || (used != null && used < 0)
                || (usd != null && (!Double.isFinite(usd) || usd < 0))) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Usage(
                tenant, day, zone.getId(), used, budget.resolveDailyBudget(tenant),
                budget.isEnabled() && budget.isEnforce(), budget.getStore(), usd,
                priced ? pricing.orElseThrow().getStore() : null,
                priced ? pricing.orElseThrow().getCurrency() : null));
    }

    private static boolean hasRates(CostProperties config) {
        return config.isEnabled() && Stream.concat(Stream.of(config.getDefault()), config.getPricing().values().stream())
                .anyMatch(rate -> rate.getInput() > 0 || rate.getOutput() > 0
                        || rate.effectiveCacheRead() > 0 || rate.effectiveCacheWrite() > 0);
    }

    /** 空值表示未启用对应计量或未配置单价。 */
    public record Usage(String tenant, LocalDate day, String timezone, Long used, long budget,
                        boolean enforced, String tokenStore, Double usd, String costStore, String currency) {}
}
