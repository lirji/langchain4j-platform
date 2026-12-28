package com.lrj.platform.knowledge.controller;

import com.lrj.platform.knowledge.KnowledgeQueryService.*;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeContextTest {
    @Test void expandOncePerPartitionWithoutLeakingInternalMetadata() {
        var metadata = Map.of("parent_id","0","parent_text","规则及例外","source_page","1");
        var a = new Hit("a",1.0,"id","doc","c","0","1","规则","vector",false,metadata);
        var b = new Hit("b",0.9,"id","doc","c","1","1","例外","keyword",false,metadata);
        var c = new Hit("c",0.8,"id","doc","c","0","1","规则","vector",true,metadata);
        var result = new QueryResult("q","demo",List.of(a,b,c));
        assertThat(KnowledgeQueryController.toReply(result,false).hits()).allSatisfy(hit -> {
            assertThat(hit.contextText()).isNull();
            assertThat(hit.sourceMetadata()).containsOnlyKeys("source_page");
        });
        var hits = KnowledgeQueryController.toReply(result,true).hits();
        assertThat(hits.getFirst().text()).isEqualTo("规则");
        assertThat(hits.stream().map(h -> h.contextText()).toList()).containsExactly("规则及例外",null,"规则及例外");
    }
}
