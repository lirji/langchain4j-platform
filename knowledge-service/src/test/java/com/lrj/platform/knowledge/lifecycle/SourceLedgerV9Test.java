package com.lrj.platform.knowledge.lifecycle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.List;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class SourceLedgerV9Test {
    private final DocumentParsingProperties limits = new DocumentParsingProperties();

    @Test void duplicateAndGraphemeBoundaries() {
        var ledger = SourceLedger.build(ParsedDocument.plain("七天内可退。七天内可退。e\u0301😃"),List.of(),limits);
        assertEquals(List.of(6,12,16),ledger.units().getFirst().ends());
        assertEquals("七天内可退。",ledger.replay(new SourceLedger.Range(0,6,12)));
        assertThrows(DocumentParsingException.class, () -> ledger.replay(new SourceLedger.Range(0,12,13)));
        assertThrows(DocumentParsingException.class, () -> ledger.replay(new SourceLedger.Range(0,14,15)));
    }

    @Test void tamperedRangesAndWrongVersionFail() {
        var doc = ParsedDocument.plain("原文。");
        var bad = new SourceLedger(2,doc,List.of(new SourceLedger.Unit(0,-1,-1,List.of(15))),List.of());
        var mapper = new ObjectMapper();
        assertThrows(DocumentParsingException.class, () -> ParsedDocumentCodec.readLedger(mapper.writeValueAsBytes(bad),limits));
        assertThrows(DocumentParsingException.class, () -> ParsedDocumentCodec.readLedger(mapper.writeValueAsBytes(doc),limits));
    }

    @Test void forkRetainsBothPages(@TempDir Path root) throws Exception {
        limits.setTempRoot(root);
        var pdf = DocumentParsingCorpus.samples().stream().filter(s -> s.id().equals("pdf-two-pages"))
                .findFirst().orElseThrow();
        try (var parser = new ForkedDocumentParser(limits)) {
            var ledger = parser.parseLedger(new ByteArrayInputStream(pdf.bytes()),pdf.filename());
            assertEquals(2,ledger.units().size());
            for (int i = 0; i < 2; i++) {
                int b = i;
                assertTrue(ledger.boxes().stream().filter(box -> box.block() == b)
                        .anyMatch(box -> ledger.text(b).substring(box.from(),box.to()).contains("PAGE_" + (b+1))));
            }
        }
    }
}
