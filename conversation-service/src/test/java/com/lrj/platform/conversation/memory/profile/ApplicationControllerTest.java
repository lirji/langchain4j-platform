package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.security.TenantContext;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.web.server.ResponseStatusException;
import java.time.Duration;
import java.util.*;
import static com.lrj.platform.conversation.memory.profile.WorkspaceController.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ApplicationControllerTest {
    @AfterEach void clear(){TenantContext.clear();}

    @Test @SuppressWarnings("unchecked")
    void rotationRejectsOldKeyAndNeverStoresPlaintext() {
        var app=UUID.randomUUID();
        var agent=UUID.randomUUID();
        var assets=mock(WorkspaceController.class);
        var studio=mock(StudioRuntime.class);
        var redis=mock(StringRedisTemplate.class);
        ValueOperations<String,String> values=mock(ValueOperations.class);
        var saved=new HashMap<String,String>();
        when(redis.opsForValue()).thenReturn(values);
        doAnswer(i->saved.put(i.getArgument(0),i.getArgument(1))).when(values).set(anyString(),anyString(),any(Duration.class));
        when(values.get(anyString())).thenAnswer(i->saved.get(i.getArgument(0)));
        var endpoint=new ApplicationController(assets,studio,redis);
        var input=new StudioRuntime.Input("test");
        var ref=new Config(null,null,agent.toString(),null,null,null,null,null);
        var selected=new View(agent.toString(),1,"agent","agent",ref,"TEAM",1,true);
        when(assets.live(app)).thenReturn(new View(app.toString(),1,"app","app",ref,"TEAM",1,true));
        when(assets.live(agent)).thenReturn(selected);
        TenantContext.set(new TenantContext.Tenant("one","user",Set.of("agent")));
        assertThatThrownBy(() -> endpoint.keyStatus(app)).isInstanceOf(ResponseStatusException.class);
        var liveApp = assets.live(app);
        when(assets.history(app,Long.MAX_VALUE)).thenReturn(List.of(liveApp));
        when(redis.getExpire(anyString())).thenReturn(3600L);
        assertThat(endpoint.keyStatus(app)).containsOnly(entry("seconds",3600L));
        var old=endpoint.rotate(app).get("secret");
        assertThat(saved).doesNotContainValue(old);
        var key=endpoint.rotate(app).get("secret");
        assertThatThrownBy(()->endpoint.invoke(app,old,input)).isInstanceOf(ResponseStatusException.class);
        endpoint.invoke(app,key,input);
        var bound = endpoint.bind(app,new ApplicationController.Binding("bob")).get("secret");
        assertThatThrownBy(()->endpoint.invoke(app,bound,input)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(()->endpoint.invoke(app,key,input)).isInstanceOf(ResponseStatusException.class);
        TenantContext.set(new TenantContext.Tenant("one","bob",Set.of("agent")));
        endpoint.invoke(app,bound,input);
        TenantContext.set(new TenantContext.Tenant("two","user",Set.of("agent")));
        assertThatThrownBy(()->endpoint.invoke(app,key,input)).isInstanceOf(ResponseStatusException.class);
        verify(studio,times(2)).invoke(selected,"test",app.toString());
    }
}
