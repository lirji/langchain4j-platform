package com.lrj.platform.knowledge.hybrid;

import com.lrj.platform.knowledge.DocumentMirror;
import com.lrj.platform.security.TenantContext;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * KeywordSearchServiceTest：验证 {@link KeywordSearchService} 基于 {@link DocumentMirror} 的关键词检索
 * 按租户与 category 隔离结果，并验证 {@link SimpleKeywordTokenizer} 对中文按二元组（bigram）切词。
 * 依赖 {@link TenantContext}，用例后在 {@code @AfterEach} 清理。
 */
class KeywordSearchServiceTest {

    private final DocumentMirror mirror = new DocumentMirror();
    private final KeywordSearchService service = new KeywordSearchService(mirror, new SimpleKeywordTokenizer());

    @Test
    void bm25PrefersRareTermsAndIgnoresOutOfScopeDocuments() {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "bm25", true);
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("chat")));
        mirror.add(List.of(segment("acme", "a", "faq", "common"),
                segment("acme", "b", "faq", "common"),
                segment("acme", "c", "faq", "rare")));
        var ids = Set.of("a", "b", "c");
        var top = service.search("common rare", 1, "faq", null, ids);
        assertThat(top.getFirst().segment().metadata().getString("docId")).isEqualTo("c");
        mirror.add(List.of(segment("acme", "hidden", "faq", "rare common"),
                segment("other", "c", "faq", "rare common")));
        assertThat(service.search("common rare", 1, "faq", null, ids)).isEqualTo(top);
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void search_isTenantAndCategoryScoped() {
        mirror.add(List.of(
                segment("acme", "doc-1", "manual", "refund keyword phoenix"),
                segment("acme", "doc-2", "faq", "refund keyword phoenix"),
                segment("globex", "doc-3", "manual", "refund keyword phoenix")));
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("chat")));

        var hits = service.search("phoenix refund", 10, "manual");

        assertThat(hits).hasSize(1);
        assertThat(hits.getFirst().segment().metadata().getString("docId")).isEqualTo("doc-1");
        assertThat(hits.getFirst().score()).isGreaterThan(0.0);
    }

    @Test
    void tokenizer_supportsChineseBigrams() {
        SimpleKeywordTokenizer tokenizer = new SimpleKeywordTokenizer();

        assertThat(tokenizer.tokenize("知识库文档")).contains("知识", "识库", "库文", "文档");
    }

    @Test
    void mixedTextKeepsChineseTermsAndProductCodes() {
        var terms = new SimpleKeywordTokenizer().tokenize("退款时限是7天，支持AB12型号");
        assertThat(terms).contains("退款", "时限", "天", "支持", "ab12", "型号", "支持ab12型号")
                .doesNotContain("是天", "持型");
    }

    @Test
    void refundPeriodOutranksSameShopAndExcludesOtherTenant() {
        mirror.add(List.of(
                segment("acme", "delivery", "manual", "测试店使用顺丰快递。"),
                segment("globex", "private", "manual", "测试店的退款时限是几天？"),
                segment("acme", "refund", "manual", "测试店的退款时限是7天，原路退回。")));
        TenantContext.set(new TenantContext.Tenant("acme", "alice", Set.of("chat")));

        assertThat(service.search("测试店的退款时限是几天？只回答数字和单位。", 3, "manual"))
                .extracting(hit -> hit.segment().metadata().getString("docId"))
                .containsExactly("refund", "delivery");
    }

    private static TextSegment segment(String tenantId, String docId, String category, String text) {
        Metadata metadata = new Metadata()
                .put("tenantId", tenantId)
                .put("docId", docId)
                .put("displayName", docId + ".md")
                .put("index", "0");
        if (category != null) {
            metadata.put("category", category);
        }
        return TextSegment.from(text, metadata);
    }

    @Test
    void boundedRankingKeepsFirstEqualScoresAndLaterBetterHit() {
        TenantContext.set(new TenantContext.Tenant("acme","alice",Set.of("chat")));
        mirror.add(java.util.stream.IntStream.range(0,1000)
                .mapToObj(i -> segment("acme","p"+i,"faq",i == 999 ? "alpha beta" : "alpha")).toList());
        mirror.add(List.of(segment("public","last","faq","alpha")));
        for (boolean bm25 : List.of(false,true)) {
            org.springframework.test.util.ReflectionTestUtils.setField(service, "bm25", bm25);
            assertThat(service.search("alpha beta",3,"faq","public"))
                    .extracting(h -> h.segment().metadata().getString("docId"))
                    .containsExactly("p999","p0","p1");
        }
    }

    @Test
    void bigramsPreserveRareHanCharacters() {
        assertThat(new SimpleKeywordTokenizer().tokenize("甲𠀀乙")).containsExactlyInAnyOrder("甲𠀀乙","甲𠀀","𠀀乙");
    }
}
