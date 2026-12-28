package com.lrj.platform.knowledge.lifecycle;

import java.util.*;
import static com.lrj.platform.knowledge.lifecycle.PdfTableDetector.*;
import static com.lrj.platform.knowledge.lifecycle.SourceLedger.Box;

/** 以词框完整落入网格为必要条件，禁止跨分隔线拼单元格。 */
final class PdfGridRows {
    private PdfGridRows() {}

    static Scan scan(String text,int page,List<Box> words,List<PdfGrid> grids,
                     TablePolicy.PdfSeries series,Region origin) {
        // 交叠网格只允许完全包在一个描述格内、且能独立验证的单层子表。
        for (int i=0;i<grids.size();i++) for (int j=0;j<i;j++) {
            var a=grids.get(i);
            var b=grids.get(j);
            if (Math.max(a.x().getFirst(),b.x().getFirst())<Math.min(a.x().getLast(),b.x().getLast())
                    && Math.max(a.y().getFirst(),b.y().getFirst())<Math.min(a.y().getLast(),b.y().getLast()))
                return grids.size()==2 && series==null ? nested(text,page,words,b,a) : new Scan(List.of(),false);
        }
        var regions = new ArrayList<Region>();
        var assigned = new HashSet<Box>();
        for (var grid:grids) {
            var region = extract(grid,page,text,words,assigned,regions.size(),series,origin);
            if (region==null) return new Scan(List.of(),false);
            regions.add(region);
        }
        return new Scan(regions,false);
    }

    private static Scan nested(String text,int page,List<Box> words,PdfGrid outer,PdfGrid inner) {
        var empty=new Scan(List.of(),false);
        double l=inner.x().getFirst(), r=inner.x().getLast(), t=inner.y().getFirst(), b=inner.y().getLast();
        int row=outer.row(t), col=outer.column(l);
        if (row<1 || col<1 || outer.row(b)!=row || outer.column(r)!=col
                || outer.x().get(col)>=l || outer.y().get(row)>=t) return empty;
        var outside=new ArrayList<Box>();
        var inside=new ArrayList<Box>();
        for (var word:words) {
            if (word.left()>=l && word.right()<=r && word.top()>=t && word.bottom()<=b) inside.add(word);
            else if (word.right()<=l || word.left()>=r || word.bottom()<=t || word.top()>=b) outside.add(word);
            else return empty;
        }
        var assigned=new HashSet<Box>();
        var a=extract(outer,page,text,outside,assigned,0,null,null);
        var child=extract(inner,page,text,inside,assigned,1,null,null);
        if (a==null || child==null || !Set.of("Description","描述","说明","备注").contains(leaf(a.header().get(col))))
            return empty;
        int depth=outer.y().size()-a.rows().size();
        if (row<depth || outer.spans().stream().anyMatch(s -> s.row()<=row && row<s.endRow()
                && s.column()<=col && col<s.endColumn())) return empty;
        // 子表不能单独跨页。外表标签与每个子行共同组成必需集合。
        var parent=new Region(a.block(),page,0,"outer",a.header(),a.edges(),a.rows(),a.first(),a.last(),false,false);
        var nested=new Region(child.block(),page,1,"inner",child.header(),child.edges(),child.rows(),child.first(),
                child.last(),false,false,null,null,new Parent(parent,row-depth+1));
        return new Scan(List.of(parent,nested),false);
    }

    private static Region extract(PdfGrid grid,int page,String text,List<Box> words,Set<Box> assigned,int index,
                                  TablePolicy.PdfSeries series,Region origin) {
        var x=grid.x();
        var y=grid.y();
        int width=x.size()-1, height=y.size()-1;
        boolean head=true,tail=true;
        boolean inherited=series!=null && grid.block()!=series.firstBlock();
        if (inherited && (origin==null || !series.equals(origin.series()) || width!=origin.header().size())) return null;
        // 表头层数只能由明确跨行的行号格给出，不能把首条报价提升为第二层表头。
        int depth=inherited ? 0 : 1;
        var anchors=grid.anchors();
        for (var span:grid.spans()) if (span.row()==0 && span.column()==0 && !inherited) depth=span.endRow();
        if (depth>4 || !inherited && height-depth<2) return null;
        for (var span:grid.spans()) {
            if (span.row()<depth) {
                if (span.endRow()>depth || span.column()==0 && span.endColumn()>1) return null;
            } else if (span.column()==0 || span.endColumn()!=span.column()+1) return null;
        }
        Box caption=null;
        var cells=new HashMap<Integer,List<Box>>();
        for (var word:words) {
            if (series!=null && word.bottom()<=y.getFirst()) {
                if (word.left()<x.getFirst() || word.right()>x.getLast() || y.getFirst()-word.bottom()>.06) return null;
                caption=caption==null ? word : join(text,caption,word);
                if (caption==null) return null;
                continue;
            }
            if (word.right()<=x.getFirst() || word.left()>=x.getLast()) continue;
            if (word.bottom()<=y.getFirst()) { head=false; continue; }
            if (word.top()>=y.getLast()) { tail=false; continue; }
            int col=grid.column(word.left()), row=grid.row(word.top());
            int endCol=grid.column(Math.nextDown(word.right())), endRow=grid.row(Math.nextDown(word.bottom()));
            if (col<0 || row<0 || endCol<0 || endRow<0 || anchors[row][col]!=anchors[endRow][endCol]
                    || !assigned.add(word)) return null;
            var parts=cells.computeIfAbsent(anchors[row][col],unused->new ArrayList<>());
            if (parts.isEmpty()) parts.add(word);
            else {
                var previous=parts.getLast();
                if (word.top()>=previous.bottom()) {
                    // 另一列的值可能位于两行文字之间。只组合渲染文本，不扩大原文引用区间。
                    if (parts.size()>=64) return null;
                    parts.add(word);
                } else {
                    var joined=join(text,previous,word);
                    if (joined==null) return null;
                    parts.set(parts.size()-1,joined);
                }
            }
        }
        var rows=new ArrayList<Line>();
        if (series!=null) {
            if (caption==null) return null;
            String marker=value(text,caption).replaceAll("\\s+"," ");
            int n=series.table();
            if (!(inherited ? Set.of("续表"+n,"续表 "+n,"Table "+n+" (continued)")
                    : Set.of("表"+n,"表 "+n,"Table "+n)).contains(marker)) return null;
        }
        if (inherited) rows.add(origin.rows().getFirst());
        else {
            var paths=new ArrayList<List<Box>>();
            int expanded=0;
            for (int c=0;c<width;c++) {
                var path=new ArrayList<Box>();
                for (int r=0;r<depth;r++) {
                    if (r>0 && anchors[r][c]==anchors[r-1][c]) continue;
                    var labels=cells.get(anchors[r][c]);
                    if (labels==null || labels.size()!=1) return null;
                    var label=labels.getFirst();
                    // 原标签中的路径分隔符不能伪装成物理合并关系。
                    if (value(text,label).contains(" / ")) return null;
                    expanded+=label.to()-label.from();
                    if (expanded>8192) return null;
                    path.add(label);
                }
                paths.add(path);
            }
            rows.add(Line.from(paths));
        }
        var names=new ArrayList<String>();
        for (int c=0;c<width;c++)
            names.add(inherited ? origin.header().get(c) : rows.getFirst().text(text,c," / "));
        // 仅共享确定为分组属性的垂直合并格，不能将金额、数量或主体键复制给其他行。
        for (var span:grid.spans()) if (span.row()>=depth
                && !Set.of("Category","Group","类别","分组","工厂").contains(leaf(names.get(span.column())))) return null;
        int last=0;
        for (int r=depth;r<height;r++) {
            var parts=new ArrayList<List<Box>>();
            for (int c=0;c<width;c++) {
                var pieces=cells.get(anchors[r][c]);
                if (pieces==null) return null;
                if (pieces.size()>1 && !Set.of("Description","Name","描述","说明","备注","名称")
                        .contains(leaf(names.get(c)))) return null;
                parts.add(pieces);
            }
            var raw=value(text,parts.getFirst().getFirst());
            if (!raw.matches("[1-9][0-9]{0,8}")) return null;
            int number=Integer.parseInt(raw);
            if (last!=0 && number!=last+1) return null;
            last=number;
            rows.add(Line.from(parts));
        }
        if (!NUMBERS.contains(names.getFirst()) || names.stream().anyMatch(String::isBlank)
                || names.stream().distinct().count()!=width) return null;
        if (series!=null && !names.equals(series.header())) return null;
        double left=x.getFirst(), span=x.getLast()-left;
        var edges=x.stream().map(v->(v-left)/span).toList();
        // 序号只作候选标识，仍须由 PdfTables 复核同栏位置、首表和行号。
        String lane="grid/"+index;
        return new Region(grid.block(),page,index,lane,names,edges,rows,last-rows.size()+2,last,head,tail,series,caption);
    }

    static String leaf(String path) {
        int start=path.lastIndexOf(" / ");
        return start<0 ? path : path.substring(start+3);
    }

    /** 只有原文中间没有其他单元格内容时，才能用一个连续区间表示多个词。 */
    static Box join(String text,Box a,Box b) {
        if (a.to()>b.from() || !text.substring(a.to(),b.from()).isBlank()
                || a.block()!=b.block() || a.ocr()!=null || b.ocr()!=null) return null;
        if (b.top()<a.bottom() && (b.left()<a.right() || Math.abs(a.bottom()-b.bottom())>(a.bottom()-a.top())/2))
            return null;
        return new Box(a.block(),a.from(),b.to(),Math.min(a.left(),b.left()),Math.min(a.top(),b.top()),
                Math.max(a.right(),b.right()),Math.max(a.bottom(),b.bottom()));
    }

    /** 无框表只合并已知描述列中紧邻的同基线词，其他列仍须逐一匹配原表头锚点。 */
    static List<Box> align(String text,List<Box> cells,List<Box> top,List<String> labels) {
        if (cells.size()<=top.size()) return cells;
        var result=new ArrayList<Box>();
        for (var word:cells) {
            int n=result.size();
            if (n<top.size() && Math.abs(top.get(n).left()-word.left())<=.005) {
                result.add(word);
                continue;
            }
            if (n==0 || !Set.of("Description","描述","说明","备注","名称","Name").contains(labels.get(n-1)))
                return List.of();
            var previous=result.getLast();
            if (n<top.size() && word.right()>=top.get(n).left()-.005
                    || word.left()-previous.right()>Math.min(.025,2*(word.bottom()-word.top()))) return List.of();
            var combined=join(text,previous,word);
            if (combined==null) return List.of();
            result.set(n-1,combined);
        }
        return result;
    }
}
