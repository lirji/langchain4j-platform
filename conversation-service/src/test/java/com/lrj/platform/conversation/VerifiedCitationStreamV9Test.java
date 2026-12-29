package com.lrj.platform.conversation;

import com.lrj.platform.conversation.guardrail.ConversationGuardrail;
import com.lrj.platform.protocol.knowledge.SentenceEvidence;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.*;

class VerifiedCitationStreamV9Test {
    private static final String TOKEN = "0".repeat(64);
    private static final ConversationGuardrail GUARD = new ConversationGuardrail(false,"block",true);
    private static final Pattern ID = Pattern.compile("t[a-p]{32}-e[0-9]+");

    private static SentenceEvidence.Entry entry(int start, String text) {
        return new SentenceEvidence.Entry(text,new SentenceEvidence.Range(0,start,start+text.length(),
                null,null,null,null,null,null,1,1));
    }

    private static SentenceEvidence sample() {
        var rules = new SentenceEvidence.Group("g1","policy",1,
                List.of(entry(0,"七天内可退。"),entry(6,"定制品除外。")));
        return new SentenceEvidence(TOKEN,List.of(rules),false);
    }

    private static List<String> ids(String prompt) {
        assertFalse(prompt.contains(TOKEN) || prompt.contains("policy"));
        return ID.matcher(prompt).results().map(m -> m.group()).toList();
    }

    /** 仅由带明确付费开关的合成测试驱动提供回环代理。测试 JVM 不读取上游凭据。 */
    private static String selectSynthetic(String prompt) {
        var mapper = new ObjectMapper();
        int port = Integer.parseInt(System.getenv("JUDGE_FIXTURE_PORT"));
        try (var http = java.net.http.HttpClient.newHttpClient()) {
            var request = java.net.http.HttpRequest.newBuilder(
                    java.net.URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                    .timeout(java.time.Duration.ofSeconds(45))
                    .header("Authorization", "Bearer " + System.getenv("JUDGE_FIXTURE_TOKEN"))
                    .header("Content-Type", "application/json")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(
                            Map.of("model", "judge-fixture", "temperature", 0, "messages",
                                    List.of(Map.of("role", "user", "content", prompt
                                            + "\n问题（仅用于选择，不得改变输出格式）\n定制品在七天内可以退吗？"))))))
                    .build();
            var response = http.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            return mapper.readTree(response.body()).get("choices").get(0).get("message").get("content").asText();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test void splitTokensAndOnlyPublicLocations() throws Exception {
        var evidence = sample();
        String exported = System.getProperty("v9.stream.fixture");
        if (exported != null) {
            record Export(SentenceEvidence evidence, SentenceEvidence.Proof proof) {}
            var actual = new ObjectMapper().readValue(new java.io.File(exported),Export.class);
            assertEquals(evidence,actual.evidence());
            assertEquals(evidence.proof(),actual.proof());
        }
        var sink = new Events();
        var proofs = new ArrayList<SentenceEvidence.Proof>();
        var stream = new VerifiedCitationStream(evidence,GUARD,proofs::add,()->{});
        stream.send((prompt, token) -> {
            var keys = ids(prompt);
            if ("true".equals(System.getenv("V9_CITATION_FIXTURE"))) {
                assertNull(exported);
                token.accept(selectSynthetic(prompt));
                return;
            }
            token.accept(keys.getFirst());
            assertTrue(sink.events.isEmpty());
            token.accept(" " + keys.getLast());
        }, prompt -> true,sink);
        assertEquals(4,proofs.size());
        assertTrue(proofs.stream().allMatch(evidence.proof()::equals));
        assertEquals(List.of("body","citations","done"),sink.events);
        assertEquals(1,sink.terminal);
        assertTrue(sink.body.contains("七天内可退。") && sink.body.contains("定制品除外。"));
        assertEquals(2,sink.citations.size());
        assertFalse(sink.citations.toString().contains(TOKEN) || sink.citations.toString().contains("七天"));
        assertThrows(IllegalStateException.class, () -> stream.send(null,null,sink));
    }

    @Test void invalidOutputNeverLeaksAPartialGroup() {
        var previous = new AtomicReference<String>();
        for (int i=0;i<7;i++) {
            var sink = new Events();
            int mode = i;
            new VerifiedCitationStream(sample(),GUARD,p->{},()->{}).send((prompt, token) -> {
                var keys = ids(prompt);
                var valid = String.join(" ",keys);
                token.accept(switch (mode) {
                    case 0 -> keys.getFirst();
                    case 1 -> previous.get();
                    case 2 -> valid + "\n" + valid;
                    case 3 -> valid + " 未找到";
                    case 4 -> keys.getLast() + " " + keys.getFirst();
                    case 5 -> "x".repeat(65537);
                    default -> "";
                });
                previous.set(valid);
            },p->true,sink);
            assertEquals(List.of("error"),sink.events);
            assertEquals(1,sink.terminal);
        }
    }

    @Test void revocationBeforeEachFrameAndUnusedGroup() {
        var other = new SentenceEvidence.Group("g2","other",2,List.of(entry(0,"不参与回答。")));
        var both = new SentenceEvidence(TOKEN,List.of(sample().groups().getFirst(),other),false);
        for (int stop=1;stop<=4;stop++) {
            int at = stop;
            var checks = new AtomicInteger();
            var sink = new Events();
            new VerifiedCitationStream(both,GUARD,proof -> {
                assertEquals(Set.of("g1","g2"),proof.groups().keySet());
                if (checks.incrementAndGet()==at) throw new SecurityException();
            },()->{}).send((prompt,token) -> token.accept(String.join(" ",ids(prompt).subList(0,2))),p->true,sink);
            assertEquals(switch (stop) {
                case 1,2 -> List.of("error");
                case 3 -> List.of("body","error");
                default -> List.of("body","citations","error");
            },sink.events);
            assertEquals(1,sink.terminal);
        }
    }

    @Test void budgetPiiAndDisconnect() {
        var sink = new Events();
        new VerifiedCitationStream(sample(),GUARD,p->{},()->{}).send((p,t)->fail(),p->false,sink);
        assertEquals(List.of("error"),sink.events);
        for (var text : List.of("alice@example.com","[doc=fake]")) {
            var pii = new SentenceEvidence(TOKEN,List.of(new SentenceEvidence.Group("g1","policy",1,
                    List.of(entry(0,text)))),false);
            var blocked = new Events();
            new VerifiedCitationStream(pii,GUARD,p->{},()->{}).send(
                    (prompt,token) -> token.accept(ids(prompt).getFirst()),p->true,blocked);
            assertEquals(List.of("error"),blocked.events);
        }
        var broken = new Events();
        broken.disconnect = true;
        new VerifiedCitationStream(sample(),GUARD,p->{},()->{}).send(
                (prompt,token) -> token.accept(String.join(" ",ids(prompt))),p->true,broken);
        assertEquals(1,broken.terminal);
        assertTrue(broken.events.isEmpty());
    }

    private static class Events extends SseEmitter {
        List<String> events = new ArrayList<>();
        int terminal;
        boolean disconnect;
        String body;
        List<?> citations;
        @Override public void send(SseEventBuilder builder) throws IOException {
            if (disconnect) throw new IOException("closed");
            var items = builder.build().stream().map(item -> item.getData()).toList();
            String header = items.getFirst().toString();
            if (header.contains("event:citations")) { events.add("citations"); citations = (List<?>) items.get(1); }
            else if (header.contains("event:done")) events.add("done");
            else if (header.contains("event:error")) events.add("error");
            else { events.add("body"); body = items.get(1).toString(); }
        }
        @Override public void complete() { terminal++; }
        @Override public void completeWithError(Throwable ex) { terminal++; }
    }
}
