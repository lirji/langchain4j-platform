package com.lrj.platform.knowledge.lifecycle;

import java.awt.geom.Point2D;
import java.io.IOException;
import java.util.*;
import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;

/** 只采用实际描边的水平、垂直实线。按连通分量核验每一条边，缺口不靠文本猜补。 */
final class PdfGridExtractor extends PDFGraphicsStreamEngine {
    private static final int MAX_SEGMENTS = 1024;
    private static final double EPS = .00001;
    private final List<Segment> pending = new ArrayList<>(), strokes = new ArrayList<>();
    private Point2D start, point;
    private boolean blocked, clipped;

    private PdfGridExtractor(PDPage page) { super(page); }

    record Result(List<PdfGrid> grids,boolean blocked) {}
    private record Segment(boolean vertical,double at,double lo,double hi) {
        boolean touches(Segment b) {
            if (vertical==b.vertical) return Math.abs(at-b.at)<=EPS && lo<=b.hi+EPS && b.lo<=hi+EPS;
            return lo<=b.at+EPS && b.at<=hi+EPS && b.lo<=at+EPS && at<=b.hi+EPS;
        }
    }

    /** 每页硬上限独立计算。复杂或冲突的网格不能退回基于文字的猜测。 */
    static Result read(PDPage page,int block) {
        var engine = new PdfGridExtractor(page);
        try {
            engine.processPage(page);
        } catch (IOException unavailable) {
            // 正文已由独立的文本解析流程取得。图形读取失败不能提交半页网格。
            return new Result(List.of(),true);
        }
        if (engine.blocked) return new Result(List.of(),true);
        return engine.resolve(block);
    }

    private Result resolve(int block) {
        var grids = new ArrayList<PdfGrid>();
        var unseen = new LinkedHashSet<>(strokes);
        while (!unseen.isEmpty()) {
            var component = new ArrayList<Segment>();
            component.add(unseen.removeFirst());
            for (int i=0;i<component.size();i++) {
                var it=unseen.iterator();
                while (it.hasNext()) {
                    var candidate=it.next();
                    if (component.get(i).touches(candidate)) {
                        component.add(candidate);
                        it.remove();
                    }
                }
            }
            var x = new TreeMap<Double,List<Segment>>();
            var y = new TreeMap<Double,List<Segment>>();
            for (var s:component) (s.vertical ? x : y).computeIfAbsent(s.at,k->new ArrayList<>()).add(s);
            if (x.size()<2 || y.size()<2) continue;
            if (x.size()==2 && y.size()==2) continue;
            if (x.size()<3 || y.size()<2 || x.size()>257 || (long)(x.size()-1)*(y.size()-1)>8192
                    || grids.size()>=32 || !complete(x,y) || !complete(y,x)) return new Result(List.of(),true);
            grids.add(new PdfGrid(block,List.copyOf(x.keySet()),List.copyOf(y.keySet())));
        }
        grids.sort(Comparator.comparingDouble((PdfGrid g)->g.y().getFirst()).thenComparingDouble(g->g.x().getFirst()));
        return new Result(List.copyOf(grids),false);
    }

    private boolean complete(TreeMap<Double,List<Segment>> lines,TreeMap<Double,List<Segment>> cross) {
        for (var parts:lines.values()) {
            parts.sort(Comparator.comparingDouble(Segment::lo));
            double cursor=cross.firstKey();
            for (var part:parts) {
                if (part.lo>cursor+EPS || part.lo<cross.firstKey()-EPS || part.hi>cross.lastKey()+EPS) return false;
                cursor=Math.max(cursor,part.hi);
            }
            if (cursor<cross.lastKey()-EPS) return false;
        }
        return true;
    }

    private void edge(Point2D a,Point2D b) {
        if (blocked || a==null || b==null) return;
        var crop=getPage().getCropBox();
        double x=(a.getX()-crop.getLowerLeftX())/crop.getWidth(), u=(b.getX()-crop.getLowerLeftX())/crop.getWidth();
        double y=(crop.getUpperRightY()-a.getY())/crop.getHeight(), v=(crop.getUpperRightY()-b.getY())/crop.getHeight();
        if (!(x>=0 && x<=1 && u>=0 && u<=1 && y>=0 && y<=1 && v>=0 && v<=1)) return;
        if (pending.size()+strokes.size()>=MAX_SEGMENTS) { blocked=true; return; }
        if (Math.abs(x-u)<EPS && Math.abs(y-v)>EPS)
            pending.add(new Segment(true,x,Math.min(y,v),Math.max(y,v)));
        else if (Math.abs(y-v)<EPS && Math.abs(x-u)>EPS)
            pending.add(new Segment(false,y,Math.min(x,u),Math.max(x,u)));
    }

    @Override public void appendRectangle(Point2D a,Point2D b,Point2D c,Point2D d) {
        edge(a,b); edge(b,c); edge(c,d); edge(d,a);
        start=point=a;
    }
    @Override public void moveTo(float x,float y) { start=point=new Point2D.Float(x,y); }
    @Override public void lineTo(float x,float y) {
        var to=new Point2D.Float(x,y);
        edge(point,to);
        point=to;
    }
    @Override public void closePath() { edge(point,start); point=start; }
    @Override public Point2D getCurrentPoint() { return point; }
    @Override public void curveTo(float a,float b,float c,float d,float e,float f) { point=new Point2D.Float(e,f); }
    @Override public void endPath() { pending.clear(); start=point=null; }
    @Override public void clip(int rule) { clipped=true; }
    @Override public void strokePath() {
        if (!pending.isEmpty()) {
            var state=getGraphicsState();
            if (clipped || state.getLineDashPattern().getDashArray().length>0 || state.getAlphaConstant()<=0)
                blocked=true;
            else strokes.addAll(pending);
        }
        endPath();
    }
    @Override public void fillPath(int rule) { endPath(); }
    @Override public void fillAndStrokePath(int rule) { strokePath(); }
    @Override public void drawImage(PDImage image) {}
    @Override public void shadingFill(COSName name) {}
}
