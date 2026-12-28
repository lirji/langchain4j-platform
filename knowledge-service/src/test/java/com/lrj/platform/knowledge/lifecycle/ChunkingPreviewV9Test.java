package com.lrj.platform.knowledge.lifecycle;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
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

    @Test void nativeRepeatedHeaders(@TempDir Path root) throws Exception {
        var limits = new DocumentParsingProperties();
        limits.setTempRoot(root);
        limits.getOcr().setEnabled(false);
        try (var doc = new PDDocument(); var preview = new ChunkingPreview(limits)) {
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (int page = 0; page < 2; page++) {
                var sheet = new PDPage();
                doc.addPage(sheet);
                try (var writer = new PDPageContentStream(doc,sheet)) {
                    for (int row = 0; row < 3; row++) {
                        for (int col = 0; col < 2; col++) {
                            writer.beginText();
                            writer.setFont(font,12);
                            writer.newLineAtOffset(40+col*220,(page==0 ? 90 : 750)-row*20);
                            writer.showText(row == 0 ? (col == 0 ? "No" : "Price(USD)") :
                                    col == 0 ? Integer.toString(page*2+row) : "120");
                            writer.endText();
                        }
                    }
                }
            }
            var bytes = new java.io.ByteArrayOutputStream();
            doc.save(bytes);
            var result = preview.inspect(new ByteArrayInputStream(bytes.toByteArray()),"offer.pdf");
            assertEquals(1,result.links().size());
            assertEquals(TableContinuation.Outcome.JOIN,result.links().getFirst().decision().outcome());
            assertEquals(80,result.links().getFirst().decision().score());
        }
    }
}
