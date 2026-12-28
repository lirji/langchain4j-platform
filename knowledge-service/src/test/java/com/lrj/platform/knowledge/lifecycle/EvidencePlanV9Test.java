package com.lrj.platform.knowledge.lifecycle;

import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.generation.GenerationSpec;
import com.lrj.platform.knowledge.ingest.job.IngestionModelWork;
import com.lrj.platform.knowledge.ingest.job.IngestionResourceProperties;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import static com.lrj.platform.knowledge.lifecycle.ParsedDocument.*;
import static org.junit.jupiter.api.Assertions.*;

class EvidencePlanV9Test {
    static final EmbeddingModel MODEL = items -> Response.from(items.stream().map(s ->
            Embedding.from(s.text().contains("库存") ? new float[]{0,1} : new float[]{1,0})).toList());
    static DocumentSplitterFactory factory(String strategy,int size,EmbeddingModel model) {
        return new DocumentSplitterFactory(strategy,"chars",size,2,50,null,"recursive",19,4,
                0,50,size,0,model);
    }
    static IngestionModelWork work() { return new IngestionModelWork(new IngestionResourceProperties(),()->{}); }
    static ChunkingPreview.Preview preview(ParsedDocument doc) {
        var limits = new DocumentParsingProperties();
        return ChunkingPreview.fromLedger(SourceLedger.build(doc,List.of(),limits),limits.getMaxResultBytes());
    }

    @Test void allStrategiesMapBackAcrossOverlapsAndDuplicateText() {
        String text = "# 章一\r\n七天内可退。定制品除外。\r\n\r\n# 章二\r\n七天内可退。库存充足。e\u0301😃";
        var input = preview(ParsedDocument.plain(text));
        for (String strategy : List.of("recursive","markdown-header","parent-child","semantic")) {
            var plan = factory(strategy,9,MODEL).plan(input,Map.of(),work());
            assertTrue(plan.chunks().size() > 3);
            boolean first=false,second=false;
            for (var chunk : plan.chunks()) {
                assertTrue(chunk.text().length() <= 9);
                var r = chunk.sources().getFirst();
                assertEquals(chunk.text(),plan.ledger().replay(r));
                first |= r.from() <= text.indexOf("七天") && r.to() > text.indexOf("七天");
                second |= r.from() <= text.lastIndexOf("七天") && r.to() > text.lastIndexOf("七天");
                if (strategy.equals("parent-child")) {
                    var parent = plan.parents().get(chunk.parent()).sources().getFirst();
                    assertTrue(parent.from() <= r.from() && parent.to() >= r.to());
                }
            }
            assertTrue(first && second);
        }
    }

    @Test void exceptionCannotDisappearAtChildBoundary() {
        var input = preview(ParsedDocument.plain("七天内可退。定制品除外。"));
        var truncated = new ChunkingPreview.Preview(input.ledger(),
                List.of(new ChunkingPreview.Group(List.of(input.groups().getFirst().required().getFirst()))),
                input.byteLimit());
        assertThrows(IllegalArgumentException.class, () -> factory("parent-child",4,MODEL).plan(truncated,Map.of(),work()));
        var plan = factory("parent-child",4,MODEL).plan(input,Map.of(),work());
        assertTrue(plan.chunks().size() >= 3);
        assertTrue(plan.select(List.of(0),12,64).isEmpty());
        assertTrue(plan.select(List.of(0),13,1).isEmpty());
        var selected = plan.select(List.of(0,1,2),13,2);
        assertEquals(1,selected.size());
        assertEquals("七天内可退。定制品除外。", selected.getFirst().required().stream()
                .map(plan.ledger()::replay).collect(Collectors.joining()));
    }

    @Test void failureDoesNotLoseOffsetsOrSwallowCancellation() {
        var input = preview(ParsedDocument.plain("甲。乙。丙。"));
        var factory = factory("semantic",4,items -> {throw new IllegalStateException("offline");});
        var plan = factory.plan(input,Map.of(),work());
        assertTrue(plan.chunks().stream().allMatch(c -> c.strategy().equals("recursive-fallback")));
        assertThrows(IllegalStateException.class, () -> factory.plan(input,Map.of(),
                new IngestionModelWork(new IngestionResourceProperties(),() -> {throw new IllegalStateException("stop");})));
    }

    @Test void codeGapsAndQuotedCellsUsePhysicalUnits() {
        String text = "x" + " ".repeat(100) + "y\r\n";
        var code = new Block(CODE,text,Location.none(),List.of(),List.of());
        var table = new Block(TABLE,"",Location.none(),List.of(),List.of(
                new Row(3,List.of("物料编码","工厂","说明")),
                new Row(8,List.of("0007","北京","a,\"b\"\n".repeat(60)))));
        var input = preview(new ParsedDocument(1,"docx",List.of(code,table),List.of()));
        var factory = factory("recursive",60,MODEL);
        assertThrows(IllegalArgumentException.class,() -> factory.plan(input,Map.of(),work()));
        var plan = factory.plan(input,Map.of(1,List.of(0,1)),work());
        assertEquals(text,plan.chunks().stream().filter(c -> c.strategy().equals("code"))
                .flatMap(c -> c.sources().stream()).map(plan.ledger()::replay).collect(Collectors.joining()));
        var last = plan.chunks().getLast();
        assertEquals("0007",plan.ledger().replay(last.sources().get(3)));
        assertEquals("北京",plan.ledger().replay(last.sources().get(4)));
        var values = plan.select(List.of(plan.chunks().size()-1),1000,16).getFirst().required();
        assertEquals("a,\"b\"\n".repeat(60),plan.ledger().replay(values.getLast()));
        factory.setMaxChunks(3);
        assertThrows(IllegalArgumentException.class,() -> factory.plan(input,Map.of(1,List.of(0,1)),work()));
    }

    @Test void repeatedSectionTitlesAndAdjacentPagesKeepPhysicalSources() {
        var a = new Block(TEXT,"规则。",Location.none(),List.of("标题"),List.of());
        var b = new Block(TEXT,"但有例外。",Location.none(),List.of("标题"),List.of());
        var title = new Block(TEXT,"标题",Location.none(),List.of("标题"),List.of());
        var page1 = new Block(PAGE,"可退。",new Location(1,0,null,null,null,null,null,null,null),List.of(),List.of());
        var page2 = new Block(PAGE,"但样品除外。",new Location(2,0,null,null,null,null,null,null,null),List.of(),List.of());
        var input = preview(new ParsedDocument(1,"pdf",List.of(a,b,title,page1,page2),List.of()));
        var plan = factory("parent-child",10,MODEL).plan(input,Map.of(),work());
        assertEquals(3,plan.parents().size());
        assertEquals(List.of(0,0,1,2,2),plan.chunks().stream().map(c->c.parent()).toList());
        assertEquals(List.of(3,4),plan.select(List.of(3),100,10).getFirst().required().stream()
                .map(SourceLedger.Range::unit).toList());
    }

    @Test void profileTracksOcrRulesAndActualFactoryButNotRuntimePaths() {
        var parser = new DocumentParsingProperties();
        var factory = factory("recursive",60,MODEL);
        var hash = "1".repeat(64);
        var space = new GenerationSpec.Space("local",hash,hash,hash,"q","d",32,true,"cosine");
        var artifacts = new GenerationSpec.Artifacts(hash,hash,hash,hash,hash,hash,hash,space);
        String original = GenerationSpec.from(factory,parser,artifacts).fingerprint();
        parser.getOcr().setExecutable("/tmp/private");
        assertEquals(original,GenerationSpec.from(factory,parser,artifacts).fingerprint());
        parser.getOcr().setMinConfidence(97);
        assertNotEquals(original,GenerationSpec.from(factory,parser,artifacts).fingerprint());
        parser.getOcr().setMinConfidence(55);
        factory.setMaxChunks(99);
        assertNotEquals(original,GenerationSpec.from(factory,parser,artifacts).fingerprint());
    }
}
