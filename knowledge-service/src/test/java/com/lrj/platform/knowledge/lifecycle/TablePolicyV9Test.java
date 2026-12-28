package com.lrj.platform.knowledge.lifecycle;

import com.lrj.platform.knowledge.DocumentSplitterFactory;
import com.lrj.platform.knowledge.generation.GenerationSpec;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.ss.util.CellRangeAddress;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import static com.lrj.platform.knowledge.lifecycle.ParsedDocument.*;
import static com.lrj.platform.knowledge.lifecycle.TablePolicy.*;
import static com.lrj.platform.knowledge.lifecycle.BusinessKeyPlan.Mode.*;
import static com.lrj.platform.knowledge.lifecycle.EvidencePlanV9Test.*;
import static org.junit.jupiter.api.Assertions.*;

class TablePolicyV9Test {
    private static final List<List<String>> PATHS = List.of(List.of("物料","编码"),List.of("供货","工厂"),
            List.of("供货","供应商"),List.of("报价","生效日期"),List.of("报价","单价（元/件）"),List.of("报价","说明"));
    private static final List<Key> KEYS = List.of(new Key(1,Format.LITERAL),new Key(2,Format.LITERAL),
            new Key(3,Format.LITERAL),new Key(4,Format.YEAR_MONTH));
    private static final String LONG = "说明，含逗号,换行\n😃".repeat(12);

    private Template template(boolean optional) { return new Template("price",2,PATHS,KEYS,optional); }

    private TablePolicy policy(String sheet,Template t) {
        return new TablePolicy("org-a","price",List.of(new Binding(0,sheet,2,t)));
    }

    private GenerationSpec spec(DocumentSplitterFactory factory,TablePolicy policy) {
        String h = "2".repeat(64);
        var space = new GenerationSpec.Space("local",h,h,h,"q","d",32,true,"cosine");
        return GenerationSpec.from(factory,new DocumentParsingProperties(),
                new GenerationSpec.Artifacts(h,h,h,h,policy.digest(),h,h,space));
    }

    private List<Row> sample(String date) {
        return List.of(new Row(1,List.of("物料","供货","","报价","","")),
                new Row(2,List.of("编码","工厂","供应商","生效日期","单价（元/件）","说明")),
                new Row(3,List.of("0007","上海","甲","2026-01","100.00","现货")),
                new Row(4,List.of("0007","北京","甲",date,"120.00",LONG)),
                new Row(5,List.of("0007","上海","乙","2026-01","95.00","现货")));
    }

    private SourceLedger ledger(List<Row> rows) {
        var block = new Block(TABLE,"",Location.none(),List.of(),rows);
        return SourceLedger.build(new ParsedDocument(1,"xlsx",List.of(block),List.of()),List.of(),
                List.of(new SourceLedger.Merge(0,0,0,1,2),new SourceLedger.Merge(0,0,0,3,5)),new DocumentParsingProperties());
    }

    @Test void workbookThroughForkAndExactEvidence(@TempDir Path root) throws Exception {
        var limits = new DocumentParsingProperties();
        limits.setTempRoot(root);
        try (var book = new XSSFWorkbook(); var parser = new ChunkingPreview(limits)) {
            var sheet = book.createSheet("报价");
            for (var row : sample("2026-01")) {
                var line = sheet.createRow(row.number()-1);
                for (int c=0; c<row.cells().size(); c++)
                    if (!row.cells().get(c).isEmpty()) line.createCell(c).setCellValue(row.cells().get(c));
            }
            sheet.addMergedRegion(new CellRangeAddress(0,0,1,2));
            sheet.addMergedRegion(new CellRangeAddress(0,0,3,5));
            var out = new ByteArrayOutputStream();
            book.write(out);
            var input = parser.inspect(new ByteArrayInputStream(out.toByteArray()),"untrusted.xlsx");
            assertEquals(2,input.ledger().merges().size());
            var policy = policy("报价",template(false));
            var factory = factory("recursive",95,MODEL);
            var plan = factory.planTables(input,policy,spec(factory,policy),work());
            assertEquals(DECLARED,plan.tableKeys().get(0).mode());
            assertEquals(List.of(0,1,2,3),plan.tableKeys().get(0).columns());
            var text = new StringBuilder();
            for (var chunk : plan.chunks()) {
                var last = chunk.sources().getLast();
                if (last.unit()!=23) continue;
                assertTrue(chunk.text().contains("0007,北京,甲,2026-01"));
                assertTrue(chunk.text().contains("报价 / 说明"));
                var group = plan.groups().get(chunk.evidence().getFirst());
                assertEquals(List.of("物料","供货","报价","编码","工厂","供应商","生效日期","说明","0007","北京",
                        "甲","2026-01",LONG),group.required().stream().map(input.ledger()::replay).toList());
                assertEquals(text.length(),last.from());
                text.append(input.ledger().replay(last));
            }
            assertEquals(LONG,text.toString());
            assertEquals(LOCATOR,policy("报价",null).inspect(input.ledger(),()->{}).get(0).plan().mode());
            assertThrows(IllegalArgumentException.class,()->factory.planTables(input,policy,spec(factory,policy("报价",null)),work()));
            sheet.setColumnHidden(0,true);
            out.reset();
            book.write(out);
            var hidden = parser.inspect(new ByteArrayInputStream(out.toByteArray()),"price.xlsx");
            assertFalse(hidden.ledger().document().text().contains("0007"));
            assertEquals(REVIEW,policy.inspect(hidden.ledger(),()->{}).get(0).plan().mode());
            assertThrows(IllegalStateException.class,()->factory.planTables(hidden,policy,spec(factory,policy),work()));
        }
    }

    @Test void invalidTemplateNeverInfersAShorterKey() {
        var required = policy("",template(false));
        var optional = policy("",template(true));
        for (String value : List.of("","2026-13","2026-1","2026/02")) {
            var input = ledger(sample(value));
            assertEquals(REVIEW,required.inspect(input,()->{}).get(0).plan().mode());
            var fallback = optional.inspect(input,()->{}).get(0).plan();
            assertEquals(LOCATOR,fallback.mode());
            assertTrue(fallback.columns().isEmpty());
        }
        var rows = new ArrayList<>(sample("2026-01"));
        rows.add(new Row(6,List.of("0007","北京","甲","2026-01","130","另价")));
        assertEquals("KEY_COLLISION",required.inspect(ledger(rows),()->{}).get(0).plan().reason());
        rows.set(1,new Row(2,List.of("编码","工厂","供应商","生效日期","单价（美元/件）","说明")));
        assertEquals("TABLE_SCHEMA_DRIFT",required.inspect(ledger(rows),()->{}).get(0).plan().reason());
        var fallback = optional.inspect(ledger(rows),()->{}).get(0);
        assertEquals(LOCATOR,fallback.plan().mode());
        assertEquals(rows,fallback.region().data());
    }

    @Test void bindingConflictsAndInvalidGeometry() {
        var b = new Binding(0,"",2,template(false));
        assertThrows(IllegalArgumentException.class,()->new TablePolicy("p","s",List.of(b,b)));
        assertThrows(IllegalArgumentException.class,()->new TablePolicy("p","s",List.of(b,new Binding(1,"",2,template(true)))));
        assertThrows(IllegalArgumentException.class,()->new Template("x",1,PATHS,List.of(KEYS.getFirst(),KEYS.getFirst()),false));
        var input = ledger(sample("2026-01"));
        assertThrows(IllegalStateException.class,()->policy("wrong",null).inspect(input,()->{}));
        assertNotEquals(policy("",template(false)).digest(),new TablePolicy("p","s",List.of(b)).digest());
        assertNotEquals(policy("",template(false)).digest(),policy("",new Template("price",3,PATHS,KEYS,false)).digest());
        for (var bad : List.of(new SourceLedger.Merge(0,0,0,0,1),new SourceLedger.Merge(0,0,0,3,6),
                new SourceLedger.Merge(0,0,0,1,2))) {
            assertThrows(RuntimeException.class,()->SourceLedger.build(input.document(),List.of(),
                    List.of(input.merges().getFirst(),bad),new DocumentParsingProperties()));
        }
        var unmerged = SourceLedger.build(input.document(),List.of(),new DocumentParsingProperties());
        assertEquals("TABLE_SCHEMA_DRIFT",policy("",template(false)).inspect(unmerged,()->{}).get(0).plan().reason());
    }

    @Test void noHeaderKeepsFirstRowAndSecondTableIsIndependent() {
        var block = new Block(TABLE,"",Location.none(),List.of(),List.of(new Row(1,List.of("0007","100"))));
        var other = new Block(TABLE,"",Location.none(),List.of(),List.of(new Row(1,List.of("编码","编码")),
                new Row(2,List.of("a","b"))));
        var input = preview(new ParsedDocument(1,"docx",List.of(block,other),List.of()));
        var p = new TablePolicy("p","s",List.of(new Binding(1,"",1,null)));
        var d = p.inspect(input.ledger(),()->{});
        assertEquals(2,d.get(1).region().columns().getLast().occurrence());
        var factory = factory("recursive",64,MODEL);
        var plan = factory.planTables(input,p,spec(factory,p),work());
        assertEquals("TABLE_HEADER_UNCERTAIN",plan.tableKeys().get(0).reason());
        assertEquals("KEY_TOO_FEW_ROWS",plan.tableKeys().get(1).reason());
        assertTrue(plan.chunks().getFirst().text().contains("0007"));
        assertEquals(List.of(new SourceLedger.Range(0,0,4)),plan.groups().getFirst().required());
    }

    @Test void budgetFallbackIsWholeTableAndNeverTruncates() {
        var rows = new ArrayList<>(sample("2026-01"));
        rows.set(3,new Row(4,List.of("7".repeat(128),"北京","甲","2026-01","120","备注内容")));
        var input = ChunkingPreview.fromLedger(ledger(rows),1000000);
        var factory = factory("recursive",95,MODEL);
        var optional = policy("",template(true));
        var required = policy("",template(false));
        assertThrows(IllegalStateException.class,()->factory.planTables(input,required,spec(factory,required),work()));
        var plan = factory.planTables(input,optional,spec(factory,optional),work());
        assertEquals("TABLE_KEY_OVER_BUDGET",plan.tableKeys().get(0).reason());
        assertTrue(plan.chunks().stream().allMatch(c -> c.strategy().equals("LOCATOR")));
        assertEquals("7".repeat(128),plan.chunks().stream().flatMap(c -> c.sources().stream())
                .filter(r -> r.unit()==18).map(input.ledger()::replay).collect(java.util.stream.Collectors.joining()));
    }

    @Test void fullMatrixAndControlledExport() {
        var matrix = new ArrayList<>(sample("").subList(0,2));
        for (String item : List.of("0007","0008"))
            for (String plant : List.of("上海","北京"))
                for (String supplier : List.of("甲","乙","丙"))
                    for (String month : List.of("2026-01","2026-02"))
                        matrix.add(new Row(matrix.size()+1,List.of(item,plant,supplier,month,
                                String.valueOf(matrix.size()),"现货")));
        var duplicate = new ArrayList<>(matrix);
        duplicate.add(new Row(27,List.of("0007","上海","甲","2026-01","999","现货")));
        var incomplete = new ArrayList<>(matrix);
        incomplete.set(25,new Row(26,List.of("0008","北京","丙","","25","现货")));
        var auto = policy("",null);
        var fixed = policy("",template(false));
        var cases = new LinkedHashMap<String,Object>();
        cases.put("matrix",result(matrix,auto,INFERRED));
        cases.put("quote",result(sample("2026-01"),fixed,DECLARED));
        cases.put("small",result(sample("2026-01"),auto,LOCATOR));
        cases.put("duplicate",result(duplicate,auto,LOCATOR));
        cases.put("missing",result(incomplete,auto,LOCATOR));
        cases.put("conflict",result(duplicate,fixed,REVIEW));
        cases.put("invalid",result(incomplete,fixed,REVIEW));
        if (Boolean.getBoolean("v9.export.synthetic"))
            new tools.jackson.databind.ObjectMapper().writeValue(Path.of("target","v9-table-results.json").toFile(),cases);
    }

    private Object result(List<Row> rows,TablePolicy policy,BusinessKeyPlan.Mode expected) {
        var input = ChunkingPreview.fromLedger(ledger(rows),1000000);
        var factory = factory("recursive",95,MODEL);
        factory.setMaxChunks(400);
        var baseline = input.ledger().document().text();
        var decision = policy.inspect(input.ledger(),()->{}).get(0);
        assertEquals(baseline,input.ledger().document().text());
        assertEquals(expected,decision.plan().mode());
        if (expected == REVIEW) {
            assertThrows(IllegalStateException.class,()->factory.planTables(input,policy,spec(factory,policy),work()));
            return Map.of("plan",decision.plan(),"fragments",List.of());
        }
        var plan = factory.planTables(input,policy,spec(factory,policy),work());
        assertEquals(decision.plan(),plan.tableKeys().get(0));
        return Map.of("plan",plan.tableKeys().get(0),"fragments",plan.chunks().stream().map(c -> c.sources()).toList());
    }

    @Test void rejectExcessCandidatesAndRepeatedHeaders() {
        var wide = new Row(1,Collections.nCopies(13,"物料编码"));
        assertEquals("KEY_SEARCH_LIMIT",BusinessKeyPlan.select(wide,Collections.nCopies(20,wide),List.of(),()->{}).reason());
        var rows = new ArrayList<>(sample("2026-01"));
        rows.add(new Row(6,rows.get(1).cells()));
        assertEquals("TABLE_REPEATED_HEADER",policy("",template(false)).inspect(ledger(rows),()->{}).get(0).plan().reason());
        var raw = new Row(1,List.of("物料编码","单价"));
        assertEquals("KEY_UNIT_MISSING",BusinessKeyPlan.select(raw,Collections.nCopies(20,raw),List.of(),()->{}).reason());
    }
}
