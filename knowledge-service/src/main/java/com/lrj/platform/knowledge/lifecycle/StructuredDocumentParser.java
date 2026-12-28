package com.lrj.platform.knowledge.lifecycle;

import org.apache.commons.csv.CSVFormat;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.sl.usermodel.GroupShape;
import org.apache.poi.sl.usermodel.SlideShowFactory;
import org.apache.poi.sl.usermodel.Shape;
import org.apache.poi.sl.usermodel.TableShape;
import org.apache.poi.sl.usermodel.TextShape;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.tika.Tika;
import org.apache.tika.detect.AutoDetectReader;
import org.commonmark.node.Heading;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.IndentedCodeBlock;
import org.commonmark.node.Node;
import org.commonmark.parser.Parser;
import org.commonmark.parser.IncludeSourceSpans;

import java.io.IOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static com.lrj.platform.knowledge.lifecycle.ParsedDocument.*;

/** 专用格式解析保留原文结构；只在隔离进程或显式离线测试使用，未知格式沿用受限 Tika。 */
final class StructuredDocumentParser {
    private final DocumentParsingProperties limits;
    private final List<Block> blocks = new ArrayList<>();
    private final List<Warning> warnings = new ArrayList<>();
    private long chars, units;

    private final boolean geometry;
    private final List<SourceLedger.Box> boxes = new ArrayList<>();

    StructuredDocumentParser(DocumentParsingProperties limits) { this(limits,false); }

    StructuredDocumentParser(DocumentParsingProperties limits, boolean geometry) {
        this.limits = limits;
        this.geometry = geometry;
    }

    private final List<SourceLedger.Merge> merges = new ArrayList<>();

    List<SourceLedger.Merge> merges() { return List.copyOf(merges); }

    private final List<PdfGrid> grids = new ArrayList<>();
    List<PdfGrid> grids() { return List.copyOf(grids); }

    List<SourceLedger.Box> boxes() { return List.copyOf(boxes); }

    ParsedDocument parse(Path input, String filename) {
        try {
            String type = new Tika().detect(input);
            String suffix = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
            String format;
            if ("application/pdf".equals(type)) { format = "pdf"; pdf(input); }
            else if (type.contains("wordprocessingml")) { format = "docx"; word(input); }
            else if (type.contains("spreadsheetml")) { format = "xlsx"; spreadsheet(input); }
            // WorkbookFactory 同时支持 OLE/OOXML；旧 XLS 也必须保留表头、格式化值与行列来源。
            else if ("application/vnd.ms-excel".equals(type)) { format = "xls"; spreadsheet(input); }
            else if ("application/vnd.ms-powerpoint".equals(type)
                    || "application/vnd.openxmlformats-officedocument.presentationml.presentation".equals(type)) {
                format = type.endsWith("presentation") ? "pptx" : "ppt";
                slides(input);
            } else if ("text/tab-separated-values".equals(type) || (type.startsWith("text/") && suffix.endsWith(".tsv"))) {
                format = "tsv"; delimited(input, '\t');
            } else if ("text/csv".equals(type) || (type.startsWith("text/") && suffix.endsWith(".csv"))) {
                format = "csv"; delimited(input, ',');
            } else if (type.startsWith("text/") && (suffix.endsWith(".md") || suffix.endsWith(".markdown"))) {
                format = "markdown"; markdown(readText(input));
            } else if ("text/plain".equals(type)) {
                format = "text"; String text = readText(input);
                add(new Block(TEXT, text, new Location(null,null,null,null,null,null,null,1,lineCount(text)),List.of(),List.of()));
            } else {
                format = fallbackFormat(type);
                try (var source = Files.newInputStream(input)) {
                    var properties = new DocumentParsingProperties();
                    properties.setExecutionMode(DocumentParsingProperties.IN_PROCESS);
                    properties.setMaxTextChars(limits.getMaxTextChars()); properties.setMaxPages(limits.getMaxPages());
                    add(new Block(TEXT, new DocumentTextExtractor(properties).extract(source, "fallback-document"),
                            Location.none(), List.of(), List.of()));
                }
                warn(ParsingWarnings.STRUCTURE_UNAVAILABLE, Location.none());
                warn(ParsingWarnings.EMBEDDED_SKIPPED, Location.none());
            }
            return new ParsedDocument(SCHEMA_VERSION, format, blocks, warnings).validate(limits);
        } catch (DocumentParsingException failure) { throw failure; }
        catch (org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException | org.apache.poi.EncryptedDocumentException failure) {
            throw new DocumentParsingException(DocumentParsingError.ENCRYPTED, failure);
        } catch (Exception failure) { throw new DocumentParsingException(DocumentParsingError.INVALID, failure); }
    }

    /** 类型来自文件内容探测，格式标识与结构是否可用分别表达，不能由上传后缀伪造。 */
    private static String fallbackFormat(String type) {
        return switch (type) {
            case "application/msword" -> "doc";
            case "application/vnd.ms-powerpoint" -> "ppt";
            case "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx";
            case "text/html", "application/xhtml+xml" -> "html";
            case "application/rtf", "text/rtf" -> "rtf";
            case "application/vnd.oasis.opendocument.text" -> "odt";
            default -> "tika";
        };
    }

    private String readText(Path path) throws Exception {
        try (var source = Files.newInputStream(path); var reader = new AutoDetectReader(source)) {
            var text = new StringBuilder(); char[] buffer = new char[8192]; int count;
            while ((count = reader.read(buffer)) >= 0) {
                if ((long) text.length() + count > limits.getMaxTextChars()) fail(DocumentParsingError.TEXT_LIMIT);
                text.append(buffer, 0, count);
            }
            if (!text.isEmpty() && text.charAt(0) == '\uFEFF') text.deleteCharAt(0);
            return text.toString();
        }
    }

    /** 只取可见页内形状，页码始终对应原幻灯片序号。演讲者备注和附件不作为正文。 */
    private void slides(Path path) throws Exception {
        try (var deck = SlideShowFactory.create(path.toFile(), null, true)) {
            if (deck.getSlides().size() > limits.getMaxPages()) fail(DocumentParsingError.PAGE_LIMIT);
            warn(ParsingWarnings.SLIDE_AUXILIARY, Location.none());
            int page = 0;
            for (var slide : deck.getSlides()) {
                Location loc = new Location(++page,null,null,null,null,null,null,null,null);
                if (slide.isHidden()) {
                    warn(ParsingWarnings.SLIDE_HIDDEN, loc);
                    continue;
                }
                var text = new StringBuilder();
                int before = blocks.size();
                slideShapes(slide.getShapes(), loc, text, new int[1], 0);
                flushSlide(text, loc);
                if (before == blocks.size()) warn(ParsingWarnings.SLIDE_EMPTY, loc);
            }
        }
    }

    /** 组合形状递归有界，遇到表格先提交前文，保持原始形状顺序。 */
    private void slideShapes(List<? extends Shape<?,?>> shapes, Location loc, StringBuilder text,
                             int[] table, int depth) {
        if (depth > 32) fail(DocumentParsingError.STRUCTURE_LIMIT);
        for (var shape : shapes) {
            reserve(0, 1);
            if (shape instanceof GroupShape<?,?> group) {
                slideShapes(group.getShapes(), loc, text, table, depth + 1);
            } else if (shape instanceof TableShape<?,?> grid) {
                flushSlide(text, loc);
                var rows = new ArrayList<Row>();
                for (int r = 0; r < grid.getNumberOfRows(); r++) {
                    var cells = new ArrayList<String>();
                    for (int c = 0; c < grid.getNumberOfColumns(); c++) {
                        var cell = grid.getCell(r,c);
                        cells.add(cell == null ? "" : cell.getText());
                    }
                    addRow(rows, new Row(r + 1, cells));
                }
                addTable(rows,new Location(loc.page(),null,null,null,++table[0],null,null,null,null),List.of());
            } else if (shape instanceof TextShape<?,?> box && !box.getText().isBlank()) {
                if (!text.isEmpty()) text.append('\n');
                text.append(box.getText());
                if (chars + text.length() > limits.getMaxTextChars()) fail(DocumentParsingError.TEXT_LIMIT);
            }
        }
    }

    private void flushSlide(StringBuilder text, Location loc) {
        if (!text.isEmpty()) {
            add(new Block(PAGE, text.toString(), loc, List.of(), List.of()));
            text.setLength(0);
        }
    }

    private void delimited(Path path, char delimiter) throws Exception {
        List<Row> rows = new ArrayList<>();
        try (var source = Files.newInputStream(path); var reader = new AutoDetectReader(source);
             var parser = CSVFormat.RFC4180.builder().setDelimiter(delimiter).setIgnoreEmptyLines(false).get().parse(reader)) {
            for (var record : parser) {
                List<String> cells = new ArrayList<>();
                for (String cell : record) cells.add(cell);
                if (record.getRecordNumber() == 1 && !cells.isEmpty()) cells.set(0, cells.getFirst().replaceFirst("^\uFEFF", ""));
                addRow(rows, new Row(Math.toIntExact(record.getRecordNumber()), cells));
            }
        }
        addTable(rows, new Location(null,null,null,null,1,null,null,null,null), List.of());
    }

    private void spreadsheet(Path path) throws Exception {
        try (var book = WorkbookFactory.create(path.toFile(), null, true)) {
            var formatter = new DataFormatter(Locale.ROOT); formatter.setUseCachedValuesForFormulaCells(true);
            // 公式缓存可能间接引用隐藏内容，工作簿存在隐藏数据时保守排除所有缓存值。
            boolean restricted = false;
            long inspected = 0;
            for (int i = 0; i < book.getNumberOfSheets(); i++) {
                var tab = book.getSheetAt(i);
                if (book.isSheetHidden(i) || book.isSheetVeryHidden(i)) restricted = true;
                for (var row : tab) {
                    inspected += 1L + Math.max(0, row.getLastCellNum());
                    if (inspected > limits.getMaxStructureUnits()) fail(DocumentParsingError.STRUCTURE_LIMIT);
                    if (row.getZeroHeight()) restricted = true;
                    for (var cell : row) if (tab.isColumnHidden(cell.getColumnIndex())) restricted = true;
                }
            }
            for (int sheetIndex = 0; sheetIndex < book.getNumberOfSheets(); sheetIndex++) {
                var sheet = book.getSheetAt(sheetIndex);
                var location = new Location(null,null,sheet.getSheetName(),null,sheetIndex + 1,null,null,null,null);
                if (book.isSheetHidden(sheetIndex) || book.isSheetVeryHidden(sheetIndex)) {
                    warn(ParsingWarnings.HIDDEN_CONTENT, Location.none());
                    continue;
                }
                if (sheet.getNumMergedRegions() > 0) warn(ParsingWarnings.MERGED_CELLS, location);
                boolean hidden = false, formula = false, formulaExcluded = false;
                List<Row> rows = new ArrayList<>();
                for (var row : sheet) {
                    if (row.getZeroHeight()) { hidden = true; continue; }
                    List<String> cells = new ArrayList<>();
                    int last = Math.max(0, row.getLastCellNum());
                    if (last > limits.getMaxStructureUnits()) fail(DocumentParsingError.STRUCTURE_LIMIT);
                    for (int column = 0; column < last; column++) {
                        if (sheet.isColumnHidden(column)) {
                            hidden = true;
                            cells.add("");
                            continue;
                        }
                        var cell = row.getCell(column);
                        if (restricted && cell != null && cell.getCellType() == CellType.FORMULA) {
                            formulaExcluded = true;
                            cells.add("");
                            continue;
                        }
                        formula |= cell != null && cell.getCellType() == CellType.FORMULA;
                        // 不调用 FormulaEvaluator，避免外部链接/任意公式执行，并保留格式化前导零和日期。
                        cells.add(cell == null ? "" : formatter.formatCellValue(cell));
                    }
                    addRow(rows, new Row(row.getRowNum() + 1, cells));
                }
                if (hidden) warn(ParsingWarnings.HIDDEN_CONTENT, location);
                if (formulaExcluded) warn(ParsingWarnings.FORMULA_EXCLUDED, location);
                if (formula) warn(ParsingWarnings.FORMULA_CACHE, location);
                if (!geometry || rows.isEmpty()) {
                    addTable(rows,location,List.of());
                    continue;
                }
                if (sheet.getNumMergedRegions() > limits.getMaxStructureUnits()) fail(DocumentParsingError.STRUCTURE_LIMIT);
                var ranges = sheet.getMergedRegions();
                // 隐藏行和跨区合并会破坏对空白间隔的判断。此时保持单块，避免跨越隐藏结构选键。
                var parts = hidden ? List.of(rows) : SheetRegions.split(rows);
                var boundaries = new java.util.TreeSet<Integer>();
                for (int i=1; i<parts.size(); i++) boundaries.add(parts.get(i).getFirst().number()-1);
                var byRow = new java.util.HashMap<Integer,List<org.apache.poi.ss.util.CellRangeAddress>>();
                for (var m : ranges) {
                    Integer boundary = boundaries.higher(m.getFirstRow());
                    if (boundary != null && boundary <= m.getLastRow()) parts = List.of(rows);
                    byRow.computeIfAbsent(m.getFirstRow(),ignored -> new ArrayList<>()).add(m);
                }
                for (var part : parts) {
                    var local = new ArrayList<>(part);
                    sheetHeaders(local,byRow,hidden);
                    var area = parts.size()==1 ? location : new Location(null,null,location.sheet(),null,
                            location.table(),local.getFirst().number(),local.getLast().number(),null,null);
                    addTable(local,area,List.of());
                }
            }
        }
    }

    /** 仅按本区前四行的原件合并范围补齐 POI 省略的尾部空位。 */
    private void sheetHeaders(List<Row> rows,java.util.Map<Integer,List<org.apache.poi.ss.util.CellRangeAddress>> byRow,
                              boolean hidden) {
        int[] widths = new int[Math.min(4,rows.size())];
        for (int first=0; first<widths.length; first++) {
            var row = rows.get(first);
            for (var m : byRow.getOrDefault(row.number()-1,List.of())) {
                int last = first+m.getLastRow()-m.getFirstRow();
                if (last < first || last >= widths.length || rows.get(last).number()!=m.getLastRow()+1
                        || m.getFirstColumn()<0 || m.getFirstColumn()>=row.cells().size()) continue;
                for (int r=first; r<=last; r++) widths[r] = Math.max(widths[r],m.getLastColumn()+1);
                reserve(0,1);
                if (!hidden && !row.cells().get(m.getFirstColumn()).isBlank())
                    merges.add(new SourceLedger.Merge(blocks.size(),first,last,m.getFirstColumn(),m.getLastColumn()));
            }
        }
        for (int r=0; r<widths.length; r++) {
            var row = rows.get(r);
            int missing = widths[r]-row.cells().size();
            if (missing <= 0) continue;
            reserve(0,missing);
            var padded = new ArrayList<>(row.cells());
            padded.addAll(java.util.Collections.nCopies(missing,""));
            rows.set(r,new Row(row.number(),padded));
        }
    }

    private void word(Path path) throws Exception {
        try (var source = Files.newInputStream(path); var document = new XWPFDocument(source)) {
            List<String> headings = new ArrayList<>(); int paragraph = 0, table = 0;
            for (var body : document.getBodyElements()) {
                if (body instanceof XWPFParagraph para) {
                    paragraph++;
                    String text = para.getText();
                    var paragraphLocation = new Location(null,null,null,paragraph,null,null,null,null,null);
                    if (para.getCTP().sizeOfInsArray() > 0 || para.getCTP().sizeOfDelArray() > 0)
                        warn(ParsingWarnings.WORD_REVISIONS, paragraphLocation);
                    if (para.getNumID() != null) warn(ParsingWarnings.WORD_LIST_LABELS, paragraphLocation);
                    int level = headingLevel(para, document);
                    if (level > 0) {
                        while (headings.size() >= level) headings.removeLast();
                        while (headings.size() < level - 1) headings.add("");
                        headings.add(text);
                    }
                    if (!text.isBlank()) add(new Block(TEXT, text,
                            paragraphLocation,
                            headings.stream().filter(s -> !s.isBlank()).toList(),List.of()));
                } else if (body instanceof XWPFTable grid) {
                    List<Row> rows = new ArrayList<>(); int index = 0;
                    for (var row : grid.getRows()) addRow(rows, new Row(++index,
                            row.getTableCells().stream().map(cell -> cell.getTextRecursively()).toList()));
                    addTable(rows, new Location(null,null,null,null,++table,null,null,null,null), headings);
                }
            }
            if (!document.getHeaderList().isEmpty() || !document.getFooterList().isEmpty()
                    || !document.getFootnotes().isEmpty() || !document.getEndnotes().isEmpty()
                    || !document.getAllPictures().isEmpty() || (document.getComments() != null && document.getComments().length > 0)) {
                warn(ParsingWarnings.WORD_AUXILIARY, Location.none());
            }
            if (!document.getAllEmbeddedParts().isEmpty()) warn(ParsingWarnings.EMBEDDED_SKIPPED, Location.none());
        }
    }

    /** Word 的 styleId 可以是数字或自定义名称，优先读大纲级别，再追踪有界的样式继承链。 */
    private static int headingLevel(XWPFParagraph paragraph, XWPFDocument document) {
        var direct = paragraph.getCTP().getPPr();
        if (direct != null && direct.isSetOutlineLvl()) {
            int level = direct.getOutlineLvl().getVal().intValue();
            if (level >= 0 && level < 9) return level + 1;
        }
        String id = paragraph.getStyle(); var visited = new java.util.HashSet<String>();
        while (id != null && visited.size() < 16 && visited.add(id)) {
            if (id.matches("(?i)(heading|标题)\\s*[1-9]")) return Character.digit(id.charAt(id.length()-1),10);
            var style = document.getStyles() == null ? null : document.getStyles().getStyle(id);
            if (style == null) break;
            var properties = style.getCTStyle().getPPr();
            if (properties != null && properties.isSetOutlineLvl()) {
                int level = properties.getOutlineLvl().getVal().intValue();
                if (level >= 0 && level < 9) return level + 1;
            }
            String name = style.getName();
            if (name != null && name.matches("(?i)(heading|标题)\\s*[1-9]")) return Character.digit(name.charAt(name.length()-1),10);
            id = style.getBasisStyleID();
        }
        return 0;
    }

    private void markdown(String text) {
        Node root = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build().parse(text);
        List<String> headings = new ArrayList<>();
        for (Node node = root.getFirstChild(); node != null; node = node.getNext()) {
            if (node.getSourceSpans().isEmpty()) continue;
            var first = node.getSourceSpans().getFirst();
            int start = first.getInputIndex() - first.getColumnIndex();
            int end = node.getNext() == null ? text.length() : node.getNext().getSourceSpans().getFirst().getInputIndex()
                    - node.getNext().getSourceSpans().getFirst().getColumnIndex();
            String raw = text.substring(start,end);
            if (node instanceof Heading heading) {
                StringBuilder title = new StringBuilder();
                heading.accept(new org.commonmark.node.AbstractVisitor() {
                    @Override public void visit(org.commonmark.node.Text value) { title.append(value.getLiteral()); }
                    @Override public void visit(org.commonmark.node.Code value) { title.append(value.getLiteral()); }
                });
                while (headings.size() >= heading.getLevel()) headings.removeLast();
                while (headings.size() < heading.getLevel() - 1) headings.add("");
                headings.add(title.toString());
            }
            // 仅接受列数明确的管道表格。转义、代码跨度等歧义场景保持原文。
            if (node instanceof org.commonmark.node.Paragraph && markdownTable(raw,headings,first.getLineIndex()+1)) continue;
            add(new Block(node instanceof FencedCodeBlock || node instanceof IndentedCodeBlock ? CODE : TEXT, raw,
                    new Location(null,null,null,null,null,null,null,first.getLineIndex()+1,first.getLineIndex()+lineCount(raw)),
                    headings.stream().filter(s -> !s.isBlank()).toList(),List.of()));
        }
    }

    private boolean markdownTable(String raw,List<String> headings,int line) {
        if (raw.indexOf('|') < 0 || raw.contains("\\") || raw.contains("`")) return false;
        List<String> lines = raw.stripTrailing().lines().toList();
        if (lines.size() < 3) return false;
        List<Row> rows = new ArrayList<>();
        for (int i=0;i<lines.size();i++) {
            String value = lines.get(i).strip();
            if (!value.startsWith("|") || !value.endsWith("|") || value.length()<2) return false;
            var cells = java.util.Arrays.stream(value.substring(1,value.length()-1).split("\\|",-1))
                    .map(String::strip).toList();
            if (i>0 && cells.size()!=rows.getFirst().cells().size()) return false;
            if (i==1) {
                if (!cells.stream().allMatch(c -> c.matches(":?-{3,}:?"))) return false;
            } else rows.add(new Row(i+1,cells));
        }
        rows.forEach(row -> reserve(row.cells().stream().mapToLong(String::length).sum(),1L+row.cells().size()));
        addTable(rows,new Location(null,null,null,null,line,null,null,line,line+lines.size()-1),headings);
        return true;
    }

    private void pdf(Path path) throws Exception {
        try (var document = Loader.loadPDF(path.toFile())) {
            if (document.getNumberOfPages() > limits.getMaxPages()) fail(DocumentParsingError.PAGE_LIMIT);
            warn(ParsingWarnings.PDF_READING_ORDER, Location.none());
            if (document.getDocumentCatalog().getNames() != null && document.getDocumentCatalog().getNames().getEmbeddedFiles() != null)
                warn(ParsingWarnings.EMBEDDED_SKIPPED, Location.none());
            var pageText = new StringBuilder();
            var stripper = new PDFTextStripper() {
                @Override protected void startPage(PDPage page) throws IOException { pageText.setLength(0); super.startPage(page); }
                // PDFBox 的方向校正坐标相对裁剪框。先统一为未旋转的水平字框，再按页面旋转一次。
                @Override protected void writeString(String text, List<org.apache.pdfbox.text.TextPosition> positions)
                        throws IOException {
                    int start = pageText.length();
                    super.writeString(text,positions);
                    if (!geometry || positions.isEmpty() || text.isBlank()
                            || pageText.length() != start + text.length()) return;
                    var first = positions.getFirst();
                    if (first.getPageWidth() <= 0 || first.getPageHeight() <= 0) return;
                    double x = 1, y = 1, right = 0, bottom = 0;
                    for (var pos : positions) {
                        if (pos.getDir() != 0) return;
                        x = Math.min(x,pos.getXDirAdj()/first.getPageWidth());
                        y = Math.min(y,(pos.getYDirAdj()-pos.getHeightDir())/first.getPageHeight());
                        right = Math.max(right,(pos.getXDirAdj()+pos.getWidthDirAdj())/first.getPageWidth());
                        bottom = Math.max(bottom,pos.getYDirAdj()/first.getPageHeight());
                    }
                    if (x >= 0 && x < right && right <= 1 && y >= 0 && y < bottom && bottom <= 1) {
                        int block = blocks.size(), end = pageText.length();
                        var box = switch (first.getRotation()) {
                            case 0 -> new SourceLedger.Box(block,start,end,x,y,right,bottom);
                            case 90 -> new SourceLedger.Box(block,start,end,1-bottom,x,1-y,right);
                            case 180 -> new SourceLedger.Box(block,start,end,1-right,1-bottom,1-x,1-y);
                            case 270 -> new SourceLedger.Box(block,start,end,y,1-right,bottom,1-x);
                            default -> null;
                        };
                        if (box != null) {
                            reserve(0,1);
                            boxes.add(box);
                        }
                    }
                }
                @Override protected void endPage(PDPage page) throws IOException {
                    var location = new Location(getCurrentPageNo(),page.getRotation(),null,null,null,null,null,null,null);
                    if (geometry && page.getRotation()==0 && !pageText.toString().isBlank()) {
                        var result=PdfGridExtractor.read(page,blocks.size());
                        if (result.blocked()) warn(ParsingWarnings.PDF_GRID_UNCERTAIN,location);
                        for (var grid:result.grids()) {
                            reserve(0,grid.x().size()+grid.y().size()+grid.spans().size());
                            grids.add(grid);
                        }
                    }
                    if (pageText.toString().isBlank()) warn(ParsingWarnings.PDF_NO_TEXT, location);
                    if (page.getRotation() != 0) warn(ParsingWarnings.PDF_ROTATED, location);
                    // 写入时已计字符预算，这里只加块数，避免重复统计。
                    reserve(0,1); blocks.add(new Block(PAGE,pageText.toString(),location,List.of(),List.of()));
                    super.endPage(page);
                }
            };
            stripper.setSortByPosition(true);
            stripper.writeText(document, new Writer() {
                @Override public void write(char[] data, int offset, int length) { reserve(length,0); pageText.append(data,offset,length); }
                @Override public void flush() { }
                @Override public void close() { }
            });
            if (limits.getOcr().isEnabled()) {
                var engine = new TesseractOcrEngine(limits.getOcr(),geometry ? limits.getMaxStructureUnits() : 0);
                var processed = new PdfPageOcr(limits,engine).apply(document,blocks,
                        warning -> warn(warning.code(),warning.location()),geometry ? box -> {
                            reserve(0,1);
                            boxes.add(box);
                        } : null);
                long oldChars=blocks.stream().mapToLong(b -> b.text().length()).sum();
                reserve(processed.stream().mapToLong(b -> b.text().length()).sum()-oldChars,0);
                blocks.clear();blocks.addAll(processed);
                boxes.removeIf(box -> box.ocr() == null && PdfPageOcr.OCR.equals(blocks.get(box.block()).location().extractionMethod()));
                boxes.sort(java.util.Comparator.comparingInt(SourceLedger.Box::block).thenComparingInt(SourceLedger.Box::from));
                // 已补齐文字的页不再保留“无文本”告警；真实空白页仍保留覆盖事实。
                warnings.removeIf(w -> ParsingWarnings.PDF_NO_TEXT.equals(w.code()) && w.location().page()!=null
                        && !blocks.get(w.location().page()-1).text().isBlank());
            }
        }
    }

    private void add(Block block) { reserve(block.text().length(),1); blocks.add(block); }
    private void addRow(List<Row> rows, Row row) {
        reserve(row.cells().stream().mapToLong(String::length).sum(), 1L + row.cells().size()); rows.add(row);
    }
    private void addTable(List<Row> rows, Location location, List<String> headings) {
        if (rows.stream().allMatch(row -> row.cells().stream().allMatch(String::isBlank))) return;
        reserve(0,1); blocks.add(new Block(TABLE,"",location,headings,rows)); warn(ParsingWarnings.HEADER_ASSUMED,location);
    }
    private void warn(String code, Location location) {
        if (warnings.size() >= limits.getMaxStructureUnits()) fail(DocumentParsingError.STRUCTURE_LIMIT);
        warnings.add(new Warning(code,location));
    }
    private void reserve(long moreChars, long moreUnits) {
        chars += moreChars; units += moreUnits;
        if (chars > limits.getMaxTextChars()) fail(DocumentParsingError.TEXT_LIMIT);
        if (units > limits.getMaxStructureUnits()) fail(DocumentParsingError.STRUCTURE_LIMIT);
    }
    private static int lineCount(String text) {
        return Math.max(1, (int) text.lines().count());
    }
    private static void fail(DocumentParsingError error) { throw new DocumentParsingException(error,null); }
}
