package com.lrj.platform.conversation;

import com.lrj.platform.conversation.guardrail.ConversationGuardrail;
import com.lrj.platform.protocol.knowledge.SentenceEvidence;
import com.lrj.platform.security.TenantContext;
import dev.langchain4j.model.chat.ChatModel;
import java.net.URI;
import java.util.*;
import java.util.regex.Pattern;
import org.junit.jupiter.api.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

/** 从真实 HTTP 客户端校验服务凭据、回执复核和同步模式错误语义。 */
class SentenceChatV9Test {
    private final RestTemplate client=new RestTemplate();
    private final MockRestServiceServer server=MockRestServiceServer.createServer(client);
    private final ChatModel model=mock(ChatModel.class);
    private final String service="t".repeat(40);
    private final SentenceChat chat=new SentenceChat(client,model,new ConversationGuardrail(false,"block",true),
            service,URI.create("http://localhost:8084"),1,2048);
    private final String base="/internal/knowledge/evidence/";

    @BeforeEach void setUp() {
        TenantContext.set(new TenantContext.Tenant("A","alice",Set.of("chat")));
        when(model.chat(anyString())).thenAnswer(call -> {
            String prompt=call.getArgument(0);
            assertTrue(prompt.contains("退货"));
            assertFalse(prompt.contains(service) || prompt.contains("0".repeat(64)));
            var id=Pattern.compile("t[a-p]{32}-e1").matcher(prompt);
            assertTrue(id.find());
            return id.group();
        });
    }
    @AfterEach void reset() { TenantContext.clear(); }

    private void query() {
        var range=new SentenceEvidence.Range(0,0,2,1,null,null,null,null,null,null,null);
        var group=new SentenceEvidence.Group("g1","policy",1,List.of(new SentenceEvidence.Entry("允许",range)));
        var evidence=new SentenceEvidence("0".repeat(64),List.of(group),false);
        server.expect(requestTo(base+"query")).andExpect(header("X-Evidence-Service",service))
                .andRespond(withSuccess(new ObjectMapper().writeValueAsString(evidence),MediaType.APPLICATION_JSON));
        server.expect(requestTo(base+"verify")).andExpect(header("X-Evidence-Service",service))
                .andExpect(content().json(new ObjectMapper().writeValueAsString(evidence.proof()))).andRespond(withNoContent());
    }

    @Test void onlyReturnsVerifiedPublicCitations() {
        query();
        server.expect(requestTo(base+"verify")).andRespond(withNoContent());
        var result=chat.answer("退货",null,"chat");
        assertTrue(result.get("reply").toString().startsWith("允许[doc="));
        assertFalse(result.toString().contains("receipt"));
        server.verify();
    }

    @Test void finalDenialNeverFallsBack() {
        query();
        server.expect(requestTo(base+"verify")).andRespond(withStatus(HttpStatus.CONFLICT));
        assertEquals(409,assertThrows(ResponseStatusException.class,
                ()->chat.answer("退货",null,"test")).getStatusCode().value());
        server.verify();
    }

    @Test void explicitModeAndSecureOriginRequired() {
        assertFalse(SentenceChat.requested(Map.of(),null));
        assertTrue(SentenceChat.requested(Map.of("evidenceMode","SENTENCE_V1"),chat));
        assertThrows(ResponseStatusException.class,()->SentenceChat.requested(Map.of("evidenceMode","SENTENCE_V1"),null));
        assertThrows(ResponseStatusException.class,()->SentenceChat.requested(Map.of("evidenceMode","bad"),chat));
        assertThrows(IllegalArgumentException.class,()->new SentenceChat(client,model,null,service,
                URI.create("http://insecure.invalid"),1,200));
    }
}
