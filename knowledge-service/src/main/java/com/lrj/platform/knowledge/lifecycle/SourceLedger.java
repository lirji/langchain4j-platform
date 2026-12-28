package com.lrj.platform.knowledge.lifecycle;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import static com.lrj.platform.knowledge.lifecycle.ParsedDocument.*;

/** v2 外层使用物理坐标回指未改写的 v1 单元，避免在协议中重复整份文本。 */
public record SourceLedger(int schema, ParsedDocument document, List<Unit> units, List<Box> boxes,
                           List<Merge> merges,List<PdfGrid> grids) {
    public SourceLedger(int schema,ParsedDocument document,List<Unit> units,List<Box> boxes,List<Merge> merges) {
        this(schema,document,units,boxes,merges,List.of());
    }

    /** 已验证的表头合并范围。行列均从零起，末端包含在范围内。 */
    public record Merge(int block,int firstRow,int lastRow,int firstCol,int lastCol) {}

    public SourceLedger(int schema,ParsedDocument document,List<Unit> units,List<Box> boxes) {
        this(schema,document,units,boxes,List.of());
    }
    public record Unit(int block, int row, int column, List<Integer> ends) {
        public Unit { ends = List.copyOf(ends); }
    }
    public record Range(int unit, int from, int to) {}

    /** TSV 原始词序和置信度。低分值仅供回查，不能据此提升引用等级。 */
    public record OcrWord(int region,int paragraph,int line,int word,double confidence) {
        public OcrWord {
            if (region < 1 || paragraph < 1 || line < 1 || word < 1 || !(confidence >= 0 && confidence <= 100))
                throw invalid();
        }

        /** 关键字段的词级否决线，超过此线仍须校验整页和来源。 */
        public boolean requiresReview() { return confidence < 95; }
    }

    /** PDF 词框，相对显示页左上角。原生文本不带 OCR 字段。 */
    public record Box(int block,int from,int to,double left,double top,double right,double bottom,OcrWord ocr) {
        public Box(int block,int from,int to,double left,double top,double right,double bottom) {
            this(block,from,to,left,top,right,bottom,null);
        }
        public Box {
            if (!(left >= 0 && top >= 0 && left < right && top < bottom && right <= 1 && bottom <= 1)
                    || block < 0 || from < 0 || from >= to) throw invalid();
        }
    }

    public SourceLedger {
        if (schema != 2) throw invalid();
        units = List.copyOf(units);
        boxes = List.copyOf(boxes);
        grids = grids == null ? List.of() : List.copyOf(grids);
        merges = merges == null ? List.of() : List.copyOf(merges);
    }

    /** 按块和行列顺序编号，空单元保留身份但不伪造可引用文字。 */
    static SourceLedger build(ParsedDocument doc, List<Box> boxes, DocumentParsingProperties limits) {
        return build(doc,boxes,List.of(),limits);
    }

    /** 双端复核几何边界，覆盖格必须为空，禁止覆盖真实值或重叠传播。 */
    static SourceLedger build(ParsedDocument doc,List<Box> boxes,List<Merge> merges,DocumentParsingProperties limits) {
        return build(doc,boxes,merges,List.of(),limits);
    }

    static SourceLedger build(ParsedDocument doc,List<Box> boxes,List<Merge> merges,List<PdfGrid> grids,
                              DocumentParsingProperties limits) {
        doc.validate(limits);
        int budget = limits.getMaxStructureUnits();
        int previousGrid=-1, count=0;
        for (var grid:grids) {
            if (grid.block()<previousGrid || grid.block()>=doc.blocks().size()) throw invalid();
            if (grid.block()!=previousGrid) count=0;
            previousGrid=grid.block();
            var page=doc.blocks().get(grid.block());
            if (++count>32 || !PAGE.equals(page.kind()) || !Integer.valueOf(0).equals(page.location().rotation())
                    || (budget-=grid.x().size()+grid.y().size()+grid.spans().size())<0) throw invalid();
        }
        var occupied = new java.util.HashSet<Unit>();
        for (var span : merges) {
            if (span.block < 0 || span.block >= doc.blocks().size()) throw invalid();
            var block = doc.blocks().get(span.block);
            var rows = block.rows();
            if (!TABLE.equals(block.kind()) || span.firstRow < 0 || span.firstRow > span.lastRow
                    || span.lastRow >= Math.min(4,rows.size()) || span.firstCol < 0 || span.firstCol > span.lastCol
                    || span.firstCol == span.lastCol && span.firstRow == span.lastRow) throw invalid();
            for (int r=span.firstRow; r<=span.lastRow; r++) {
                var row = rows.get(r);
                if (span.lastCol >= row.cells().size()
                        || row.number()-rows.get(span.firstRow).number() != r-span.firstRow) throw invalid();
                for (int c=span.firstCol; c<=span.lastCol; c++) {
                    boolean anchor = r == span.firstRow && c == span.firstCol;
                    if (--budget < 0 || anchor == row.cells().get(c).isBlank()
                            || !occupied.add(new Unit(span.block,r,c,List.of()))) throw invalid();
                }
            }
        }
        int remaining = budget - boxes.size();
        if (remaining < 0) throw invalid();
        var units = new ArrayList<Unit>();
        for (int b = 0; b < doc.blocks().size(); b++) {
            Block block = doc.blocks().get(b);
            if (TABLE.equals(block.kind())) {
                int previous = 0;
                for (int r = 0; r < block.rows().size(); r++) {
                    Row row = block.rows().get(r);
                    if (row.number() <= previous) throw invalid();
                    previous = row.number();
                    for (int c = 0; c < row.cells().size(); c++) {
                        String cell = row.cells().get(c);
                        checkText(cell);
                        remaining -= cell.isEmpty() ? 1 : 2;
                        if (remaining < 0) throw invalid();
                        units.add(new Unit(b,r,c,cell.isEmpty() ? List.of() : List.of(cell.length())));
                    }
                }
            } else {
                checkText(block.text());
                var cuts = ends(block.text(), CODE.equals(block.kind()), remaining - 1);
                remaining -= 1 + cuts.size();
                if (remaining < 0) throw invalid();
                units.add(new Unit(b,-1,-1,cuts));
            }
        }
        int lastBlock = -1, lastEnd = 0;
        for (Box box : boxes) {
            if (box.block >= doc.blocks().size() || box.block < lastBlock
                    || box.block == lastBlock && box.from < lastEnd) throw invalid();
            var block = doc.blocks().get(box.block);
            if (!PAGE.equals(block.kind()) || box.to > block.text().length()) throw invalid();
            String method = block.location().extractionMethod();
            if (box.ocr != null && !PdfPageOcr.OCR.equals(method) && !PdfPageOcr.MIXED.equals(method)
                    || box.ocr == null && PdfPageOcr.OCR.equals(method)
                    || Character.isLowSurrogate(block.text().charAt(box.from))
                    || Character.isHighSurrogate(block.text().charAt(box.to-1))) throw invalid();
            lastBlock = box.block;
            lastEnd = box.to;
        }
        return new SourceLedger(2,doc,units,boxes,merges,grids);
    }

    /** 取原始抽取文本，行号由对应 Row 提供，禁止对展平 CSV 反查。 */
    public String text(int id) {
        Unit unit = units.get(id);
        Block block = document.blocks().get(unit.block);
        return unit.row < 0 ? block.text() : block.rows().get(unit.row).cells().get(unit.column);
    }

    /** 按原件单元构建一次边界索引，用于批量验证，不按引用反复遍历长页。 */
    public static java.util.BitSet boundaries(String text) {
        var result = new java.util.BitSet(text.length()+1);
        result.set(0);
        var matcher = SourceWindows.GRAPHEME.matcher(text);
        while (matcher.find()) result.set(matcher.end());
        return result;
    }

    /** 验证原文完整字素边界，区间采用 UTF-16 左闭右开。 */
    public String replay(Range range) {
        String source = text(range.unit);
        if (range.from < 0 || range.to <= range.from || range.to > source.length()) throw invalid();
        var m = SourceWindows.GRAPHEME.matcher(source);
        boolean start = range.from == 0;
        while (m.find() && m.end() <= range.to) {
            if (m.end() == range.from) start = true;
            if (start && m.end() == range.to) return source.substring(range.from,range.to);
        }
        throw invalid();
    }

    private static List<Integer> ends(String text, boolean code, int limit) {
        var cuts = new ArrayList<Integer>();
        var m = SourceWindows.GRAPHEME.matcher(text);
        boolean closing = false;
        while (m.find()) {
            char ch = text.charAt(m.start());
            if (closing && "”’」』\"')）】".indexOf(ch) < 0) {
                cuts.add(m.start());
                if (cuts.size() > limit) throw invalid();
                closing = false;
            }
            if (code) {
                if (ch == '\r' || ch == '\n') {
                    cuts.add(m.end());
                    if (cuts.size() > limit) throw invalid();
                }
            } else if ("。！？!?".indexOf(ch) >= 0 || ch == '.' && sentencePeriod(text,m.start())) {
                closing = true;
            }
        }
        if (!text.isEmpty() && (cuts.isEmpty() || cuts.getLast() != text.length())) cuts.add(text.length());
        return cuts;
    }

    private static boolean sentencePeriod(String s, int i) {
        if (i+1 < s.length() && !Character.isWhitespace(s.charAt(i+1))) return false;
        if (i > 0 && Character.isDigit(s.charAt(i-1))) return false;
        return !s.substring(Math.max(0,i-6),i).matches("(?i).*(?:\\b(?:mr|mrs|dr|etc|prof|vs)|[a-z]\\.[a-z])");
    }

    private static void checkText(String text) {
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(text)) throw invalid();
    }
    private static DocumentParsingException invalid() {
        return new DocumentParsingException(DocumentParsingError.STRUCTURE_LIMIT,null);
    }
}
