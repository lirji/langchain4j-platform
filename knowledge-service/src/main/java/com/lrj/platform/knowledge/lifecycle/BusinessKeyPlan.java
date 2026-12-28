package com.lrj.platform.knowledge.lifecycle;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static com.lrj.platform.knowledge.lifecycle.ParsedDocument.Row;

/** 对已经分区且表头可信的单张可见表选键。只认可字典内的明确业务维度。 */
public record BusinessKeyPlan(Mode mode, List<Integer> columns, String reason) {
    public enum Mode { DECLARED, INFERRED, LOCATOR, REVIEW }
    private static final List<String> SUBJECTS = List.of("物料编码","合同号","订单号");
    private static final List<String> QUALIFIERS = List.of("工厂","供应商","生效日期","规格","行项目号");
    private static final Map<String,String> ALIASES = Map.of("物料编号","物料编码","生效期","生效日期");

    public BusinessKeyPlan {
        columns = List.copyOf(columns);
    }

    /** 声明键使用服务端已绑定的列次序。空列表表示无模板，不能由原件选择模板。 */
    public static BusinessKeyPlan select(Row header, List<Row> data, List<Integer> declared, Runnable checkpoint) {
        boolean explicit = !declared.isEmpty();
        var columns = new ArrayList<>(declared);
        if (!explicit) {
            if (data.size() < 20) return reject(false,"KEY_TOO_FEW_ROWS");
            var names = header.cells().stream().map(BusinessKeyPlan::name).toList();
            if (names.stream().filter(n -> SUBJECTS.contains(n) || QUALIFIERS.contains(n)).count() > 12)
                return reject(false,"KEY_SEARCH_LIMIT");
            if (names.stream().anyMatch(Set.of("单价","数量","金额","总价")::contains))
                return reject(false,"KEY_UNIT_MISSING");
            for (String subject : SUBJECTS) {
                if (!names.contains(subject)) continue;
                if (!columns.isEmpty() || names.indexOf(subject) != names.lastIndexOf(subject))
                    return reject(false,"KEY_AMBIGUOUS");
                columns.add(names.indexOf(subject));
            }
            if (columns.isEmpty()) return reject(false,"KEY_NO_SUBJECT");
            for (String role : QUALIFIERS) {
                if (!names.contains(role)) continue;
                if (names.indexOf(role) != names.lastIndexOf(role)) return reject(false,"KEY_AMBIGUOUS");
                columns.add(names.indexOf(role));
            }
        }
        if (columns.size() > (explicit ? 8 : 4) || data.size() > 1_000_000)
            return reject(explicit,"KEY_SEARCH_LIMIT");
        if (data.isEmpty() || Set.copyOf(columns).size() != columns.size()
                || columns.stream().anyMatch(i -> i < 0 || i >= header.cells().size() || header.cells().get(i).isBlank()))
            return reject(explicit,"KEY_INVALID");
        var seen = new HashSet<List<String>>();
        for (Row row : data) {
            checkpoint.run();
            if (row.cells().equals(header.cells()) || row.cells().size() != header.cells().size() || row.cells().stream().anyMatch(
                    value -> Set.of("合计","小计","总计","备注").contains(value.strip())))
                return reject(explicit,"KEY_AMBIGUOUS");
            var tuple = columns.stream().map(row.cells()::get).toList();
            if (tuple.stream().anyMatch(String::isBlank)) return reject(explicit,"KEY_INCOMPLETE");
            if (!seen.add(tuple)) return reject(explicit,"KEY_COLLISION");
        }
        return new BusinessKeyPlan(explicit ? Mode.DECLARED : Mode.INFERRED,columns,"OK");
    }

    static String name(String text) {
        String normalized = Normalizer.normalize(text.strip(), Normalizer.Form.NFKC);
        return ALIASES.getOrDefault(normalized,normalized);
    }

    private static BusinessKeyPlan reject(boolean explicit, String reason) {
        return new BusinessKeyPlan(explicit ? Mode.REVIEW : Mode.LOCATOR,List.of(),reason);
    }
}
