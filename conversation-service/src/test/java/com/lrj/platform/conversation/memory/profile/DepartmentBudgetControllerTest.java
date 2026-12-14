package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.security.TenantContext;
import com.lrj.platform.security.WorkspaceLedger;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.core.*;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DepartmentBudgetControllerTest {
    @AfterEach void clear() { TenantContext.clear(); }

    @Test void restrictsScopeAndPreventsSelfApproval() {
        var redis = mock(StringRedisTemplate.class);
        var json = new ObjectMapper();
        var api = new DepartmentBudgetController(redis,json);
        var id = UUID.randomUUID();
        var item = new DepartmentBudgetController.Pending(id.toString(),"sales","alice",0,20,Long.MAX_VALUE);
        TenantContext.set(new TenantContext.Tenant("one","alice",Set.of("agent")));
        assertThat(api.budget("").department()).isEmpty();
        assertThatThrownBy(() -> api.budget("sales")).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(api::pending).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(redis);
        HashOperations<String,Object,Object> hashes = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashes);
        when(hashes.values(WorkspaceLedger.prefix("one")+"dept-pending")).thenReturn(List.of(json.writeValueAsString(item)));
        TenantContext.set(new TenantContext.Tenant("one","alice",Set.of("role-admin")));
        assertThat(api.pending().getFirst().mine()).isTrue();
        assertThatThrownBy(() -> api.decide(id,"APPROVE")).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode().value()).isEqualTo(403));
        TenantContext.set(new TenantContext.Tenant("two","bob",Set.of("role-admin")));
        assertThat(api.pending()).isEmpty();
        TenantContext.set(new TenantContext.Tenant("one","bob",Set.of("role-admin")));
        assertThatThrownBy(() -> api.decide(id,"CANCEL")).isInstanceOf(ResponseStatusException.class);
        when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),anyList(),any(Object[].class)))
                .thenReturn(1L,0L);
        api.decide(id,"APPROVE");
        assertThatThrownBy(() -> api.decide(id,"APPROVE")).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
    }
}
