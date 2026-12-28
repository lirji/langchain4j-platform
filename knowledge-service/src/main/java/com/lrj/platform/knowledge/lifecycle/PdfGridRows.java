package com.lrj.platform.knowledge.lifecycle;

import java.util.*;
import static com.lrj.platform.knowledge.lifecycle.PdfTableDetector.*;
import static com.lrj.platform.knowledge.lifecycle.SourceLedger.Box;

/** 以词框完整落入网格为必要条件，禁止跨分隔线拼单元格。 */
final class PdfGridRows {
    private PdfGridRows() {}

    static Scan scan(String text,int page,List<Box> words,List<PdfGrid> grids) {
        var regions = new ArrayList<Region>();
        var assigned = new HashSet<Box>();
        for (var grid:grids) {
            var region = extract(grid,page,text,words,assigned,regions.size());
            if (region==null) return new Scan(List.of(),false);
            regions.add(region);
        }
        return new Scan(regions,false);
    }

    private static Region extract(PdfGrid grid,int page,String text,List<Box> words,Set<Box> assigned,int index) {
        var x=grid.x();
        var y=grid.y();
        int width=x.size()-1, height=y.size()-1;
        if (width*height>words.size()) return null;
        boolean head=true,tail=true;
        var cells=new Box[height][width];
        for (var word:words) {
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
        int last=0;
        for (int r=0;r<height;r++) {
            for (var cell:cells[r]) if (cell==null) return null;
            if (r>0) {
                var raw=value(text,cells[r][0]);
                if (!raw.matches("[1-9][0-9]{0,8}")) return null;
                int number=Integer.parseInt(raw);
                if (last!=0 && number!=last+1) return null;
                last=number;
            }
            rows.add(new Line(List.of(cells[r])));
        }
        var names=rows.getFirst().cells().stream().map(box->value(text,box)).toList();
        if (!NUMBERS.contains(names.getFirst()) || names.stream().anyMatch(String::isBlank)
                || names.stream().distinct().count()!=width) return null;
        double left=x.getFirst(), span=x.getLast()-left;
        var edges=x.stream().map(v->(v-left)/span).toList();
        // 同一横向带内若有未归属的旁栏，不能依赖网格序号自动跨页关联。
        String lane="grid/"+index;
        return new Region(grid.block(),page,index,lane,names,edges,rows,last-height+2,last,head,tail);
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
