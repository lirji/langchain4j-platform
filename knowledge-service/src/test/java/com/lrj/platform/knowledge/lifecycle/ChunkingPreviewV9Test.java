package com.lrj.platform.knowledge.lifecycle;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ChunkingPreviewV9Test {
    @Test void ruleAndExceptionAreAtomic(@TempDir Path root) {
        var limits = new DocumentParsingProperties();
        limits.setTempRoot(root);
        try (var preview = new ChunkingPreview(limits)) {
            String source = "七天内可退。定制品除外。七天内可退。";
            var result = preview.inspect(new ByteArrayInputStream(source.getBytes(StandardCharsets.UTF_8)),"a.txt");
            var first = result.resolve(0,0,13);
            assertEquals(2,first.size());
            assertEquals("定制品除外。",result.ledger().replay(first.getLast()));
            assertEquals(first,result.resolve(0,7,13));
            assertTrue(result.resolve(0,0,12).isEmpty());
            assertEquals(12,result.resolve(0,13,13).getFirst().from());
        }
    }

    @Test void csvPreservesOriginalColumnAndQuotedNewline(@TempDir Path root) {
        var limits = new DocumentParsingProperties();
        limits.setTempRoot(root);
        try (var preview = new ChunkingPreview(limits)) {
            String source = "sku,plant,comment\n0007,BJ,\"a,b\nc\"\n";
            var result = preview.inspect(new ByteArrayInputStream(source.getBytes(StandardCharsets.UTF_8)),"a.csv");
            var table = result.table(0,List.of(0,1),80,10,String::length,() -> {});
            assertEquals(1,table.fragments().size());
            assertEquals(3,table.fragments().getFirst().column());
            assertTrue(table.fragments().getFirst().rendered().contains("0007,BJ"));
            assertEquals("a,b\nc",result.ledger().text(5));
        }
    }
}
