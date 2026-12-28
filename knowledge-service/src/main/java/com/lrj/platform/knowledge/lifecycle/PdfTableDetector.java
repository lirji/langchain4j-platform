package com.lrj.platform.knowledge.lifecycle;

import java.util.*;
import static com.lrj.platform.knowledge.lifecycle.SourceLedger.Box;

/** 只从带显式行号和稳定列起点的原生页提取局部网格，不重写原页。 */
public final class PdfTableDetector {
    static final Set<String> NUMBERS = Set.of("序号","行号","No","No.","#");
    private static final int MAX_REGIONS = 32;
    private PdfTableDetector() {}

    /** cells 保留每列的定位锚点，parts 保存完整的路径或分行区间。 */
    public record Line(List<Box> cells,List<List<Box>> parts) {
        public Line(List<Box> cells) { this(cells,cells.stream().map(List::of).toList()); }
        public Line {
            cells=List.copyOf(cells);
            parts=parts.stream().map(List::copyOf).toList();
            if (parts.size()!=cells.size()) throw new IllegalArgumentException("TABLE_SHAPE");
            for (int c=0;c<cells.size();c++) if (!cells.get(c).equals(parts.get(c).getFirst()))
                throw new IllegalArgumentException("TABLE_SHAPE");
        }

        static Line from(List<List<Box>> parts) {
            return new Line(parts.stream().map(List::getFirst).toList(),parts);
        }

        String text(String source,int column,String separator) {
            return parts.get(column).stream().map(box->value(source,box))
                    .collect(java.util.stream.Collectors.joining(separator));
        }
    }

    /** 同页区域按遇到表头的顺序编号。head/tail 表示与页边之间没有其他正文。 */
    public record Region(int block,int page,int index,String lane,List<String> header,List<Double> edges,
                         List<Line> rows,int first,int last,boolean head,boolean tail,
                         TablePolicy.PdfSeries series,Box caption,Parent parent) {
        Region(int block,int page,int index,String lane,List<String> header,List<Double> edges,
               List<Line> rows,int first,int last,boolean head,boolean tail,TablePolicy.PdfSeries series,Box caption) {
            this(block,page,index,lane,header,edges,rows,first,last,head,tail,series,caption,null);
        }
        Region(int block,int page,int index,String lane,List<String> header,List<Double> edges,
               List<Line> rows,int first,int last,boolean head,boolean tail) {
            this(block,page,index,lane,header,edges,rows,first,last,head,tail,null,null);
        }
        boolean inherited() { return series!=null && block!=series.firstBlock(); }
        public Region {
            header = List.copyOf(header);
            edges = List.copyOf(edges);
            rows = List.copyOf(rows);
        }
        TableContinuation.Edge edge(boolean end,boolean continuation) {
            var row = end ? rows.getLast() : rows.get(inherited() ? 1 : 0);
            double margin = end ? 1-row.cells.getFirst().bottom() : row.cells.getFirst().top();
            boolean units = header.stream().noneMatch(value -> Set.of("price","amount","单价","金额","数量","总价")
                    .contains(PdfGridRows.leaf(value).toLowerCase(Locale.ROOT)));
            return new TableContinuation.Edge(page,lane,null,series==null ? null : String.valueOf(series.table()),
                    null,series==null ? null : series.id()+"@"+series.revision(),inherited() ? List.of() : header,edges,
                    margin,units,false,continuation || inherited(),end ? last : first);
        }
    }

    /** 内表引用外表的具体行。只允许一层，外表不持有反向引用。 */
    public record Parent(Region outer,int row) {}

    public record Scan(List<Region> regions,boolean limited) {
        public Scan { regions = List.copyOf(regions); }
    }
    private static final Scan EMPTY = new Scan(List.of(),false);
    private static final Scan LIMITED = new Scan(List.of(),true);

    /** 一次识别整页。坐标覆盖不完整、方向不明、混合层及超限页不提交部分结果。 */
    static Scan detect(SourceLedger ledger,int block,List<Box> words,List<PdfGrid> grids,
                       TablePolicy.PdfSeries series,Region origin) {
        if (words.size()>8192) return LIMITED;
        if (words.size()<6 && series==null) return EMPTY;
        var source = ledger.document().blocks().get(block);
        var location = source.location();
        if (!ParsedDocument.PAGE.equals(source.kind()) || location.page()==null || location.page()<1
                || location.ocrChars()!=null && location.ocrChars()>0
                || location.rotation()!=null && location.rotation()!=0
                || location.extractionMethod()!=null && !PdfPageOcr.NATIVE.equals(location.extractionMethod()))
            return EMPTY;
        String text = source.text();
        int cursor = 0;
        var cuts = SourceLedger.boundaries(text);
        for (var word : words) {
            if (word.ocr()!=null || word.block()!=block || !text.substring(cursor,word.from()).isBlank()
                    || !cuts.get(word.from()) || !cuts.get(word.to())) return EMPTY;
            cursor = word.to();
        }
        if (!text.substring(cursor).isBlank()) return EMPTY;
        if (series!=null && grids.size()>1) return EMPTY;
        if (series!=null && grids.isEmpty())
            return unruled(block,location.page(),text,lines(words),series,origin);
        if (!grids.isEmpty()) return PdfGridRows.scan(text,location.page(),words,grids,series,origin);
        var lines = lines(words);
        var regions = new ArrayList<Region>();
        int attempts = 0;
        for (int r=0; r+2<lines.size(); r++) {
            var top = lines.get(r).cells;
            if (!NUMBERS.contains(value(text,top.getFirst()))) continue;
            // 仅将并排出现且各自有行号列的网格分栏。不凭大空白猜第二张表。
            var starts = new ArrayList<Integer>();
            for (int c=0; c<top.size(); c++) if (NUMBERS.contains(value(text,top.get(c)))) starts.add(c);
            attempts += starts.size();
            if (attempts>MAX_REGIONS) return LIMITED;
            starts.add(top.size());
            var candidates = new ArrayList<Region>();
            for (int lane=0; lane<starts.size()-1; lane++) {
                int left = starts.get(lane), right = starts.get(lane+1);
                if (right-left<2 || right-left>256) return EMPTY;
                double lo = left==0 ? 0 : mid(top,left);
                double hi = right==top.size() ? 1 : mid(top,right);
                var candidate = grid(block,location.page(),regions.size()+lane,lane+"/"+(starts.size()-1),
                        text,lines,r,top.subList(left,right),lo,hi);
                if (candidate==null) break;
                candidates.add(candidate);
            }
            if (candidates.size()==starts.size()-1) regions.addAll(candidates);
        }
        return new Scan(regions,false);
    }

    /** 无框且未重印表头时只接受同一受管页段。所有数据列逐行比对首页实测起点。 */
    private static Scan unruled(int block,int page,String text,List<Line> lines,
                                 TablePolicy.PdfSeries series,Region origin) {
        boolean inherited=block!=series.firstBlock();
        if (lines.size()<(inherited?2:4) || inherited && (origin==null || !series.equals(origin.series())
                || !origin.lane().equals("unruled/0"))) return EMPTY;
        var caption=lines.getFirst().cells().getFirst();
        for (var part:lines.getFirst().cells().subList(1,lines.getFirst().cells().size())) {
            caption=PdfGridRows.join(text,caption,part);
            if (caption==null) return EMPTY;
        }
        String marker=value(text,caption).replaceAll("\\s+"," ");
        int number=series.table();
        if (!(inherited ? Set.of("续表"+number,"续表 "+number,"Table "+number+" (continued)")
                : Set.of("表"+number,"表 "+number,"Table "+number)).contains(marker)) return EMPTY;
        var header=inherited?origin.rows().getFirst():lines.get(1);
        var anchors=header.cells();
        var names=series.header();
        if (!NUMBERS.contains(names.getFirst()) || anchors.size()!=names.size()
                || !inherited && !anchors.stream().map(b -> value(text,b)).toList().equals(names)) return EMPTY;
        var rows=new ArrayList<Line>();
        rows.add(header);
        int last=0;
        for (int i=inherited?1:2;i<lines.size();i++) {
            var cells=PdfGridRows.align(text,lines.get(i).cells(),anchors,names);
            if (cells.size()!=anchors.size()) return EMPTY;
            for (int c=0;c<cells.size();c++) {
                var word=cells.get(c);
                if (Math.abs(word.left()-anchors.get(c).left())>.005
                        || c>0 && word.left()<=cells.get(c-1).right()) return EMPTY;
            }
            String raw=value(text,cells.getFirst());
            if (!raw.matches("[1-9][0-9]{0,8}")) return EMPTY;
            int n=Integer.parseInt(raw);
            if (last>0 && last+1!=n) return EMPTY;
            last=n;
            rows.add(new Line(cells));
        }
        var first=rows.get(1).cells().getFirst();
        if (caption.bottom()>first.top() || first.top()-caption.bottom()>.18
                || Math.abs(caption.left()-first.left())>.02) return EMPTY;
        double left=anchors.getFirst().left(), width=anchors.getLast().right()-left;
        var edges=new ArrayList<Double>();
        for (int c=0;c<anchors.size();c++) {
            if (c>0 && anchors.get(c-1).right()>=anchors.get(c).left()) return EMPTY;
            edges.add((anchors.get(c).left()-left)/width);
        }
        edges.add(1d);
        return new Scan(List.of(new Region(block,page,0,"unruled/0",names,edges,rows,last-rows.size()+2,
                last,true,true,series,caption)),false);
    }

    private static double mid(List<Box> top,int c) {
        return (top.get(c-1).right()+top.get(c).left())/2;
    }

    private static Region grid(int block,int page,int index,String lane,String text,List<Line> lines,
                               int start,List<Box> top,double lo,double hi) {
        var names = top.stream().map(b -> value(text,b)).toList();
        if (names.stream().anyMatch(String::isBlank) || names.stream().distinct().count()!=names.size()) return null;
        var rows = new ArrayList<Line>();
        int number = 0;
        double right = 0;
        boolean head = true, tail = true, ended = false;
        for (int r=0; r<lines.size(); r++) {
            List<Box> cells = new ArrayList<>();
            for (var b : lines.get(r).cells) {
                if (b.right()<=lo || b.left()>=hi) continue;
                if (b.left()<lo || b.right()>hi) return null;
                cells.add(b);
            }
            if (cells.isEmpty()) continue;
            if (r<start) { head=false; continue; }
            if (ended) { tail=false; break; }
            if (r>start && cells.size()>top.size() && value(text,cells.getFirst()).matches("[0-9]+")) {
                cells = PdfGridRows.align(text,cells,top,names);
                if (cells.isEmpty()) return null;
            }
            boolean aligned = cells.size()==top.size();
            for (int c=0; aligned && c<cells.size(); c++) {
                var b = cells.get(c);
                aligned = Math.abs(b.left()-top.get(c).left())<=.005
                        && (c==0 || b.left()>cells.get(c-1).right());
            }
            if (r>start) {
                String raw = value(text,cells.getFirst());
                if (!aligned || !raw.matches("[1-9][0-9]{0,8}")) {
                    // 新正文或下一张表终止当前表。缺格数字行不能作为已验证网格的一部分。
                    if (raw.matches("[0-9]+")) return null;
                    ended=true;
                    tail=false;
                    continue;
                }
                int next = Integer.parseInt(raw);
                if (number!=0 && next!=number+1) return null;
                number=next;
            } else if (!aligned) return null;
            right = Math.max(right,cells.getLast().right());
            rows.add(new Line(cells));
        }
        if (rows.size()<3) return null;
        double left = top.getFirst().left();
        var edges = new ArrayList<Double>();
        for (var b : top) edges.add((b.left()-left)/(right-left));
        edges.add(1d);
        return new Region(block,page,index,lane,names,edges,rows,number-rows.size()+2,number,head,tail);
    }

    static String value(String text,Box b) { return text.substring(b.from(),b.to()).strip(); }

    private static List<Line> lines(List<Box> words) {
        var sorted = words.stream().sorted(Comparator.comparingDouble(Box::bottom)).toList();
        var lines = new ArrayList<Line>();
        var cells = new ArrayList<Box>();
        for (var box : sorted) {
            if (!cells.isEmpty()) {
                var first = cells.getFirst();
                if (box.bottom()-first.bottom() > (first.bottom()-first.top())/2) {
                    lines.add(line(cells));
                    cells.clear();
                }
            }
            cells.add(box);
        }
        lines.add(line(cells));
        return lines;
    }

    private static Line line(List<Box> cells) {
        cells.sort(Comparator.comparingDouble(Box::left));
        return new Line(cells);
    }
}
