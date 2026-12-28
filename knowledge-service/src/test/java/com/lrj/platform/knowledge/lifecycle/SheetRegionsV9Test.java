package com.lrj.platform.knowledge.lifecycle;

import java.io.*;
import java.nio.file.Path;
import java.util.List;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.ss.util.CellRangeAddress;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static com.lrj.platform.knowledge.lifecycle.EvidencePlanV9Test.*;
import static com.lrj.platform.knowledge.lifecycle.TablePolicy.*;

class SheetRegionsV9Test {
    @TempDir Path root;

    private ChunkingPreview.Preview workbook(boolean hidden,boolean explicit) throws Exception {
        return workbook(hidden,explicit,false);
    }

    private ChunkingPreview.Preview workbook(boolean hidden,boolean explicit,boolean formula) throws Exception {
        var limits = new DocumentParsingProperties();
        limits.setTempRoot(root);
        try (var book = new XSSFWorkbook(); var parser = new ChunkingPreview(limits)) {
            var sheet = book.createSheet("采购");
            var rows = List.of(List.of("订单号","金额（元）"),List.of("A","100"),List.of("B","200"),
                    List.<String>of(),List.<String>of(),List.of("物料","供货"),List.of("编码","工厂","供应商"),
                    List.of("0001","上海","乙"),List.of("0002","北京","甲"));
            for (int i=0; i<rows.size(); i++) {
                if (!explicit && rows.get(i).isEmpty()) continue;
                var row = sheet.createRow(i);
                for (int j=0;j<rows.get(i).size();j++) row.createCell(j).setCellValue(rows.get(i).get(j));
            }
            sheet.addMergedRegion(new CellRangeAddress(5,5,1,2));
            if (hidden) sheet.setColumnHidden(0,true);
            if (formula) sheet.getRow(1).getCell(1).setCellFormula("1+2");
            var out = new ByteArrayOutputStream();
            book.write(out);
            return parser.inspect(new ByteArrayInputStream(out.toByteArray()),"order.xlsx");
        }
    }

    @Test void physicalGapsAreEquivalentAndMergesStayLocal() throws Exception {
        var input = workbook(false,false);
        var ledger = input.ledger();
        assertEquals(2,ledger.document().blocks().size());
        assertEquals(ledger,workbook(false,true).ledger());
        assertEquals(List.of(new SourceLedger.Merge(1,0,0,1,2)),ledger.merges());
        assertEquals(6,ledger.document().blocks().getLast().rows().getFirst().number());
        var first = new Template("order",1,List.of(List.of("订单号"),List.of("金额（元）")),
                List.of(new Key(1,Format.LITERAL)),false);
        var second = new Template("sku",1,List.of(List.of("物料","编码"),List.of("供货","工厂"),List.of("供货","供应商")),
                List.of(new Key(1,Format.LITERAL),new Key(2,Format.LITERAL)),false);
        var policy = new TablePolicy("org","purchase",List.of(new Binding(0,"采购",1,first),new Binding(1,"采购",2,second)));
        var decisions = policy.inspect(ledger,()->{});
        assertEquals(List.of(0),decisions.get(0).plan().columns());
        assertEquals(List.of(0,1),decisions.get(1).plan().columns());
        var factory = factory("recursive",128,MODEL);
        var config = new java.util.HashMap<>(factory.processingConfiguration());
        config.put("table.templates",policy.digest());
        String h = "1".repeat(64);
        var spec = new com.lrj.platform.knowledge.generation.GenerationSpec(config,h,h,h,
                new com.lrj.platform.knowledge.generation.GenerationSpec.Space("test",h,h,h,"","",12,true,"cosine"));
        var plan = factory.planTables(input,policy,spec,work());
        assertEquals(4,plan.chunks().size());
        assertEquals(List.of("物料","供货","编码","工厂","供应商","0002","北京","甲"),
                plan.groups().getLast().required().stream().map(ledger::replay).toList());
        assertEquals(9,ledger.document().blocks().getLast().rows().getLast().number());
    }

    @Test void hiddenValuesNeverReturnThroughAnotherBlock() throws Exception {
        var ledger = workbook(true,true).ledger();
        assertFalse(ledger.document().text().contains("0001"));
        assertTrue(ledger.merges().isEmpty());
        assertEquals(1,ledger.document().blocks().size());
    }

    @Test void aGapOrAnIsolatedLabelIsInsufficient() {
        var first = new ParsedDocument.Row(1,List.of("订单号","金额（元）"));
        var next = new ParsedDocument.Row(2,List.of("A","100"));
        var last = new ParsedDocument.Row(8,List.of("B","200"));
        for (var row : List.of(new ParsedDocument.Row(6,List.of("订单号","金额（元）")),
                new ParsedDocument.Row(7,List.of("订单号","其他文本")),new ParsedDocument.Row(7,List.of("C","300"))))
            assertEquals(1,SheetRegions.split(List.of(first,next,row,last)).size());
        assertEquals(1,SheetRegions.split(List.of(first,next,new ParsedDocument.Row(4,first.cells()),
                new ParsedDocument.Row(5,next.cells()))).size());
    }

    @Test void irregularRowsUseOnlyRealCells() {
        var rows = List.of(new ParsedDocument.Row(1,List.of("订单号","工厂")),
                new ParsedDocument.Row(2,List.of("A")),new ParsedDocument.Row(3,List.of()),
                new ParsedDocument.Row(9,List.of("B","上海","特价")));
        var block = new ParsedDocument.Block("table","",ParsedDocument.Location.none(),List.of(),rows);
        var input = preview(new ParsedDocument(1,"xlsx",List.of(block),List.of()));
        var policy = new TablePolicy("org","s",List.of(new Binding(0,"",1,null)));
        var decision = policy.inspect(input.ledger(),()->{}).get(0);
        assertEquals("TABLE_SHAPE",decision.plan().reason());
        var parts = TableFragmenter.split(decision,80,10,String::length,()->{},65536);
        assertEquals(List.of(1,1,2,9,9,9),parts.fragments().stream().map(TableFragmenter.Fragment::row).toList());
        assertTrue(parts.fragments().getLast().rendered().endsWith("特价"));
        var template = new Template("strict",1,List.of(List.of("订单号"),List.of("工厂")),
                List.of(new Key(1,Format.LITERAL)),false);
        var strict = new TablePolicy("org","s",List.of(new Binding(0,"",1,template)));
        assertEquals(BusinessKeyPlan.Mode.REVIEW,strict.inspect(input.ledger(),()->{}).get(0).plan().mode());
    }

    @Test void formulaWarningAppliesToEveryRegionOnSameSheet() throws Exception {
        var ledger = workbook(false,true,true).ledger();
        assertEquals(2,ledger.document().blocks().size());
        var policy = new TablePolicy("org","purchase",List.of(new Binding(0,"采购",1,null),new Binding(1,"采购",2,null)));
        var decisions = policy.inspect(ledger,()->{});
        for (var d : decisions.values()) {
            assertEquals("TABLE_VISIBILITY_UNCERTAIN",d.plan().reason());
            assertEquals(0,d.region().depth());
        }
    }

    @Test void unknownSecondTableCannotInheritFirstTemplate() {
        var rows = List.of(new ParsedDocument.Row(1,List.of("订单号","工厂")),
                new ParsedDocument.Row(2,List.of("A","上海")),new ParsedDocument.Row(7,List.of("外部编号","供方")),
                new ParsedDocument.Row(8,List.of("B","北京")));
        var block = new ParsedDocument.Block("table","",ParsedDocument.Location.none(),List.of(),rows);
        var ledger = preview(new ParsedDocument(1,"xlsx",List.of(block),List.of())).ledger();
        var template = new Template("strict",1,List.of(List.of("订单号"),List.of("工厂")),
                List.of(new Key(1,Format.LITERAL)),false);
        var strict = new TablePolicy("org","s",List.of(new Binding(0,"",1,template)));
        assertEquals(BusinessKeyPlan.Mode.REVIEW,strict.inspect(ledger,()->{}).get(0).plan().mode());
    }
}
