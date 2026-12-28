package com.lrj.platform.knowledge.lifecycle;

import java.util.*;
import static com.lrj.platform.knowledge.lifecycle.PdfTableDetector.*;
import static com.lrj.platform.knowledge.lifecycle.SourceLedger.Box;

/** 以词框完整落入网格为必要条件，禁止跨分隔线拼单元格。 */
final class PdfGridRows {
    private PdfGridRows() {}

    static Scan scan(String text,int page,List<Box> words,List<PdfGrid> grids,
                     TablePolicy.PdfSeries series,Region origin) {
        var regions = new ArrayList<Region>();
        var assigned = new HashSet<Box>();
        for (var grid:grids) {
            var region = extract(grid,page,text,words,assigned,regions.size(),series,origin);
            if (region==null) return new Scan(List.of(),false);
            regions.add(region);
        }
        return new Scan(regions,false);
    }

    private static Region extract(PdfGrid grid,int page,String text,List<Box> words,Set<Box> assigned,int index,
                                  TablePolicy.PdfSeries series,Region origin) {
        var x=grid.x();
        var y=grid.y();
        int width=x.size()-1, height=y.size()-1;
        if (width*height>words.size()) return null;
        boolean head=true,tail=true;
        boolean inherited=series!=null && grid.block()!=series.firstBlock();
        if (!inherited && height<3) return null;
        if (inherited && (origin==null || !series.equals(origin.series()) || width!=origin.header().size())) return null;
        Box caption=null;
        var cells=new Box[height][width];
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
            int col=slot(x,word.left(),word.right()), row=slot(y,word.top(),word.bottom());
            if (col<0 || row<0 || !assigned.add(word)) return null;
            var previous=cells[row][col];
            if (previous==null) cells[row][col]=word;
            else {
                var joined=join(text,previous,word);
                if (joined==null) return null;
                cells[row][col]=joined;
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
        int last=0;
        for (int r=0;r<height;r++) {
            for (var cell:cells[r]) if (cell==null) return null;
            if (r>0 || inherited) {
                var raw=value(text,cells[r][0]);
                if (!raw.matches("[1-9][0-9]{0,8}")) return null;
                int number=Integer.parseInt(raw);
                if (last!=0 && number!=last+1) return null;
                last=number;
            }
            rows.add(new Line(List.of(cells[r])));
        }
        var names=inherited ? origin.header() : rows.getFirst().cells().stream().map(box->value(text,box)).toList();
        if (!NUMBERS.contains(names.getFirst()) || names.stream().anyMatch(String::isBlank)
                || names.stream().distinct().count()!=width) return null;
        if (series!=null && !names.equals(series.header())) return null;
        double left=x.getFirst(), span=x.getLast()-left;
        var edges=x.stream().map(v->(v-left)/span).toList();
        // 序号只作候选标识，仍须由 PdfTables 复核同栏位置、首表和行号。
        String lane="grid/"+index;
        return new Region(grid.block(),page,index,lane,names,edges,rows,last-rows.size()+2,last,head,tail,series,caption);
    }

    private static int slot(List<Double> axis,double lo,double hi) {
        int pos=Collections.binarySearch(axis,lo);
        if (pos<0) pos=-pos-2;
        return pos>=0 && pos+1<axis.size() && hi<=axis.get(pos+1) ? pos : -1;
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
