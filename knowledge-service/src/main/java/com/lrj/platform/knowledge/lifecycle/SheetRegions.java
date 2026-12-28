package com.lrj.platform.knowledge.lifecycle;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import static com.lrj.platform.knowledge.lifecycle.ParsedDocument.Row;

/** 按可见物理行分区。空白只触发检查，必须还能证明新的业务表头和后续数据。 */
final class SheetRegions {
    private static final Set<String> SUBJECTS = Set.of("物料编码","合同号","订单号","产品编码","客户编号","供应商编码");
    private static final Set<String> LABELS = Set.of("工厂","供应商","生效日期","数量","单位","规格","金额","单价",
            "名称","备注","行项目号","描述","说明","编码","价格","型号","币种","物料名称","客户名称");
    private SheetRegions() {}

    /** 仅省略已确认表间的空白布局行，不重排或重编号，未识别区域继续作为原块返回。 */
    static List<List<Row>> split(List<Row> rows) {
        var result = new ArrayList<List<Row>>();
        int start = 0, previous = -1;
        for (int i=0; i<rows.size(); i++) {
            var row = rows.get(i);
            if (row.cells().stream().allMatch(String::isBlank)) continue;
            if (previous >= start && row.number()-rows.get(previous).number() >= 3 && header(rows,i)) {
                result.add(rows.subList(start,previous+1));
                start = i;
            }
            previous = i;
        }
        result.add(rows.subList(start,rows.size()));
        return result;
    }

    private static boolean header(List<Row> rows,int index) {
        if (index+1 >= rows.size()) return false;
        var top = rows.get(index);
        var next = rows.get(index+1);
        if (top.number()+1 != next.number()) return false;
        boolean layered = top.cells().stream().map(BusinessKeyPlan::name).anyMatch("物料"::equals);
        int data = index+(layered ? 2 : 1);
        if (data >= rows.size()) return false;
        var labels = layered ? next.cells() : top.cells();
        var values = rows.get(data);
        if (values.number() != top.number()+data-index || labels.size()<2 || labels.size()!=values.cells().size())
            return false;
        boolean subject = false, companion = false;
        for (int c=0; c<labels.size(); c++) {
            String label = BusinessKeyPlan.name(labels.get(c));
            if (layered && c<top.cells().size() && "物料".equals(BusinessKeyPlan.name(top.cells().get(c)))
                    && "编码".equals(label)) label = "物料编码";
            if (SUBJECTS.contains(label) && !values.cells().get(c).isBlank()) subject = true;
            int unit = label.indexOf('(');
            if (LABELS.contains(unit>0 ? label.substring(0,unit) : label)) companion = true;
        }
        return subject && companion;
    }
}
