package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.gateway.GatewayChatModelFactory;
import com.lrj.platform.gateway.GatewayClientProperties;
import com.lrj.platform.security.TenantContext;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.data.message.AiMessage;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import static com.lrj.platform.conversation.memory.profile.WorkspaceController.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证动态策略确实进入模型调用，并确保无权限或限流时不触发推理。 */
class StudioRuntimeTest {
    @AfterEach void clear() { TenantContext.clear(); }
    @Test void resolvesPublishedRouteAndEnforcesLimit() {
        var controller=mock(WorkspaceController.class);
        var factory=mock(GatewayChatModelFactory.class);
        var beans=new DefaultListableBeanFactory();
        var redis=mock(StringRedisTemplate.class);
        when(redis.opsForHash()).thenReturn(mock(org.springframework.data.redis.core.HashOperations.class));
        beans.registerSingleton("redis",redis);
        var studio=new StudioRuntime(controller,factory,new GatewayClientProperties(),
                beans.getBeanProvider(com.lrj.platform.conversation.KnowledgeClient.class),
                beans.getBeanProvider(dev.langchain4j.service.tool.ToolProvider.class),
                beans.getBeanProvider(StringRedisTemplate.class),"secondary");
        var journal=mock(UsageJournal.class);
        studio.setJournal(journal);
        var agent=UUID.randomUUID();
        var route=UUID.randomUUID();
        var in=new StudioRuntime.Input("test");
        assertThatThrownBy(()->studio.run(agent,in)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> studio.compareRoute(route, in)).isInstanceOf(ResponseStatusException.class);
        TenantContext.set(new TenantContext.Tenant("a","b",Set.of("agent")));
        when(controller.live(agent)).thenReturn(new View(agent.toString(),1,"agent","a",
                new Config(null,"prompt",route.toString(),null,"clock",null,null,null),"TEAM",1,false));
        when(controller.live(route)).thenReturn(new View(route.toString(),1,"route","r",
                new Config(null,null,"secondary",null,null,null,1,"gateway"),"TEAM",1,false));
        when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),anyList())).thenReturn(1L,2L);
        assertThatThrownBy(() -> studio.invokePinned(controller.live(agent),"test","app",
                Map.of(agent.toString(),1L,route.toString(),2L)))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
        var chat=mock(ChatModel.class);
        when(factory.build("secondary",0.2)).thenReturn(chat);
        when(chat.chat(any(ChatRequest.class))).thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("ok")).build());
        assertThat(studio.compareRoute(route, in).answer().reply()).isEqualTo("ok");
        when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),anyList())).thenReturn(1L,2L);
        clearInvocations(chat, factory);
        var result = studio.run(agent,in);
        assertThat(result.reply()).isEqualTo("ok");
        assertThat(result.trace()).isNotBlank();
        assertThat(result.steps()).extracting(StudioRuntime.Step::stage).containsExactly("ROUTE","TOOL_CONFIG","MODEL");
        assertThat(org.slf4j.MDC.get("workspaceTrace")).isNull();
        assertThatThrownBy(()->studio.run(agent,in)).isInstanceOf(ResponseStatusException.class);
        verify(journal).execution("a",agent.toString(),true,null,1);
        verify(journal,times(2)).execution("a",agent.toString(),false,null,0);
        verify(chat,times(1)).chat(any(ChatRequest.class));
    }
}
