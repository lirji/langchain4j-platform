package com.lrj.platform.knowledge.lifecycle;

import java.util.List;

/** 已验证的闭合网格，坐标相对未旋转裁剪页左上角，轴内严格递增。 */
public record PdfGrid(int block,List<Double> x,List<Double> y,List<Span> spans) {
    /** 以基础网格为单位，首行首列包含、末行末列不包含。 */
    public record Span(int row,int column,int endRow,int endColumn) {}

    public PdfGrid(int block,List<Double> x,List<Double> y) {
        this(block,x,y,List.of());
    }
    public PdfGrid {
        x = List.copyOf(x);
        y = List.copyOf(y);
        if (block<0 || x.size()<3 || x.size()>257 || y.size()<2 || (long)(x.size()-1)*(y.size()-1)>8192)
            throw invalid();
        check(x);
        check(y);
        spans=spans==null ? List.of() : List.copyOf(spans);
        int width=x.size()-1;
        var occupied=new java.util.BitSet();
        for (var span:spans) {
            if (span.row<0 || span.column<0 || span.endRow>=y.size() || span.endColumn>width
                    || span.row>=span.endRow || span.column>=span.endColumn
                    || span.endRow==span.row+1 && span.endColumn==span.column+1) throw invalid();
            for (int r=span.row;r<span.endRow;r++) {
                int start=r*width+span.column, end=r*width+span.endColumn;
                int used=occupied.nextSetBit(start);
                if (used>=0 && used<end) throw invalid();
                occupied.set(start,end);
            }
        }
    }

    /** 基础格到物理锚点的映射，按行优先编号。解析和证据回查必须使用同一套坐标。 */
    public int[][] anchors() {
        int width=x.size()-1;
        var result=new int[y.size()-1][width];
        for (int r=0;r<result.length;r++) for (int c=0;c<width;c++) result[r][c]=r*width+c;
        for (var span:spans) for (int r=span.row;r<span.endRow;r++)
            java.util.Arrays.fill(result[r],span.column,span.endColumn,span.row*width+span.column);
        return result;
    }

    /** 返回词框所属的零基基础列，越界返回 -1。 */
    public int column(double left) { return slot(x,left); }

    /** 返回词框所属的零基基础行，越界返回 -1。 */
    public int row(double top) { return slot(y,top); }

    private static int slot(List<Double> axis,double position) {
        int pos=java.util.Collections.binarySearch(axis,position);
        if (pos<0) pos=-pos-2;
        return pos>=0 && pos+1<axis.size() ? pos : -1;
    }

    private static void check(List<Double> axis) {
        double last = -1;
        for (double value : axis) {
            if (!(value>=0 && value<=1 && value>last)) throw invalid();
            last=value;
        }
    }

    private static DocumentParsingException invalid() {
        return new DocumentParsingException(DocumentParsingError.STRUCTURE_LIMIT,null);
    }
}
