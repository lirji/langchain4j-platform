package com.lrj.platform.knowledge.lifecycle;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import static com.lrj.platform.knowledge.lifecycle.SourceLedger.Box;

/** 仅识别单栏、完整重复表头、固定列和显式行号的原生 PDF。疑似多栏或缺格时保留原页。 */
final class PdfTableDetector {
    private PdfTableDetector() {}

    record Line(List<Box> cells) {
        Line { cells = List.copyOf(cells); }
    }
    record Region(int page,List<String> header,List<Double> edges,List<Line> rows,int first,int last) {
        TableContinuation.Edge edge(boolean tail) {
            var row = tail ? rows.getLast() : rows.getFirst();
            double margin = tail ? 1-row.cells.getFirst().bottom() : row.cells.getFirst().top();
            return new TableContinuation.Edge(page,"single",null,null,null,null,header,edges,
                    margin,true,false,false,tail ? last : first);
        }
    }

    /** 未证实表区的文本不写回块，仅对齐可验证的页面全部非空白词。 */
    static Optional<Region> detect(SourceLedger ledger, int block, List<Box> words) {
        if (words.size() < 6 || words.size() > 8192) return Optional.empty();
        var source = ledger.document().blocks().get(block);
        if (!ParsedDocument.PAGE.equals(source.kind()) || source.location().page() == null) return Optional.empty();
        // 竖向阅读和 OCR 混合页只留定位，不允许套用水平原生表的连续性假设。
        var location = source.location();
        if (location.rotation() != null && location.rotation() != 0
                || location.extractionMethod() != null && !PdfPageOcr.NATIVE.equals(location.extractionMethod()))
            return Optional.empty();
        String text = source.text();
        int cursor = 0;
        for (var word : words) {
            if (word.block() != block || !text.substring(cursor,word.from()).isBlank()) return Optional.empty();
            cursor = word.to();
        }
        if (!text.substring(cursor).isBlank()) return Optional.empty();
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
        if (lines.size() < 3) return Optional.empty();
        var top = lines.getFirst().cells;
        if (top.size() < 2 || top.size() > 256) return Optional.empty();
        var names = top.stream().map(w -> text.substring(w.from(),w.to()).strip()).toList();
        if (!List.of("序号","行号","No","No.","#").contains(names.getFirst())
                || names.stream().anyMatch(String::isBlank) || names.stream().distinct().count() != names.size())
            return Optional.empty();
        int number = 0;
        double right = 0;
        for (var row : lines) {
            if (row.cells.size() != top.size()) return Optional.empty();
            for (int c = 0; c < top.size(); c++) {
                var box = row.cells.get(c);
                if (Math.abs(box.left()-top.get(c).left()) > .005 ||
                        c > 0 && box.left() <= row.cells.get(c-1).right()) return Optional.empty();
            }
            right = Math.max(right,row.cells.getLast().right());
            if (row == lines.getFirst()) continue;
            var cell = row.cells.getFirst();
            String value = text.substring(cell.from(),cell.to());
            if (!value.matches("[1-9][0-9]{0,8}")) return Optional.empty();
            int next = Integer.parseInt(value);
            if (number != 0 && next != number+1) return Optional.empty();
            number = next;
        }
        double left = top.getFirst().left();
        var edges = new ArrayList<Double>();
        for (var box : top) edges.add((box.left()-left)/(right-left));
        edges.add(1d);
        return Optional.of(new Region(source.location().page(),names,List.copyOf(edges),List.copyOf(lines),
                number-lines.size()+2,number));
    }

    private static Line line(List<Box> cells) {
        cells.sort(Comparator.comparingDouble(Box::left));
        return new Line(cells);
    }
}
