package com.lrj.platform.knowledge.lifecycle;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import static com.lrj.platform.knowledge.lifecycle.ParsedDocument.*;
import static org.junit.jupiter.api.Assertions.*;

class TableFragmentV9Test {
    private final Row header = new Row(1,List.of("物料编码","工厂","供应商","生效日期","单价（元/件）","说明"));
    private final List<Integer> keys = List.of(0,1,2,3);

    @Test void validateAllDimensionsEvenIfPriceUnique() {
        var rows = new ArrayList<Row>();
        for (String item : List.of("0007","0008"))
            for (String plant : List.of("上海","北京"))
                for (String supplier : List.of("甲","乙","丙"))
                    for (String month : List.of("2026-01","2026-02"))
                        rows.add(new Row(rows.size()+2,List.of(item,plant,supplier,month,""+rows.size(),"说明")));
        Collections.shuffle(rows,new Random(8537));
        assertEquals(keys,BusinessKeyPlan.select(header,rows,List.of(),() -> {}).columns());
        rows.add(rows.getFirst());
        assertEquals(BusinessKeyPlan.Mode.LOCATOR,BusinessKeyPlan.select(header,rows,List.of(),() -> {}).mode());
        assertEquals(BusinessKeyPlan.Mode.REVIEW,BusinessKeyPlan.select(header,rows,keys,() -> {}).mode());
    }

    @Test void escapedLongValueRetainsEveryKey() {
        String text = "e\u0301,😃\"说明\r\n".repeat(100);
        var rows = List.of(new Row(9,List.of("0007","北京","甲","2026-01","120.00",text)));
        assertEquals(BusinessKeyPlan.Mode.LOCATOR,BusinessKeyPlan.select(header,rows,List.of(),() -> {}).mode());
        var result = TableFragmenter.split(header,rows,keys,80,200,String::length,() -> {});
        assertTrue(result.fragments().size() > 3);
        int offset = 0;
        for (var f : result.fragments()) {
            assertTrue(f.rendered().contains("0007,北京,甲,2026-01"));
            assertTrue(f.rendered().length() <= 80);
            if (f.column() == 5) assertTrue(f.rendered().contains("单价（元/件）\n120.00"));
            else {
                assertEquals(offset,f.from());
                assertTrue(f.rendered().endsWith(csv(List.of(text.substring(offset,f.to())))));
                offset = f.to();
            }
        }
        assertEquals(text.length(),offset);
        assertThrows(IllegalStateException.class, () -> TableFragmenter.split(header,rows,keys,10,500,String::length,() -> {}));
        assertThrows(DocumentParsingException.class, () -> TableFragmenter.split(header,rows,keys,80,1,String::length,() -> {}));
    }
}
