package com.lrj.platform.knowledge.lifecycle;

import com.lrj.platform.knowledge.evidence.EvidenceArchive;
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
                if (mode.equals("dashed")) s.setLineDashPattern(new float[]{2,3},0);
                if (mode.equals("dense")) {
                    for (int i=0;i<1025;i++) {
                        s.moveTo(60,420);
                        s.lineTo(540,420);
                    }
                    s.stroke();
                }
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
                    int priceX=free || r==0 ? 350 : 460;
                    if (r==1 && mode.equals("cross")) priceX=325;
                    write(s,font,priceX,y,r==0?"Price(USD)":r==1?"125.00":"90.00");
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
            assertEquals(70d/480,scan.regions().getFirst().edges().get(1),.00001);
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

    @Test void incompleteEdgeCannotBeGuessedFromText() throws Exception {
        var input=pdf("broken");
        assertTrue(input.ledger().document().warnings().stream().anyMatch(w->ParsingWarnings.PDF_GRID_UNCERTAIN.equals(w.code())));
        assertTrue(input.pdfTables(()->{}).regions().isEmpty());
        assertFalse(plan(input,120).chunks().getFirst().strategy().startsWith("pdf-"));
    }

    private ChunkingPreview.Preview series(String fault) throws Exception {
        var limits=new DocumentParsingProperties();
        limits.setTempRoot(root);
        try (var parser=new ChunkingPreview(limits);var doc=new PDDocument()) {
            var font=new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (int p=0;p<3;p++) {
                var page=new PDPage();
                doc.addPage(page);
                try (var s=new PDPageContentStream(doc,page)) {
                    int top=p==0?210:738;
                    int[] y=p==0?new int[]{210,150,90,30}:p==1?new int[]{738,400,40}:new int[]{738,650};
                    int center=160+(fault.equals("drift")?p*8:0);
                    if (!fault.startsWith("unruled")) {
                    for (int v:new int[]{40,center,310,540}) {
                        s.moveTo(v,y[0]);s.lineTo(v,y[y.length-1]);
                    }
                    for (int v:y) { s.moveTo(40,v);s.lineTo(540,v); }
                    s.stroke();
                    }
                    String label=p==0?"Table 7":"Table 7 (continued)";
                    if (p==2 && fault.endsWith("wrong")) label="Table 8 (continued)";
                    if (p!=2 || !fault.equals("missing")) write(s,font,50,top+12,label);
                    if (p==0) {
                        write(s,font,50,180,"No");
                        write(s,font,180,180,"Description");
                        write(s,font,350,180,"Price(USD)");
                    }
                    for (int r=0;r<(p==2?1:2);r++) {
                        int n=1+p*2+r;
                        int baseline=p==0?115-r*60:p==1?704-r*620:700;
                        write(s,font,50,baseline,String.valueOf(p==2 && fault.endsWith("skip")?9:n));
                        write(s,font,180,baseline,"steel valve");
                        write(s,font,fault.startsWith("unruled") ? (fault.endsWith("drift") && p==2 ? 366 : 350) : 430,baseline,String.valueOf(n*100));
                    }
                }
            }
            var bytes=new ByteArrayOutputStream();
            doc.save(bytes);
            return parser.inspect(new ByteArrayInputStream(bytes.toByteArray()),"quote.pdf");
        }
    }

    private static TablePolicy policy(String unit) {
        var binding=new TablePolicy.PdfSeries(0,2,"quote",1,7,List.of("No","Description","Price("+unit+")"));
        return new TablePolicy("org","native",List.of(),List.of(binding));
    }

    @Test void unruledSeriesRequiresExactAnchorsAndMarkers() throws Exception {
        var input=series("unruled");
        var tables=PdfTables.inspect(input.ledger(),policy("USD"),()->{});
        assertEquals(5,tables.records().size());
        var plan=plan(input,160,policy("USD"));
        assertEquals(5,plan.chunks().size());
        assertTrue(plan.chunks().getLast().text().contains("Price(USD)"));
        assertTrue(plan.chunks().getLast().sources().stream().anyMatch(r -> r.unit()==0));
        assertTrue(plan.chunks().getLast().sources().stream().anyMatch(r -> r.unit()==2));
        assertThrows(IllegalStateException.class,()->PdfTables.inspect(input.ledger(),policy("CNY"),()->{}));
        for (String fault:List.of("wrong","skip","drift")) {
            var broken=series("unruled-"+fault);
            assertThrows(IllegalStateException.class,()->PdfTables.inspect(broken.ledger(),policy("USD"),()->{}),fault);
        }
    }

    @Test void unprintedHeadersRequireBoundSeriesAndKeepFirstPageSource() throws Exception {
        var input=series("");
        assertEquals(1,input.pdfTables(()->{}).regions().size());
        var policy=policy("USD");
        var tables=PdfTables.inspect(input.ledger(),policy,()->{});
        assertEquals(3,tables.regions().size());
        assertEquals(List.of(100,100),tables.boundaries().stream().map(b->b.decision().score()).toList());
        var plan=plan(input,160,policy);
        assertEquals(5,plan.chunks().size());
        var sources=plan.chunks().getLast().sources();
        assertEquals(List.of(0,0,0,2,2,2,2),sources.stream().map(SourceLedger.Range::unit).toList());
        assertEquals(List.of("No","Description","Price(USD)","Table 7 (continued)","5","steel valve","500"),
                sources.stream().map(input.ledger()::replay).toList());
        var id=new EvidenceArchive.Identity("org","grid-v1","series",1,"r1","4".repeat(64),"fixture");
        var store=new HashMap<EvidenceArchive.Ref,byte[]>();
        var root=EvidenceArchive.write(id,plan,(scope,ref,data)->store.put(ref,data),()->{});
        EvidenceArchive.Reader reader=(scope,ref)->store.get(ref);
        var selected=EvidenceArchive.read(root,List.of(4),reader,p->assertEquals(id,p.identity()),1000,7);
        assertEquals(List.of(1,1,1,3,3,3,3),selected.groups().getFirst().entries().stream()
                .map(entry->entry.location().page()).toList());
        assertTrue(EvidenceArchive.read(root,List.of(4),reader,p->assertEquals(id,p.identity()),1000,6).groups().isEmpty());
        if (Boolean.getBoolean("v9.export.synthetic")) {
            new tools.jackson.databind.ObjectMapper().writeValue(Path.of("target","v9-grid-selection.json").toFile(),
                    Map.of("identity",id,"selection",selected));
        }
        assertThrows(IllegalStateException.class,()->plan(input,22,policy));
        assertNotEquals(policy.digest(),policy("EUR").digest());
        assertThrows(IllegalStateException.class,()->plan(input,160,policy("EUR")));
    }

    @Test void unverifiedTailInvalidatesWholeSeries() throws Exception {
        for (var fault:List.of("wrong","missing","skip","drift")) {
            var input=series(fault);
            var error=assertThrows(IllegalStateException.class,()->plan(input,160,policy("USD")),fault);
            assertEquals("TABLE_SERIES_UNVERIFIED",error.getMessage());
        }
    }

    @Test void overlappingPoliciesAndBadGridAxesAreRejected() {
        var binding=new TablePolicy.PdfSeries(0,2,"quote",1,7,List.of("No","Description","Price(USD)"));
        var other=new TablePolicy.PdfSeries(2,4,"other",1,9,List.of("No","Description"));
        assertThrows(IllegalArgumentException.class,()->new TablePolicy("org","pdf",List.of(),List.of(binding,other)));
        for (var xs:List.of(List.of(.1,.1,.7),List.of(0d,Double.NaN,1d),List.of(.2,.3,1.1)))
            assertThrows(DocumentParsingException.class,()->new PdfGrid(0,xs,List.of(.1,.3,.5)));
        var doc=ParsedDocument.plain("abc");
        var grid=new PdfGrid(0,List.of(.1,.4,.9),List.of(.1,.3,.5));
        assertThrows(DocumentParsingException.class,()->SourceLedger.build(doc,List.of(),List.of(),List.of(grid),
                new DocumentParsingProperties()));
    }

    @Test void crossedCellsAndUntrustedStrokesRetainOriginalPage() throws Exception {
        for (String mode:List.of("dense","dashed","cross")) {
            var input=pdf(mode);
            var ledger=input.ledger();
            if (!mode.equals("cross")) {
                assertTrue(ledger.grids().isEmpty());
                assertTrue(ledger.document().warnings().stream().anyMatch(w->ParsingWarnings.PDF_GRID_UNCERTAIN.equals(w.code())));
            } else assertEquals(1,ledger.grids().size());
            assertTrue(input.pdfTables(()->{}).regions().isEmpty());
            var result=plan(input,200);
            assertEquals(1,result.chunks().size());
            assertEquals(ledger.text(0),result.chunks().getFirst().text());
        }
    }

    @Test void disjointRangesAndUnlabelledValuesCannotBeCoalesced() {
        var a=new SourceLedger.Box(0,0,4,.10,.10,.15,.12);
        var b=new SourceLedger.Box(0,7,12,.16,.10,.23,.12);
        assertNull(PdfGridRows.join("blue X valve",a,b));
        assertNull(PdfGridRows.join("blue   valve",b,a));
        assertTrue(PdfGridRows.align("blue   valve",List.of(a,b),List.of(a),List.of("Price(USD)")).isEmpty());
    }
}
