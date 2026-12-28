package com.lrj.platform.conversation;

import com.lrj.platform.protocol.knowledge.KnowledgeHit;
import com.lrj.platform.protocol.knowledge.KnowledgeQueryReply;
import com.lrj.platform.protocol.knowledge.KnowledgeQueryRequest;
import org.junit.jupiter.api.Test;
import com.lrj.platform.conversation.RagPromptAugmenter.Policy;
import com.lrj.platform.conversation.RagPromptAugmenter.Status;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RagPromptAugmenterTest：验证 {@link RagPromptAugmenter} 关闭时原样返回、开启时前置 {@code [Knowledge sources]}
 * 来源块并透传检索参数，以及 per-request 类目覆盖 / 空白回退配置默认类目。
 */
class RagPromptAugmenterTest {
    @Test void byteBudgetKeepsCompleteEvidenceAndCitationSet() {
        KnowledgeClient client = req -> new KnowledgeQueryReply(req.query(), "demo", List.of(
                new KnowledgeHit("a", 1.0, "large", "a", "manual", "1", "大".repeat(100), "hybrid", "tenant"),
                new KnowledgeHit("b", 0.8, "small", "b", "manual", "1", "可退货", "hybrid", "tenant")));
        var rag = new RagPromptAugmenter(client, true, 8, 0.0, "manual", 4000);
        rag.evidenceBudget(160);
        var result = rag.contextWithHits("question");
        assertThat(result.context()).contains("可退货").doesNotContain("大");
        assertThat(result.hits()).hasSize(1);
        rag.evidenceBudget(10);
        assertThat(rag.contextWithHits("question").status()).isEqualTo(Status.OVER_BUDGET);
    }


    @Test
    void disabledReturnsOriginalMessage() {
        RagPromptAugmenter augmenter = new RagPromptAugmenter(
                request -> new KnowledgeQueryReply(request.query(), "acme", List.of()),
                false,
                5,
                0.0,
                "",
                4000);

        assertThat(augmenter.augment("hello")).isEqualTo("hello");
    }

    @Test
    void enabledPrependsKnowledgeSources() {
        KnowledgeClient client = request -> new KnowledgeQueryReply(
                request.query(),
                "acme",
                List.of(new KnowledgeHit(
                        "hit-1",
                        0.9,
                        "doc-1",
                        "guide.md",
                        "manual",
                        "2",
                        "退款政策需要主管审批。",
                        "hybrid",
                        "tenant")));
        RagPromptAugmenter augmenter = new RagPromptAugmenter(client, true, 3, 0.2, "manual", 4000);

        String prompt = augmenter.augment("退款怎么审批？");

        assertThat(prompt).contains("[Knowledge sources]");
        assertThat(prompt).contains("<source id=\"guide.md#2\" type=\"hybrid\">");
        assertThat(prompt).contains("退款政策需要主管审批。");
        assertThat(prompt).contains("[User question]\n退款怎么审批？");
    }

    @Test
    void enabledPassesConfiguredRetrievalOptions() {
        CapturingKnowledgeClient client = new CapturingKnowledgeClient();
        RagPromptAugmenter augmenter = new RagPromptAugmenter(client, true, 7, 0.4, "manual", 4000);

        augmenter.augment("refund policy");

        assertThat(client.request).isEqualTo(new KnowledgeQueryRequest("refund policy", 7, 0.4, "manual", null, null, true));
    }

    @Test
    void perRequestCategoryOverridesConfiguredDefault() {
        CapturingKnowledgeClient client = new CapturingKnowledgeClient();
        RagPromptAugmenter augmenter = new RagPromptAugmenter(client, true, 5, 0.0, "manual", 4000);

        augmenter.contextWithHits("退款怎么审批？", "policy");

        assertThat(client.request).isEqualTo(new KnowledgeQueryRequest("退款怎么审批？", 5, 0.0, "policy", null, null, true));
    }

    @Test
    void blankPerRequestCategoryFallsBackToConfiguredDefault() {
        CapturingKnowledgeClient client = new CapturingKnowledgeClient();
        RagPromptAugmenter augmenter = new RagPromptAugmenter(client, true, 5, 0.0, "manual", 4000);

        augmenter.contextWithHits("hi", "   ");

        assertThat(client.request).isEqualTo(new KnowledgeQueryRequest("hi", 5, 0.0, "manual", null, null, true));
    }

    @Test
    void skipsOversizedHitsWithoutLosingLaterEvidence() {
        var longHit = hit("long", "x".repeat(4100));
        var first = hit("first", "退款需要审批。");
        var last = hit("last", "审批后到账。");
        var rag = context(4000, longHit, first, longHit, last);
        assertThat(rag.hits()).containsExactly(first, last);
        assertThat(rag.context()).contains(first.text(), last.text()).doesNotContain("long#");
    }

    @Test
    void whenNothingFitsOnlyGroundTheVisibleExcerpt() {
        var original = hit("policy", "首句。" + "😀".repeat(200) + "尾句。");
        var rag = context(256, original);
        assertThat(rag.hits()).hasSize(1);
        var excerpt = rag.hits().getFirst();
        assertThat(excerpt.text()).isEqualTo("首句。");
        assertThat(excerpt.sourceMetadata()).isEqualTo(original.sourceMetadata());
        assertThat(rag.context()).contains(excerpt.text()).doesNotContain("尾句").hasSizeLessThanOrEqualTo(256);
    }

    @Test
    void boundsEntireContextAndPreservesUnicodeAndSourceTags() {
        var rag = context(256, hit("a", "😀".repeat(200)));
        assertThat(rag.context()).hasSizeLessThanOrEqualTo(256).endsWith("</source>\n");
        assertThat(rag.hits().getFirst().text()).matches("(😀)+");
        assertThat(context(256, hit("x".repeat(300), "text")).hits()).isEmpty();
    }

    @Test
    void optionalDistinguishesTimeoutFromEmptyHitsAndPreservesWireFormat() {
        KnowledgeClient timeout = q -> {
            throw new ResourceAccessException("private details", new java.net.SocketTimeoutException());
        };
        var response = new MockHttpServletResponse();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest(), response));
        try {
            assertThat(new RagPromptAugmenter(timeout, true, 5, 0.0, "", 4000)
                    .contextWithHits("q").status()).isEqualTo(Status.TIMEOUT);
            assertThat(response.getHeader("X-Rag-Status")).isEqualTo("TIMEOUT");
            assertThat(context(4000).status()).isEqualTo(Status.NO_HITS);
            assertThat(response.getHeader("X-Rag-Status")).isEqualTo("NO_HITS");
            assertThat(context(256, hit("x".repeat(300), "a")).status()).isEqualTo(Status.OVER_BUDGET);
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    void requiredRejectsEmptyOrUnavailableEvidence() {
        var empty = new RagPromptAugmenter(q -> new KnowledgeQueryReply("q", "t", List.of()),
                true, 5, 0.0, "", 4000, Policy.REQUIRED);
        assertThatThrownBy(() -> empty.contextWithHits("q")).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("422").hasMessageContaining("RAG_NO_HITS");
        var missing = new RagPromptAugmenter(q -> null, true, 5, 0.0, "", 4000, Policy.REQUIRED);
        assertThatThrownBy(() -> missing.contextWithHits("q")).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("503").hasMessageContaining("RAG_UNAVAILABLE");
    }

    @Test
    void strictCitationsMustMatchTheActualEvidence() {
        var strict = new RagPromptAugmenter(q -> new KnowledgeQueryReply("q", "t", List.of(
                hit("oversized", "x".repeat(500)), hit("policy", "退款"))),
                true, 5, 0.0, "", 256, Policy.STRICT_CITATION).contextWithHits("q");
        strict.verifyCitations("退款 [doc=policy#1]");
        for (String invalid : List.of("无引用", "[doc=oversized#1]", "[doc=policy#1] [doc=unknown#1]",
                "[doc=policy#1] [doc=")) {
            assertThatThrownBy(() -> strict.verifyCitations(invalid)).isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("RAG_INVALID_CITATION");
        }
    }

    private static KnowledgeHit hit(String id, String text) {
        return new KnowledgeHit(id, 1.0, id, id, "policy", "1", text, "vector", "tenant", "v1",
                java.util.Map.of("page", "2"));
    }

    private static RagPromptAugmenter.RagContext context(int budget, KnowledgeHit... hits) {
        KnowledgeClient client = q -> new KnowledgeQueryReply(q.query(), "acme", List.of(hits));
        return new RagPromptAugmenter(client, true, 5, 0.0, "", budget).contextWithHits("退款");
    }

    private static class CapturingKnowledgeClient implements KnowledgeClient {
        private KnowledgeQueryRequest request;

        @Override
        public KnowledgeQueryReply query(KnowledgeQueryRequest request) {
            this.request = request;
            return new KnowledgeQueryReply(request.query(), "acme", List.of());
        }
    }

    @Test void dynamicBudgetBoundsRecallAndRejectsOversizeWithoutLookup() {
        var seen = new java.util.ArrayList<Integer>();
        var augmenter = new RagPromptAugmenter(req -> {
            seen.add(req.topK());
            return new KnowledgeQueryReply(req.query(), "t", List.of());
        }, true, 8, 0.0, "faq", 4000);
        augmenter.dynamicBudget(3073);
        augmenter.contextWithHits("问", "faq");
        augmenter.contextWithHits("问".repeat(700), "faq");
        assertThat(augmenter.contextWithHits("问".repeat(1200), "faq").status()).isEqualTo(Status.OVER_BUDGET);
        assertThat(seen).containsExactly(3, 1);
    }

    @Test void parentEvidenceKeepsOriginalChildAndDisambiguatesNames() {
        var child = new KnowledgeHit("a", 1.0, "a", "退款", "manual", "0", "七天", "hybrid", "tenant",
                "1", java.util.Map.of(), "七天，定制品除外");
        KnowledgeClient client = req -> new KnowledgeQueryReply(req.query(), "demo", List.of(child,
                new KnowledgeHit("b", 0.8, "b", "退款", "manual", "0", "其他规定", "hybrid", "public")));
        var rag = new RagPromptAugmenter(client, true, 3, 0.2, "manual", 4000);
        var result = rag.contextWithHits("question");
        assertThat(result.hits().getFirst().text()).isEqualTo("七天");
        assertThat(result.context()).contains("定制品除外", "退款#0-2");
        assertThat(com.lrj.platform.conversation.grounding.GroundingRules.renderSources(result.hits()))
                .contains("定制品除外", "退款#0-2");
    }
}
