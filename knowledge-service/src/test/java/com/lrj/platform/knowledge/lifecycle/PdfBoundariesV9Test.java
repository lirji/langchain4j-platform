package com.lrj.platform.knowledge.lifecycle;

import com.lrj.platform.knowledge.EvidencePlan;
import com.lrj.platform.knowledge.evidence.EvidenceArchive;
import com.lrj.platform.knowledge.generation.GenerationSpec;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static com.lrj.platform.knowledge.lifecycle.EvidencePlanV9Test.*;
import static com.lrj.platform.knowledge.lifecycle.ParsedDocument.*;

class PdfBoundariesV9Test {
    static EvidencePlan plan(ChunkingPreview.Preview input,int limit) {
        return plan(input,limit,new TablePolicy("org","native",List.of()));
    }

    static EvidencePlan plan(ChunkingPreview.Preview input,int limit,TablePolicy policy) {
        var factory = factory("recursive",limit,MODEL);
        String h="2".repeat(64);
        var space = new GenerationSpec.Space("fixture",h,h,h,"q","d",32,true,"cosine");
        var spec = GenerationSpec.from(factory,new DocumentParsingProperties(),
                new GenerationSpec.Artifacts(h,h,h,h,policy.digest(),h,h,space));
        return factory.planTables(input,policy,spec,work());
    }

    static void write(PDPageContentStream stream,PDFont font,int x,int y,String text) throws IOException {
        stream.beginText();
        stream.setFont(font,10);
        stream.newLineAtOffset(x,y);
        stream.showText(text);
        stream.endText();
    }

    @Test void realParallelTablesKeepProseAndRowsSeparate(@TempDir Path root) throws Exception {
        var limits = new DocumentParsingProperties();
        limits.setTempRoot(root);
        try (var parser = new ChunkingPreview(limits);var doc = new PDDocument()) {
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (int p=0;p<2;p++) {
                var page = new PDPage();
                doc.addPage(page);
                try (var stream = new PDPageContentStream(doc,page)) {
                    write(stream,font,40,p==0?300:450,p==0?"Intro":"Terms");
                    for (int r=0;r<3;r++) for (int lane=0;lane<2;lane++) {
                        int x=40+lane*300,y=(p==0?95:750)-r*20;
                        write(stream,font,x,y,r==0?"No":String.valueOf(2*p+r));
                        write(stream,font,x+110,y,r==0?"Price(USD)":(lane==0?"100":"200"));
                    }
                }
            }
            var bytes = new ByteArrayOutputStream();
            doc.save(bytes);
            var input = parser.inspect(new ByteArrayInputStream(bytes.toByteArray()),"two.pdf");
            var tables = input.pdfTables(()->{});
            assertEquals(4,tables.regions().size());
            assertEquals(2,tables.boundaries().size());
            assertTrue(tables.boundaries().stream().allMatch(b -> b.decision().score()==80
                    && b.left().lane().equals(b.right().lane())));
            var plan = plan(input,100);
            assertEquals(10,plan.chunks().size());
            assertEquals(List.of("Intro","Terms"),plan.chunks().stream().filter(c -> c.strategy().equals("pdf-prose"))
                    .map(c -> c.text().strip()).toList());
            for (var chunk : plan.chunks()) if (chunk.strategy().equals("pdf-row")) {
                assertEquals(4,chunk.sources().size());
                assertFalse(chunk.text().contains("100") && chunk.text().contains("200"));
                assertEquals(chunk.sources(),plan.groups().get(chunk.evidence().getFirst()).required());
            }
        }
    }

    private ChunkingPreview.Preview fixture(String key,String description,boolean blocker,boolean blank) {
        var blocks = new ArrayList<Block>();
        var words = new ArrayList<SourceLedger.Box>();
        for (int p=0;p<2;p++) {
            if (p==1 && blank) blocks.add(page(2,""));
            int block = blocks.size();
            var text = new StringBuilder();
            String[][] cells = p==0 ? new String[][] {{"No","SKU","Description"},{"16","AA","plain"},{"17","AB","part[more]"}}
                    : new String[][] {{"No","SKU","Description"},{"17",key,description},{"18","AC","plain"}};
            if (blocker && p==1) word(block,text,words,"Section",.1,.02);
            for (int r=0;r<3;r++) for (int c=0;c<3;c++)
                word(block,text,words,cells[r][c],.1+.25*c,(p==0?.85:.05)+r*.04);
            blocks.add(page(block+1,text.toString()));
        }
        var ledger = SourceLedger.build(new ParsedDocument(1,"pdf",blocks,List.of()),words,new DocumentParsingProperties());
        return ChunkingPreview.fromLedger(ledger,100000);
    }

    private static Block page(int n,String text) {
        return new Block(PAGE,text,new Location(n,0,null,null,null,null,null,null,null),List.of(),List.of());
    }

    private static void word(int block,StringBuilder text,List<SourceLedger.Box> words,String value,double x,double y) {
        int start = text.length();
        text.append(value);
        words.add(new SourceLedger.Box(block,start,text.length(),x,y,x+.16,y+.012));
        text.append(' ');
    }

    @Test void repeatedKeyAndBothMarkersProduceOneAtomicTwoPageGroup() {
        var input = fixture("AB","[continued]end",false,false);
        var tables = input.pdfTables(()->{});
        assertEquals(85,tables.boundaries().getFirst().decision().score());
        assertEquals(PdfTables.RowAction.DESCRIPTION,tables.boundaries().getFirst().action());
        assertEquals(3,tables.records().size());
        var plan = plan(input,120);
        assertEquals(3,plan.chunks().size());
        var sources = plan.select(List.of(1),1000,12).getFirst().required();
        assertEquals(List.of("No","SKU","Description","17","AB","part[more]","No","SKU","Description","17","AB","[continued]end"),
                sources.stream().map(input.ledger()::replay).toList());
        assertEquals(0,sources.getFirst().unit());
        assertEquals(1,sources.getLast().unit());
        assertTrue(plan.select(List.of(1),1000,11).isEmpty());
        assertTrue(plan(input,22).chunks().stream().noneMatch(c -> c.strategy().startsWith("pdf-")));
    }

    @Test void conflictMissingMarkerNewSectionAndBlankPagePreventRecovery() {
        for (var input : List.of(fixture("AC","[continued]end",false,false),fixture("AB","end",false,false),
                fixture("AB","[continued]120.00",false,false))) {
            var tables = input.pdfTables(()->{});
            assertEquals(65,tables.boundaries().getFirst().decision().score());
            assertEquals(PdfTables.RowAction.REVIEW,tables.boundaries().getFirst().action());
            assertEquals(4,tables.records().size());
        }
        assertTrue(fixture("AB","[continued]end",true,false).links().isEmpty());
        assertTrue(fixture("AB","[continued]end",false,true).links().isEmpty());
    }

    @Test void archivedContinuationRecoversBothPagesOrNeither() throws Exception {
        var input = fixture("AB","[continued]end",false,false);
        var plan = plan(input,120);
        var id = new EvidenceArchive.Identity("org","pdf-v1","quote",1,"revision","3".repeat(64),"fixture");
        var store = new HashMap<EvidenceArchive.Ref,byte[]>();
        var root = EvidenceArchive.write(id,plan,(scope,ref,data)->store.put(ref,data),()->{});
        EvidenceArchive.Reader reader = (scope,ref)->store.get(ref);
        var partial = EvidenceArchive.read(root,List.of(1),reader,p->assertEquals(id,p.identity()),1000,11);
        assertTrue(partial.partial());
        assertTrue(partial.groups().isEmpty());
        var selection = EvidenceArchive.read(root,List.of(1,1),reader,p->assertEquals(id,p.identity()),1000,12);
        assertFalse(selection.partial());
        assertEquals(1,selection.groups().size());
        var entries = selection.groups().getFirst().entries();
        assertEquals(12,entries.size());
        for (int i=0;i<entries.size();i++) assertEquals(i/6+1,entries.get(i).location().page());
        if (Boolean.getBoolean("v9.export.synthetic")) {
            new tools.jackson.databind.ObjectMapper().writeValue(Path.of("target","v9-pdf-selection.json").toFile(),
                    Map.of("identity",id,"selection",selection));
        }
    }

    @Test void rejectTruncatedPageAndColumnDrift() {
        var text = new StringBuilder();
        var boxes = new ArrayList<SourceLedger.Box>();
        for (int i=0;i<33;i++) {
            double y=.01+i*.029;
            word(0,text,boxes,"No",.01,y);
            word(0,text,boxes,"Value",.60,y);
            word(0,text,boxes,"1",.01,y+.009);
            word(0,text,boxes,"x",.60,y+.009);
            word(0,text,boxes,"2",.01,y+.018);
            word(0,text,boxes,"y",.60,y+.018);
        }
        var doc = new ParsedDocument(1,"pdf",List.of(page(1,text.toString())),List.of());
        var ledger = SourceLedger.build(doc,boxes,new DocumentParsingProperties());
        var limited = PdfTables.inspect(ledger,()->{});
        assertEquals(Set.of(0),limited.limitedBlocks());
        assertTrue(limited.regions().isEmpty());
        var original = fixture("AB","[continued]end",false,false).ledger();
        var drift = original.boxes().stream().map(b -> b.block()==1 && b.left()>.3 && b.left()<.5
                ? new SourceLedger.Box(1,b.from(),b.to(),b.left()+.03,b.top(),b.right()+.03,b.bottom()) : b).toList();
        var changed = SourceLedger.build(original.document(),drift,new DocumentParsingProperties());
        var match = PdfTables.inspect(changed,()->{}).boundaries().getFirst();
        assertEquals(TableContinuation.Outcome.SEPARATE,match.decision().outcome());
        assertEquals(PdfTables.RowAction.REVIEW,match.action());
    }
}
