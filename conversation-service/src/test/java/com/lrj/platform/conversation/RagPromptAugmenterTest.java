package com.lrj.platform.conversation;

import com.lrj.platform.protocol.knowledge.KnowledgeHit;
import com.lrj.platform.protocol.knowledge.KnowledgeQueryReply;
import com.lrj.platform.protocol.knowledge.KnowledgeQueryRequest;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RagPromptAugmenterTest：验证 {@link RagPromptAugmenter} 关闭时原样返回、开启时前置 {@code [Knowledge sources]}
 * 来源块并透传检索参数，以及 per-request 类目覆盖 / 空白回退配置默认类目。
 */
class RagPromptAugmenterTest {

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

        assertThat(client.request).isEqualTo(new KnowledgeQueryRequest("refund policy", 7, 0.4, "manual"));
    }

    @Test
    void perRequestCategoryOverridesConfiguredDefault() {
        CapturingKnowledgeClient client = new CapturingKnowledgeClient();
        RagPromptAugmenter augmenter = new RagPromptAugmenter(client, true, 5, 0.0, "manual", 4000);

        augmenter.contextWithHits("退款怎么审批？", "policy");

        assertThat(client.request).isEqualTo(new KnowledgeQueryRequest("退款怎么审批？", 5, 0.0, "policy"));
    }

    @Test
    void blankPerRequestCategoryFallsBackToConfiguredDefault() {
        CapturingKnowledgeClient client = new CapturingKnowledgeClient();
        RagPromptAugmenter augmenter = new RagPromptAugmenter(client, true, 5, 0.0, "manual", 4000);

        augmenter.contextWithHits("hi", "   ");

        assertThat(client.request).isEqualTo(new KnowledgeQueryRequest("hi", 5, 0.0, "manual"));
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
}
