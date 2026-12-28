package com.lrj.platform.knowledge.lifecycle;

import java.util.List;

/** 已验证的闭合网格，坐标相对未旋转裁剪页左上角，轴内严格递增。 */
public record PdfGrid(int block,List<Double> x,List<Double> y) {
    public PdfGrid {
        x = List.copyOf(x);
        y = List.copyOf(y);
        if (block<0 || x.size()<3 || x.size()>257 || y.size()<2 || (long)(x.size()-1)*(y.size()-1)>8192)
            throw invalid();
        check(x);
        check(y);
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
