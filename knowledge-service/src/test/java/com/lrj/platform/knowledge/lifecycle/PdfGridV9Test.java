package com.lrj.platform.knowledge.lifecycle;

import java.io.*;
import java.nio.file.Path;
import java.util.*;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static com.lrj.platform.knowledge.lifecycle.PdfBoundariesV9Test.*;

class PdfGridV9Test {
    @TempDir Path root;

    private ChunkingPreview.Preview pdf(String mode) throws Exception {
        var limits = new DocumentParsingProperties();
        limits.setTempRoot(root);
        try (var parser = new ChunkingPreview(limits);var doc = new PDDocument()) {
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            var page = new PDPage(new PDRectangle(650,850));
            page.setCropBox(new PDRectangle(30,40,560,700));
            doc.addPage(page);
            try (var s = new PDPageContentStream(doc,page)) {
                int[] x = {60,130,330,540};
                if (mode.equals("cells")) {
                    for (int r=0;r<3;r++) for (int c=0;c<3;c++) s.addRect(x[c],540-r*60,x[c+1]-x[c],60);
                    s.stroke();
                } else if (!mode.equals("free")) {
                    for (int y=420;y<=600;y+=60) {
                        s.moveTo(60,y);
                        s.lineTo(540,y);
                    }
                    for (int v:x) {
                        s.moveTo(v,420);
                        s.lineTo(v,mode.equals("broken") && v==330 ? 550 : 600);
                    }
                    s.stroke();
                }
                write(s,font,70,650,"Intro");
                for (int r=0;r<3;r++) {
                    int y=570-r*60;
                    boolean free=mode.equals("free");
                    write(s,font,70,y,r==0?"No":String.valueOf(r));
                    write(s,font,free || r==0 ? 140 : 165,y,r==0?"Description":r==1?"blue":"red");
                    if (r>0) write(s,font,(free ? 140 : 165)+(r==1?24:19),y,"valve");
                    write(s,font,free || r==0 ? 350 : 460,y,r==0?"Price(USD)":r==1?"125.00":"90.00");
                }
                write(s,font,70,390,"Terms");
            }
            var bytes = new ByteArrayOutputStream();
            doc.save(bytes);
            return parser.inspect(new ByteArrayInputStream(bytes.toByteArray()),"grid.pdf");
        }
    }

    @Test void ruledGridUsesActualCellBoundaries() throws Exception {
        for (String mode:List.of("lines","cells")) {
            var input=pdf(mode);
            var scan=input.pdfTables(()->{});
            assertEquals(1,scan.regions().size(),mode);
            assertEquals(List.of(0d,70d/480,270d/480,1d).get(1),scan.regions().getFirst().edges().get(1),.00001);
            assertRows(input);
        }
    }

    @Test void borderlessDescriptionKeepsTwoWords() throws Exception {
        assertRows(pdf("free"));
    }

    private void assertRows(ChunkingPreview.Preview input) {
        var plan=plan(input,120);
        assertEquals(List.of("pdf-prose","pdf-row","pdf-row","pdf-prose"),plan.chunks().stream().map(c->c.strategy()).toList());
        assertEquals(List.of("No","Description","Price(USD)","1","blue valve","125.00"),
                plan.chunks().get(1).sources().stream().map(input.ledger()::replay).toList());
        assertTrue(plan.chunks().get(2).text().contains("red valve"));
        assertFalse(plan.chunks().get(2).text().contains("125.00"));
    }
}
