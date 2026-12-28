package com.lrj.platform.knowledge.lifecycle;

import com.lrj.platform.knowledge.evidence.EvidenceArchive;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static com.lrj.platform.knowledge.lifecycle.PdfBoundariesV9Test.*;
import static org.junit.jupiter.api.Assertions.*;

class PdfCellSpansV9Test {
    @TempDir Path root;

    private ChunkingPreview.Preview fixture(String mode) throws Exception {
        var limits=new DocumentParsingProperties();
        limits.setTempRoot(root);
        try (var parser=new ChunkingPreview(limits);var doc=new PDDocument()) {
            var page=new PDPage();
            doc.addPage(page);
            var font=new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            boolean multi=!mode.equals("plain");
            try (var s=new PDPageContentStream(doc,page)) {
                for (int x:new int[]{40,100,200,400,560}) {
                    s.moveTo(x,mode.equals("ell") && x==400 ? 480 : 420);
                    s.lineTo(x,multi && x==400 ? 600 : multi ? 660 : 600);
                }
                for (int y:new int[]{420,480,540,600}) {
                    if (multi && y==480) {
                        s.moveTo(40,y);s.lineTo(100,y);
                        s.moveTo(mode.equals("ell") ? 400 : 200,y);s.lineTo(560,y);
                    } else {
                        s.moveTo(multi && y==600 ? 200 : 40,y);s.lineTo(560,y);
                    }
                }
                if (multi) { s.moveTo(40,660);s.lineTo(560,660); }
                s.stroke();
                if (mode.startsWith("nested")) {
                    for (int x:new int[]{240,300,360}) { s.moveTo(x,425);s.lineTo(x,470); }
                    for (int y:new int[]{425,440,455,470}) { s.moveTo(240,y);s.lineTo(360,y); }
                    s.stroke();
                    if (!mode.equals("nested")) {
                        write(s,font,245,458,"No");
                        write(s,font,305,458,"Part");
                        write(s,font,245,443,"1");
                        write(s,font,305,443,"A");
                        write(s,font,245,428,mode.equals("nested-bad")?"3":"2");
                        write(s,font,305,428,"B");
                    }
                }
                write(s,font,50,570,"No");
                write(s,font,110,570,mode.equals("price")?"Amount":"Category");
                if (multi) write(s,font,260,635,"Offer");
                write(s,font,215,570,"Description");
                write(s,font,410,570,"Price(USD)");
                write(s,font,50,520,"1");
                write(s,font,110,520,"Valve");
                write(s,font,215,520,"Blue");
                write(s,font,410,520,"125.00");
                write(s,font,mode.equals("numeric") ? 410 : 215,500,mode.equals("numeric") ? "999" : "stainless steel");
                write(s,font,50,460,"2");
                if (!multi || mode.equals("conflict")) write(s,font,110,460,"Pipe");
                write(s,font,215,460,"Red");
                write(s,font,410,460,"90.00");
            }
            var bytes=new ByteArrayOutputStream();
            doc.save(bytes);
            return parser.inspect(new ByteArrayInputStream(bytes.toByteArray()),"spans.pdf");
        }
    }

    @Test void interleavedDescriptionNeverAbsorbsPrice() throws Exception {
        var input=fixture("plain");
        var plan=plan(input,180);
        assertEquals(2,plan.chunks().size());
        assertEquals(List.of("No","Category","Description","Price(USD)","1","Valve","Blue","stainless steel","125.00"),
                plan.chunks().getFirst().sources().stream().map(input.ledger()::replay).toList());
        assertTrue(plan.chunks().getFirst().text().contains("Blue stainless steel\t125.00"));
        assertFalse(plan.chunks().getLast().text().contains("stainless"));
    }

    @Test void actualRectanglesRecoverPathsAndSharedCategory() throws Exception {
        var input=fixture("merged");
        var scan=input.pdfTables(()->{});
        assertEquals(1,scan.regions().size());
        assertEquals(List.of("No","Category","Offer / Description","Offer / Price(USD)"),scan.regions().getFirst().header());
        var plan=plan(input,180);
        assertEquals(2,plan.chunks().size());
        assertEquals(List.of("No","Category","Offer","Description","Price(USD)","2","Valve","Red","90.00"),
                plan.chunks().getLast().sources().stream().map(input.ledger()::replay).toList());
        assertTrue(plan.chunks().getLast().text().contains("Offer / Description\tOffer / Price(USD)"));
        assertFalse(plan.chunks().getLast().text().contains("125.00"));
    }

    @Test void nestedRowsCarryParentIdentityAndDistinctCellCoordinates() throws Exception {
        var input=fixture("nested-valid");
        var tables=input.pdfTables(()->{});
        assertEquals(2,tables.regions().size());
        var plan=plan(input,240);
        assertEquals(3,plan.chunks().size());
        for (var child:List.of("A","B")) {
            var row=plan.chunks().stream().filter(c -> c.text().endsWith("\t"+child)).findFirst().orElseThrow();
            assertTrue(row.text().contains("Valve") && row.text().contains("Red") && row.text().contains("90.00"));
            assertFalse(row.text().contains("125.00"));
            assertEquals(Set.of(1,2),row.sources().stream().map(r -> plan.pdfCells().get(r).table())
                    .collect(java.util.stream.Collectors.toSet()));
        }
    }

    @Test void invalidSpansDoNotInventMissingValues() throws Exception {
        for (var mode:List.of("price","conflict","numeric","ell","nested","nested-bad")) {
            var input=fixture(mode);
            assertTrue(input.pdfTables(()->{}).regions().isEmpty(),mode);
            assertEquals(input.ledger().text(0),plan(input,240).chunks().getFirst().text());
        }
        var x=List.of(.1,.2,.3,.4);
        var span=new PdfGrid.Span(0,1,1,3);
        for (var bad:List.of(new PdfGrid.Span(0,2,2,3),new PdfGrid.Span(-1,0,1,2),
                new PdfGrid.Span(0,0,1,1),new PdfGrid.Span(0,0,4,1)))
            assertThrows(DocumentParsingException.class,()->new PdfGrid(0,x,x,List.of(span,bad)));
    }

    @Test void archiveRetainsPhysicalAnchorAndDisjointOffsets() throws Exception {
        var input=fixture("merged");
        var plan=plan(input,180);
        var identity=new EvidenceArchive.Identity("org","spans-v1","offer",1,"r1","5".repeat(64),"fixture");
        var store=new HashMap<EvidenceArchive.Ref,byte[]>();
        var root=EvidenceArchive.write(identity,plan,(scope,ref,data)->store.put(ref,data),()->{});
        EvidenceArchive.Reader reader=(scope,ref)->store.get(ref);
        var selection=EvidenceArchive.read(root,List.of(0,1),reader,p->assertEquals(identity,p.identity()),1000,19);
        assertFalse(selection.partial());
        assertEquals(2,selection.groups().size());
        var first=selection.groups().getFirst().entries();
        var last=selection.groups().getLast().entries();
        assertEquals(10,first.size());
        assertEquals(9,last.size());
        assertEquals(List.of(1,1,1,1,1,1,1,1,1,1),first.stream().map(e->e.location().table()).toList());
        assertEquals(List.of(1,1,1,2,2,3,3,3,3,3),first.stream().map(e->e.row()).toList());
        assertEquals(List.of(1,2,3,3,4,1,2,3,3,4),first.stream().map(e->e.column()).toList());
        assertEquals(List.of(1,1,1,2,2,4,3,4,4),last.stream().map(e->e.row()).toList());
        assertEquals(first.get(6),last.get(6));
        assertTrue(first.get(7).to()<first.get(9).from());
        assertTrue(first.get(9).to()<first.get(8).from());
        assertTrue(EvidenceArchive.read(root,List.of(0),reader,p->{},1000,9).groups().isEmpty());
        if (Boolean.getBoolean("v9.export.synthetic")) {
            new tools.jackson.databind.ObjectMapper().writeValue(Path.of("target","v9-spans-selection.json").toFile(),
                    Map.of("identity",identity,"selection",selection));
        }
    }
}
