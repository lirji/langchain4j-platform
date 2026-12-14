package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.security.TenantContext;
import com.lrj.platform.security.WorkspaceLedger;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.core.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OperationsControllerTest {
    @AfterEach void clear() { TenantContext.clear(); }

    @Test void summaryReadsBeyondFirstPageAndPreservesMissingPrices() {
        var redis = mock(StringRedisTemplate.class);
        ListOperations<String,String> ops = mock(ListOperations.class);
        var json = new ObjectMapper();
        var api = new OperationsController(redis,json);
        TenantContext.set(new TenantContext.Tenant("one","user",Set.of("agent")));
        assertThatThrownBy(() -> api.summary("model",7)).isInstanceOf(ResponseStatusException.class);
        var trace = UUID.randomUUID();
        assertThatThrownBy(() -> api.trace(trace)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(redis);
        TenantContext.set(new TenantContext.Tenant("one","user",Set.of("usage.read")));
        when(redis.opsForList()).thenReturn(ops);
        var now = System.currentTimeMillis();
        var row = new WorkspaceLedger.Event(now,"user","MODEL","chat",200,10,"a",null,4L,null,null);
        var lines = new ArrayList<>(Collections.nCopies(500,json.writeValueAsString(row)));
        lines.add(json.writeValueAsString(new WorkspaceLedger.Event(now,"user","MODEL","chat",503,5,"a",null,null,null,null)));
        lines.add(json.writeValueAsString(new WorkspaceLedger.Event(0,"user","MODEL","chat",200,0,"a",null,null,null,null)));
        when(ops.range(WorkspaceLedger.prefix("one")+"events",0,9999)).thenReturn(lines);
        var total = api.summary("model",7).getFirst();
        assertThat(total.calls()).isEqualTo(501);
        assertThat(total.failures()).isOne();
        assertThat(total.measured()).isEqualTo(500);
        assertThat(total.priced()).isZero();
        lines.add(json.writeValueAsString(new WorkspaceLedger.Event(now,"user","MODEL","chat",502,1,"a",null,null,null,trace.toString())));
        lines.add(json.writeValueAsString(new WorkspaceLedger.Event(now,"user","PUT","chat",200,1,null,null,null,null,trace.toString())));
        assertThat(api.trace(trace)).extracting(WorkspaceLedger.Event::status).containsExactly(502);
        assertThatThrownBy(() -> api.summary("model",31)).isInstanceOf(ResponseStatusException.class);
    }
}
