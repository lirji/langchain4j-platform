package com.lrj.platform.knowledge.lifecycle;

import java.util.*;
import static com.lrj.platform.knowledge.lifecycle.PdfTableDetector.*;
import static com.lrj.platform.knowledge.lifecycle.SourceLedger.Box;
import static com.lrj.platform.knowledge.lifecycle.TableContinuation.Outcome;

/** 整份 PDF 的只读表区视图。行号连续可关联表，只有双侧续写标记和一致身份才能关联描述。 */
public record PdfTables(List<Region> regions,List<Boundary> boundaries,Set<Integer> limitedBlocks) {
    public enum RowAction { INDEPENDENT, DESCRIPTION, REVIEW }
    public record Boundary(Region left,Region right,TableContinuation.Decision decision,RowAction action) {}
    /** 来源按页、表头、数据行保存。断行时不拼数字、不改变任何原值。 */
    public record Field(List<Box> parts,boolean heading) {
        public Field { parts=List.copyOf(parts); }
    }
    public record RecordRow(List<Box> required,boolean continued,List<Field> fields) {
        public RecordRow(List<Box> required,boolean continued) {
            this(required,continued,required.stream().map(b->new Field(List.of(b),false)).toList());
        }
        public RecordRow {
            required=List.copyOf(required);
            fields=List.copyOf(fields);
        }
    }
    public PdfTables {
        regions = List.copyOf(regions);
        boundaries = List.copyOf(boundaries);
        limitedBlocks = Set.copyOf(limitedBlocks);
    }

    /** 仅扫描已验证的原件账本。 */
    public static PdfTables inspect(SourceLedger ledger,Runnable checkpoint) {
        return inspect(ledger,null,checkpoint);
    }

    /** 配置声明的页段必须完整验证，失败时不向规划器交付半条关联链。 */
    public static PdfTables inspect(SourceLedger ledger,TablePolicy policy,Runnable checkpoint) {
        var series = policy==null ? Map.<Integer,TablePolicy.PdfSeries>of() : policy.series();
        int verified=0;
        var byBlock = ledger.boxes().stream().collect(java.util.stream.Collectors.groupingBy(Box::block));
        var grids = ledger.grids().stream().collect(java.util.stream.Collectors.groupingBy(PdfGrid::block));
        var blocked = new HashSet<Integer>();
        for (var warning:ledger.document().warnings())
            if (ParsingWarnings.PDF_GRID_UNCERTAIN.equals(warning.code())) blocked.add(warning.location().page());
        var regions = new ArrayList<Region>();
        var links = new ArrayList<Boundary>();
        var limited = new TreeSet<Integer>();
        var tails = new HashMap<String,Region>();
        var origins = new IdentityHashMap<Region,Region>();
        for (int i=0; i<ledger.document().blocks().size(); i++) {
            checkpoint.run();
            var binding=series.get(i);
            if (blocked.contains(ledger.document().blocks().get(i).location().page())) {
                tails.clear();
                continue;
            }
            var previous=tails.getOrDefault("grid/0",tails.get("unruled/0"));
            var scan = PdfTableDetector.detect(ledger,i,byBlock.getOrDefault(i,List.of()),grids.getOrDefault(i,List.of()),
                    binding,previous==null ? null : origins.getOrDefault(previous,previous));
            if (binding!=null && scan.regions().size()==1 && binding.firstBlock()==i) verified++;
            if (scan.limited()) limited.add(i);
            var current = scan.regions();
            regions.addAll(current);
            var heads = current.stream().filter(Region::head).toList();
            var ends = current.stream().filter(Region::tail).toList();
            // 同栏两侧都必须唯一。禁止 Map 覆盖候选后把歧义变成唯一匹配。
            if (heads.size()*tails.size()>64 || heads.stream().map(Region::lane).distinct().count()!=heads.size()
                    || ends.stream().map(Region::lane).distinct().count()!=ends.size()) {
                limited.add(i);
                tails.clear();
            }
            for (var right : heads) {
                var left = tails.get(right.lane());
                if (left==null || !Objects.equals(left.series(),right.series())) continue;
                var first = origins.getOrDefault(left,left);
                var action = rowAction(ledger,left,right);
                var edge = right.edge(false,action==RowAction.DESCRIPTION);
                var decision = TableContinuation.resolve(first.edge(true,false),List.of(left.edge(true,false)),
                        List.of(edge)).getFirst();
                if (!sameLane(first,right) || !sameLane(left,right))
                    decision = new TableContinuation.Decision(0,0,0,Outcome.SEPARATE);
                if (decision.outcome()==Outcome.JOIN) {
                    origins.put(right,first);
                    if (right.inherited()) verified++;
                }
                else if (action==RowAction.DESCRIPTION) action=RowAction.REVIEW;
                links.add(new Boundary(left,right,decision,action));
            }
            tails.clear();
            if (!limited.contains(i)) for (var region : ends) tails.put(region.lane(),region);
        }
        if (verified!=series.size()) throw new IllegalStateException("TABLE_SERIES_UNVERIFIED");
        return new PdfTables(regions,links,limited);
    }

    private static boolean sameLane(Region a,Region b) {
        return Math.abs(a.rows().get(1).cells().getFirst().left()
                -b.rows().get(1).cells().getFirst().left())<=.020000000001;
    }

    private static RowAction rowAction(SourceLedger ledger,Region a,Region b) {
        if (a.last()!=b.first()) return RowAction.INDEPENDENT;
        if (!a.header().equals(b.header()) || a.header().size()!=3
                || !Set.of("物料编码","订单号","合同号","SKU").contains(a.header().get(1))
                || !Set.of("描述","说明","Description").contains(a.header().getLast())) return RowAction.REVIEW;
        var left = a.rows().getLast().cells();
        var right = b.rows().get(1).cells();
        String x = ledger.document().blocks().get(a.block()).text();
        String y = ledger.document().blocks().get(b.block()).text();
        String before=a.rows().getLast().text(x,2," "), after=b.rows().get(1).text(y,2," ");
        boolean marked = before.endsWith("下页续") && after.startsWith("接上页")
                || before.endsWith("[more]") && after.startsWith("[continued]");
        String key = value(x,left.get(1));
        if (!marked || key.isBlank() || !key.equals(value(y,right.get(1)))
                || before.codePoints().anyMatch(Character::isDigit) || after.codePoints().anyMatch(Character::isDigit))
            return RowAction.REVIEW;
        return RowAction.DESCRIPTION;
    }

    /** 每个物理行只进入一个证据组，跨页描述带齐两页的真实表头与原始键。 */
    public List<RecordRow> records() {
        var next = new IdentityHashMap<Region,Region>();
        var skip = Collections.newSetFromMap(new IdentityHashMap<Region,Boolean>());
        for (var link : boundaries) if (link.action==RowAction.DESCRIPTION && link.decision.outcome()==Outcome.JOIN) {
            next.put(link.left,link.right);
            skip.add(link.right);
        }
        var nested=new IdentityHashMap<Region,Integer>();
        for (var child:regions) if (child.parent()!=null)
            nested.put(child.parent().outer(),child.parent().row());
        var result = new ArrayList<RecordRow>();
        for (var region : regions) {
            for (int i=skip.contains(region) ? 2 : 1; i<region.rows().size(); i++) {
                var fields=new ArrayList<Field>();
                if (nested.getOrDefault(region,-1)==i) continue;
                if (region.parent()!=null) append(fields,region.parent().outer(),region.parent().row());
                append(fields,region,i);
                var continuation = i==region.rows().size()-1 ? next.get(region) : null;
                if (continuation!=null) append(fields,continuation,1);
                // 共用父标题在多个显示路径中出现，证据只保留其唯一物理来源。
                var unique=new LinkedHashSet<Box>();
                for (var field:fields) unique.addAll(field.parts());
                result.add(new RecordRow(List.copyOf(unique),continuation!=null,fields));
            }
        }
        return List.copyOf(result);
    }

    private static void append(List<Field> fields,Region region,int row) {
        for (var path:region.rows().getFirst().parts()) fields.add(new Field(path,true));
        if (region.caption()!=null) fields.add(new Field(List.of(region.caption()),false));
        for (var parts:region.rows().get(row).parts()) fields.add(new Field(parts,false));
    }
}
