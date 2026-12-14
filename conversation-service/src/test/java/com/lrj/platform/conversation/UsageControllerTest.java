package com.lrj.platform.conversation;

import com.lrj.platform.metering.CostProperties;
import com.lrj.platform.metering.CostTracker;
import com.lrj.platform.metering.TokenBudgetProperties;
import com.lrj.platform.metering.TokenBudgetTracker;
import com.lrj.platform.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

/** 运营查询不得读取其他租户，价格缺失与计数故障分别验证。 */
class UsageControllerTest {
    private final TokenBudgetTracker tracker = mock(TokenBudgetTracker.class);
    private final CostTracker cost = mock(CostTracker.class);
    private final CostProperties prices = new CostProperties();
    private final UsageController controller = new UsageController(tracker, new TokenBudgetProperties(),
            Optional.of(cost), Optional.of(prices));

    @AfterEach
    void clear() { TenantContext.clear(); }

    @Test
    void rejectsBeforeRead() {
        TenantContext.set(new TenantContext.Tenant("t", "u", Set.of("chat")));
        assertThat(assertThrows(ResponseStatusException.class, controller::usage).getStatusCode().value()).isEqualTo(403);
        verifyNoInteractions(tracker, cost);
    }

    @Test
    void onlyReadsCallerAndRequiresPrices() {
        TenantContext.set(new TenantContext.Tenant("t", "u", Set.of("usage.read")));
        when(tracker.reportedValue("t")).thenReturn(42L);
        var response = controller.usage();
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getBody().used()).isEqualTo(42);
        assertThat(response.getBody().usd()).isNull();
        verifyNoInteractions(cost);
        prices.setEnabled(true);
        prices.setCurrency("CNY");
        prices.getDefault().setInput(1);
        when(cost.reportedValue("t")).thenReturn(1.23);
        var priced = controller.usage().getBody();
        assertThat(priced.usd()).isEqualTo(1.23);
        assertThat(priced.currency()).isEqualTo("CNY");
        verify(tracker, never()).snapshotAll();
        verify(cost, never()).snapshotAll();
    }

    @Test
    void unavailableDoesNotReturnZero() {
        TenantContext.set(new TenantContext.Tenant("t", "u", Set.of("usage.read")));
        when(tracker.reportedValue("t")).thenThrow(new IllegalStateException());
        assertThat(assertThrows(ResponseStatusException.class, controller::usage).getStatusCode().value()).isEqualTo(503);
    }
}
