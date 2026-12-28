package com.lrj.platform.knowledge.lifecycle;

import java.io.*;
import java.nio.file.Path;
import java.util.List;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PdfGeometryV9Test {
    @Test void croppedPagesRotateExactlyOnce(@TempDir Path root) throws Exception {
        var out = new ByteArrayOutputStream();
        try (var doc = new PDDocument()) {
            for (int angle : List.of(0,90,180,270)) {
                var page = new PDPage(new PDRectangle(600,800));
                page.setCropBox(new PDRectangle(70,80,400,600));
                page.setRotation(angle);
                doc.addPage(page);
                try (var writer = new PDPageContentStream(doc,page)) {
                    writer.beginText();
                    writer.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA),12);
                    writer.newLineAtOffset(170,500);
                    writer.showText("ABC");
                    writer.endText();
                }
            }
            doc.save(out);
        }
        var limits = new DocumentParsingProperties();
        limits.setTempRoot(root);
        try (var parser = new ForkedDocumentParser(limits)) {
            var ledger = parser.parseLedger(new ByteArrayInputStream(out.toByteArray()),"crop.pdf");
            assertEquals(4,ledger.boxes().size());
            var a = ledger.boxes().getFirst();
            assertEquals(.25,a.left(),1e-5);
            assertEquals(.30,a.bottom(),1e-5);
            double[][] expected = {{a.left(),a.top(),a.right(),a.bottom()},
                    {1-a.bottom(),a.left(),1-a.top(),a.right()},
                    {1-a.right(),1-a.bottom(),1-a.left(),1-a.top()},
                    {a.top(),1-a.right(),a.bottom(),1-a.left()}};
            for (int i=0; i<4; i++) {
                var b = ledger.boxes().get(i);
                assertEquals(i,b.block());
                assertEquals("ABC",ledger.text(i).substring(b.from(),b.to()));
                assertArrayEquals(expected[i],new double[]{b.left(),b.top(),b.right(),b.bottom()},1e-5);
            }
        }
    }

    private static final String HEADER = "level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n";
    private static final String FIRST = "5\t1\t2\t3\t1\t1\t10\t20\t30\t40\t89\t12.00\n";
    private static final String SECOND = "5\t1\t2\t3\t1\t2\t60\t20\t30\t40\t95\t12.00\n";

    @Test void tsvWordBoundariesAndLimits(@TempDir Path root) throws Exception {
        var tsv = java.nio.file.Files.writeString(root.resolve("a.tsv"),HEADER+FIRST+SECOND);
        var result = TesseractOcrEngine.readResult(tsv,100,200,2);
        assertEquals("12.00 12.00",result.text());
        var a = result.boxes().getFirst();
        assertEquals(new SourceLedger.Box(0,0,5,.1,.1,.4,.3,new SourceLedger.OcrWord(2,3,1,1,89)),a);
        assertTrue(a.ocr().requiresReview());
        assertFalse(result.boxes().getLast().ocr().requiresReview());
        assertEquals(6,result.boxes().getLast().from());
        assertThrows(DocumentParsingException.class,()->TesseractOcrEngine.readResult(tsv,100,200,1));
        for (String x : List.of("-1","99","2147483647","bad")) {
            java.nio.file.Files.writeString(tsv,HEADER+FIRST.replace("\t10\t","\t"+x+"\t"));
            assertThrows(DocumentParsingException.class,()->TesseractOcrEngine.readResult(tsv,100,200,2));
        }
    }

    @Test void isolatedOcrAndNativeDuplicateValues(@TempDir Path root) throws Exception {
        var engine = java.nio.file.Files.writeString(root.resolve("fixture.sh"),
                "#!/bin/sh\nif [ \"$1\" = --list-langs ]; then printf 'eng\\nchi_sim\\nosd\\n'; exit 0; fi\n"
                +"cat > \"$2.tsv\" <<'END'\n"+HEADER+FIRST+SECOND+"END\n");
        java.nio.file.Files.setPosixFilePermissions(engine,java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        var out = new ByteArrayOutputStream();
        try (var doc = new PDDocument()) {
            for (int i=0; i<2; i++) {
                var page = new PDPage(new PDRectangle(200,200));
                doc.addPage(page);
                try (var writer = new PDPageContentStream(doc,page)) {
                    var raster = new java.awt.image.BufferedImage(20,20,java.awt.image.BufferedImage.TYPE_INT_RGB);
                    writer.drawImage(org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(doc,raster),0,0,200,200);
                    if (i==1) {
                        writer.beginText();
                        writer.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA),12);
                        writer.newLineAtOffset(20,30);
                        writer.showText("12.00 12.00");
                        writer.endText();
                    }
                }
            }
            doc.save(out);
        }
        var limits = new DocumentParsingProperties();
        limits.setTempRoot(root.resolve("fork"));
        limits.getOcr().setExecutable(engine.toString());
        limits.getOcr().setEnabled(true);
        try (var parser = new ChunkingPreview(limits)) {
            var input = parser.inspect(new ByteArrayInputStream(out.toByteArray()),"layers.pdf");
            var ledger = input.ledger();
            assertEquals(PdfPageOcr.OCR,ledger.document().blocks().get(0).location().extractionMethod());
            assertEquals(PdfPageOcr.MIXED,ledger.document().blocks().get(1).location().extractionMethod());
            assertEquals(4,ledger.boxes().stream().filter(b -> b.ocr()!=null).count());
            assertTrue(ledger.boxes().stream().anyMatch(b -> b.block()==1 && b.ocr()==null));
            assertEquals(4,ledger.text(1).split("12[.]00",-1).length-1);
            for (var box : ledger.boxes()) {
                if (box.ocr()!=null) assertEquals("12.00",ledger.text(box.block()).substring(box.from(),box.to()));
            }
            assertTrue(input.layout(0).requiresReview());
            assertEquals(2,input.layout(0).words().size());
            assertTrue(input.layout(1).requiresReview());
            assertTrue(input.links().isEmpty());
        }
    }

    @Test void preserveConflictsAndNeverDeduplicateAcrossColumns() {
        var nativeWord = new SourceLedger.Box(0,0,5,.1,.1,.3,.2);
        var ocr = new SourceLedger.OcrWord(1,1,1,1,99);
        var other = new SourceLedger.Box(0,6,11,.6,.1,.8,.2,ocr);
        var same = new SourceLedger.Box(0,6,11,.1,.1,.3,.2,ocr);
        var duplicate = PdfWordLayout.resolve("12.00 12.00",List.of(nativeWord,same));
        assertEquals(List.of(nativeWord),duplicate.words());
        assertEquals(same,duplicate.matches().getFirst().recognized());
        assertFalse(duplicate.requiresReview());
        var separated = PdfWordLayout.resolve("12.00 12.00",List.of(nativeWord,other));
        assertEquals(2,separated.words().size());
        assertTrue(separated.matches().isEmpty());
        var conflict = PdfWordLayout.resolve("12.00 12000",List.of(nativeWord,same));
        assertTrue(conflict.requiresReview());
        assertTrue(conflict.matches().getFirst().conflict());
        assertEquals(2,conflict.words().size());
        var third = new SourceLedger.Box(0,12,17,.1,.1,.3,.2,ocr);
        var ambiguous = PdfWordLayout.resolve("12.00 12.00 12.00",List.of(nativeWord,same,third));
        assertEquals(3,ambiguous.words().size());
        assertTrue(ambiguous.requiresReview());
        assertTrue(PdfWordLayout.resolve("12.00",java.util.Collections.nCopies(8193,nativeWord)).limited());
        assertTrue(PdfWordLayout.resolve("12.00 99",List.of(nativeWord)).requiresReview());
    }
}
