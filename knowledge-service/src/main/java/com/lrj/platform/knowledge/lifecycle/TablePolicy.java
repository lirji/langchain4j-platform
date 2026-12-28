package com.lrj.platform.knowledge.lifecycle;

import com.lrj.platform.knowledge.generation.GenerationSpec;
import java.util.*;
import static com.lrj.platform.knowledge.lifecycle.BusinessKeyPlan.*;

/** 服务端按分区和导入类型冻结的表格策略。文件名、正文和上传参数均不参与选模板。 */
public final class TablePolicy {
    public enum Format { LITERAL, YEAR_MONTH }
    public record Key(int column,Format format) {
        public Key {
            if (column < 1 || format == null) throw invalid();
        }
    }

    /** 每一列按原列号声明完整路径，包含原始单位，同名字段不按名称猜测。 */
    public record Template(String id,int revision,List<List<String>> paths,List<Key> keys,boolean allowLocator) {
        public Template {
            paths = paths.stream().map(path -> path.stream().map(BusinessKeyPlan::name).toList()).toList();
            keys = List.copyOf(keys);
            if (!id.matches("[a-zA-Z0-9_.-]{1,96}") || revision < 1 || paths.isEmpty()
                    || paths.stream().anyMatch(p -> p.isEmpty() || p.size()>4 || p.stream().anyMatch(String::isBlank))
                    || keys.isEmpty() || keys.size()>8 || keys.stream().map(Key::column).distinct().count()!=keys.size())
                throw invalid();
            for (var key : keys) if (key.column()>paths.size()) throw invalid();
        }
    }

    /** 显式指定块、工作表与表头深度。模板为空表示仅确认结构。 */
    public record Binding(int block,String sheet,int depth,Template template) {
        public Binding {
            if (block < 0 || sheet == null || depth < 0 || depth > 4 || template != null && depth == 0)
                throw invalid();
            if (template != null && template.paths.stream().anyMatch(p -> p.size() > depth)) throw invalid();
        }
    }

    public record Decision(TableRegion region,BusinessKeyPlan plan,boolean allowLocator) {}
    private final Map<Integer,Binding> bindings;
    /** 仅受信导入配置能声明无重印表头的连续页段。表号和完整列名须在原件中再次核实。 */
    public record PdfSeries(int firstBlock,int lastBlock,String id,int revision,int table,List<String> header) {
        public PdfSeries {
            header=List.copyOf(header);
            if (firstBlock<0 || lastBlock<=firstBlock || lastBlock>=500 || table<=0 || revision<1
                    || !id.matches("[A-Za-z0-9_.-]{1,96}") || header.size()<2 || header.size()>31
                    || header.stream().anyMatch(String::isBlank) || new HashSet<>(header).size()!=header.size())
                throw invalid();
        }
    }

    private final Map<Integer,PdfSeries> series;
    /** 指定的续表页段不可静默回退为无表头的正文。 */
    public boolean requiresPdfSeries() { return !series.isEmpty(); }

    Map<Integer,PdfSeries> series() { return series; }
    private final String digest;

    /** 绑定到单个可信来源；同一区块冲突或同一模板 ID 对应不同内容在初始化时失败。 */
    public TablePolicy(String partition,String sourceType,List<Binding> approved) {
        this(partition,sourceType,approved,List.of());
    }

    /** 一个物理块最多属于一个模板，防止候选被后出现的配置覆盖。 */
    public TablePolicy(String partition,String sourceType,List<Binding> approved,List<PdfSeries> pdf) {
        if (partition.isBlank() || sourceType.isBlank()) throw invalid();
        var entries = new TreeMap<Integer,Binding>();
        var ids = new HashMap<String,Template>();
        for (var b : approved) {
            if (entries.put(b.block,b)!=null) throw invalid();
            var t = b.template;
            if (t != null && !ids.computeIfAbsent(t.id,k -> t).equals(t)) throw invalid();
        }
        bindings = Map.copyOf(entries);
        var fields = new ArrayList<>(List.of("table-policy/3",partition,sourceType));
        for (var b : entries.values()) {
            fields.addAll(List.of(String.valueOf(b.block),b.sheet,String.valueOf(b.depth)));
            var t = b.template;
            fields.add(t == null ? "" : t.id);
            if (t == null) continue;
            fields.addAll(List.of(String.valueOf(t.revision),String.valueOf(t.allowLocator),String.valueOf(t.paths.size())));
            for (var path : t.paths) fields.add(GenerationSpec.hash(path));
            fields.add(String.valueOf(t.keys.size()));
            for (var key : t.keys) fields.add(key.column+":"+key.format.name());
        }
        var bound=new TreeMap<Integer,PdfSeries>();
        var definitions=new HashMap<String,PdfSeries>();
        for (var item:pdf) {
            if (ids.containsKey(item.id) || definitions.put(item.id,item)!=null) throw invalid();
            for (int i=item.firstBlock;i<=item.lastBlock;i++)
                if (entries.containsKey(i) || bound.put(i,item)!=null) throw invalid();
        }
        series=Map.copyOf(bound);
        fields.add("pdf-series/1");
        for (var item:definitions.values().stream().sorted(Comparator.comparingInt(PdfSeries::firstBlock)).toList())
            fields.addAll(List.of(String.valueOf(item.firstBlock),String.valueOf(item.lastBlock),item.id,
                    String.valueOf(item.revision),String.valueOf(item.table),GenerationSpec.hash(item.header)));
        digest = GenerationSpec.hash(fields);
    }

    /** 用于 GenerationSpec.Artifacts.templates，任一绑定变化都要重新生成规格。 */
    public String digest() { return digest; }

    /** 观察入口只计算计划，不改写任何输入片。整份文档共享候选行检查额度。 */
    public Map<Integer,Decision> inspect(SourceLedger ledger,Runnable checkpoint) {
        var result = new TreeMap<Integer,Decision>();
        var spans = ledger.merges().stream().collect(java.util.stream.Collectors.groupingBy(SourceLedger.Merge::block));
        var doc = ledger.document();
        if (!series.isEmpty() && (!"pdf".equalsIgnoreCase(doc.format())
                || doc.blocks().stream().anyMatch(b -> !ParsedDocument.PAGE.equals(b.kind()))
                || series.keySet().stream().anyMatch(i -> i>=doc.blocks().size())))
            throw new IllegalStateException("TABLE_BINDING_MISMATCH");
        var restricted = new HashSet<ParsedDocument.Location>();
        for (var warning : doc.warnings()) {
            if (Set.of(ParsingWarnings.HIDDEN_CONTENT,ParsingWarnings.FORMULA_EXCLUDED,
                    ParsingWarnings.FORMULA_CACHE).contains(warning.code())) restricted.add(warning.location());
        }
        // 解析器按工作表记录权限和公式告警，子表不能因行号范围变化失去限制。
        var restrictedSheets = restricted.stream().map(ParsedDocument.Location::sheet)
                .filter(Objects::nonNull).collect(java.util.stream.Collectors.toSet());
        int remaining = 1_000_000;
        for (int i=0; i<doc.blocks().size(); i++) {
            var block = doc.blocks().get(i);
            if (!ParsedDocument.TABLE.equals(block.kind())) continue;
            checkpoint.run();
            var binding = bindings.get(i);
            if (binding != null && !binding.sheet.equals(Objects.toString(block.location().sheet(),"")))
                throw new IllegalStateException("TABLE_BINDING_MISMATCH");
            int depth = binding == null ? 0 : binding.depth;
            var rows = block.rows();
            boolean irregular = rows.size() <= depth || rows.stream().anyMatch(row ->
                    row.cells().size() != rows.getFirst().cells().size() || row.cells().isEmpty());
            var region = TableRegion.read(i,block,irregular ? 0 : depth,spans.getOrDefault(i,List.of()));
            var t = binding == null ? null : binding.template;
            BusinessKeyPlan plan;
            if (irregular) plan = rejected(t,"TABLE_SHAPE");
            else if (depth == 0) plan = rejected(null,"TABLE_HEADER_UNCERTAIN");
            else if (restricted.contains(block.location()) || restrictedSheets.contains(block.location().sheet())) plan = rejected(t,"TABLE_VISIBILITY_UNCERTAIN");
            else if (unresolvedGap(rows)) plan = rejected(t,"TABLE_REGION_UNCERTAIN");
            else if (region.data().size() > remaining) plan = rejected(t,"KEY_SEARCH_LIMIT");
            else {
                remaining -= region.data().size();
                var headings = block.rows().subList(0,depth).stream().map(ParsedDocument.Row::cells).toList();
                if (region.data().stream().anyMatch(row -> headings.contains(row.cells())))
                    plan = rejected(t,"TABLE_REPEATED_HEADER");
                else plan = select(region,t,checkpoint);
            }
            // 模板结构失效时连表头深度也不再可信，定位回退须包含首行。
            if (plan.mode() == Mode.LOCATOR && Set.of("TABLE_SCHEMA_DRIFT","TABLE_VISIBILITY_UNCERTAIN","TABLE_REGION_UNCERTAIN",
                    "TABLE_HEADER_UNCERTAIN","KEY_SEARCH_LIMIT").contains(plan.reason()) && depth != 0)
                region = TableRegion.read(i,block,0,List.of());
            result.put(i,new Decision(region,plan,t == null || t.allowLocator));
        }
        if (!result.keySet().containsAll(bindings.keySet())) throw new IllegalStateException("TABLE_BINDING_MISMATCH");
        return Map.copyOf(result);
    }

    /** 无法确认边界时保留全部原行，不能把前表的授权模板套到后表。 */
    private static boolean unresolvedGap(List<ParsedDocument.Row> rows) {
        int previous = 0;
        for (var row : rows) {
            if (row.cells().stream().allMatch(String::isBlank)) continue;
            if (previous > 0 && row.number()-previous>=3) return true;
            previous = row.number();
        }
        return false;
    }

    private static BusinessKeyPlan select(TableRegion region,Template t,Runnable checkpoint) {
        if (t == null) {
            if (region.columns().stream().anyMatch(c -> c.path().isEmpty())) return rejected(null,"TABLE_HEADER_UNCERTAIN");
            return BusinessKeyPlan.select(region.roles(),region.data(),List.of(),checkpoint);
        }
        var actual = region.columns().stream().map(c -> c.path().stream().map(BusinessKeyPlan::name).toList()).toList();
        if (!actual.equals(t.paths)) return rejected(t,"TABLE_SCHEMA_DRIFT");
        var declared = t.keys.stream().map(k -> k.column-1).toList();
        var plan = BusinessKeyPlan.select(region.header(),region.data(),declared,checkpoint);
        if (plan.mode() == Mode.REVIEW) return rejected(t,plan.reason());
        for (var key : t.keys) {
            if (key.format != Format.YEAR_MONTH) continue;
            for (var row : region.data()) {
                checkpoint.run();
                if (!row.cells().get(key.column-1).matches("[0-9]{4}-(0[1-9]|1[0-2])"))
                    return rejected(t,"TABLE_FORMAT_INVALID");
            }
        }
        return plan;
    }

    private static BusinessKeyPlan rejected(Template template,String reason) {
        return new BusinessKeyPlan(template == null || template.allowLocator ? Mode.LOCATOR : Mode.REVIEW,List.of(),reason);
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("TABLE_POLICY_INVALID"); }
}
