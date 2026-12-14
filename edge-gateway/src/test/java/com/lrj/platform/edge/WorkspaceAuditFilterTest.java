package com.lrj.platform.edge;

import com.lrj.platform.security.WorkspaceLedger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class WorkspaceAuditFilterTest {
    @Test void scopesDailyLimitsAndExcludesAdministration() {
        var one=WorkspaceLedger.keys("t:a","b");
        var two=WorkspaceLedger.keys("t","a:b");
        assertThat(one).doesNotContainAnyElementsOf(two);
        assertThat(one.get(1)).isEqualTo(WorkspaceLedger.keys("t:a","bob").get(1));
        assertThat(one.get(2)).isNotEqualTo(WorkspaceLedger.keys("t:a","bob").get(2));
        assertThat(WorkspaceAuditFilter.metered("POST","/chat/workspace/invoke/123")).isTrue();
        assertThat(WorkspaceAuditFilter.metered("POST","/chat/workspace/keys/123")).isFalse();
        assertThat(WorkspaceAuditFilter.metered("GET","/chat")).isFalse();
        assertThat(WorkspaceAuditFilter.metered("POST","/agent/run")).isTrue();
    }
}
