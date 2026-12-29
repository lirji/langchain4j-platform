package com.lrj.platform.knowledge.lifecycle;

import com.lrj.platform.knowledge.ChunkIndexing;
import com.lrj.platform.knowledge.EvidencePlan;
import com.lrj.platform.knowledge.SemanticChunkingSplitter;
import java.util.HashMap;
import java.util.Map;
import com.lrj.platform.knowledge.ParentChildSplitter;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentSplitter;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.TokenCountEstimator;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static com.lrj.platform.knowledge.lifecycle.ParsedDocument.*;

/** 结构先限定边界，既有策略仅在块内工作；表格重复表头并携带行列定位，所有最终尺寸再次校验。 */
public final class StructuredDocumentSplitter {
    private final int maxSize, maxChunks;
    private final DocumentSplitter fallback;
    private final TokenCountEstimator estimator;

    public StructuredDocumentSplitter(int maxSize, int maxChunks, DocumentSplitter fallback, TokenCountEstimator estimator) {
        this.maxSize = maxSize; this.maxChunks = maxChunks; this.fallback = fallback; this.estimator = estimator;
    }

    /** 原始结构不含租户身份；由已认证的入库层提供 metadata，源文件不能覆盖 tenant/doc/version。 */
    public List<TextSegment> split(ParsedDocument parsed, Metadata base) {
        return split(parsed,base,() -> {});
    }

    /** 在结构循环内复核取消和预算，避免大表只在整文处理完成后响应。 */
    public List<TextSegment> split(ParsedDocument parsed, Metadata base, Runnable checkpoint) {
        return render(parsed, base, checkpoint, null, Map.of());
    }

    /** v9 完成整文规划后按原件单元定位正文。普通检索继续保留表头行锚和可还原代码格式。 */
    public List<TextSegment> splitV9(EvidencePlan plan, Metadata base, Runnable checkpoint) {
        var ledger = plan.ledger();
        var prose = new HashMap<Integer, List<EvidencePlan.Chunk>>();
        for (var chunk : plan.chunks()) {
            checkpoint.run();
            if (chunk.sources().isEmpty()) continue;
            var unit = ledger.units().get(chunk.sources().getFirst().unit());
            if (unit.row() < 0 && !CODE.equals(ledger.document().blocks().get(unit.block()).kind())) {
                prose.computeIfAbsent(unit.block(), ignored -> new ArrayList<>()).add(chunk);
            }
        }
        return render(ledger.document(), base.copy().put("chunking_version", "v9"), checkpoint, plan, prose);
    }

    private List<TextSegment> render(ParsedDocument parsed, Metadata base, Runnable checkpoint,
                                     EvidencePlan plan, Map<Integer, List<EvidencePlan.Chunk>> prose) {
        var parents = new HashMap<Integer, String>();
        List<TextSegment> out = new ArrayList<>(); int blockIndex = 0;
        for (Block block : parsed.blocks()) {
            checkpoint.run();
            Metadata metadata = base.copy();
            metadata.put("source_format", parsed.format()); metadata.put("source_block", Integer.toString(blockIndex++));
            metadata.put("source_kind", block.kind()); block.location().metadata().forEach(metadata::put);
            if (!block.headings().isEmpty()) {
                metadata.put("section", block.headings().getLast()); metadata.put("breadcrumb", String.join(" > ", block.headings()));
            }
            if (!parsed.warnings().isEmpty()) {
                metadata.put(WARNINGS, parsed.warnings().stream().map(Warning::code).distinct().sorted().collect(Collectors.joining(",")));
                String missing = parsed.warnings().stream().filter(w -> ParsingWarnings.PDF_NO_TEXT.equals(w.code()))
                        .map(w -> String.valueOf(w.location().page())).collect(Collectors.joining(","));
                if (!missing.isEmpty()) metadata.put("source_pages_without_text", missing);
            }
            if (TABLE.equals(block.kind())) table(block,metadata,out,checkpoint);
            else if (CODE.equals(block.kind())) {
                // 代码禁用重叠。超长纯空白不送模型，作为内部还原信息跟随相邻片段。
                if (block.text().isBlank()) fail();
                var windows = new SourceWindows(maxSize, 0, maxChunks, estimator, checkpoint)
                        .split(Document.from(block.text(),metadata));
                int cursor = 0, part = 0;
                for (var window : windows) {
                    var values = window.metadata().copy();
                    int start = Integer.parseInt(values.getString("source_start"));
                    if (start > cursor) values.put("code_gap_before", block.text().substring(cursor, start));
                    cursor = Integer.parseInt(values.getString("source_end"));
                    if (windows.size() > 1) values.put("source_code_fragment",Integer.toString(++part));
                    if (window == windows.getLast() && cursor < block.text().length())
                        values.put("code_gap_after",block.text().substring(cursor));
                    add(out,window.text(),values);
                }
            }
            else if (plan != null && !block.text().isBlank()) {
                var chunks = prose.get(blockIndex - 1);
                if (chunks == null || chunks.isEmpty()) fail();
                for (var chunk : chunks) {
                    checkpoint.run();
                    var span = chunk.sources().getFirst();
                    var values = metadata.copy().put(SemanticChunkingSplitter.ACTUAL_STRATEGY, chunk.strategy())
                            .put("source_start", Integer.toString(span.from())).put("source_end", Integer.toString(span.to()));
                    if (chunk.parent() != null) {
                        // 只按规划器提供的原文范围复原，禁止从模型增强文本反查。
                        String body = parents.computeIfAbsent(chunk.parent(), id -> plan.parents().get(id).sources().stream()
                                .map(r -> plan.ledger().text(r.unit()).substring(r.from(), r.to()))
                                .collect(Collectors.joining("\n\n")));
                        values.put(ParentChildSplitter.PARENT_ID, chunk.parent().toString())
                                .put(ParentChildSplitter.PARENT_TEXT, body);
                        if (!body.equals(chunk.text())) values.put("parent_partial", "true");
                    }
                    add(out, chunk.text(), values);
                }
            }
            else if (!block.text().isBlank()) {
                String actual = fallback instanceof ParentChildSplitter ? "parent-child"
                        : fallback instanceof SourceWindows ? "recursive" : "markdown-header";
                List<TextSegment> chunks = fallback.split(Document.from(block.text(),metadata));
                for (TextSegment chunk : chunks) {
                    var values = chunk.metadata().copy();
                    if (values.getString(com.lrj.platform.knowledge.SemanticChunkingSplitter.ACTUAL_STRATEGY) == null)
                        values.put(com.lrj.platform.knowledge.SemanticChunkingSplitter.ACTUAL_STRATEGY, actual);
                    String parent = values.getString(ParentChildSplitter.PARENT_ID);
                    if (parent != null) values.put(ParentChildSplitter.PARENT_ID, metadata.getString("source_block") + ":" + parent);
                    // 语义策略等兜底也必须遵守最终模型输入尺寸，不能因上层策略返回超大段而绕过预算。
                    if (size(chunk.text()) <= maxSize) add(out,chunk.text(),values);
                    else for (String part : fragments("",chunk.text())) add(out,part,values);
                }
            }
        }
        if (plan == null && fallback instanceof ParentChildSplitter legacy) joinParents(out, legacy.parentLimit(), checkpoint);
        return ChunkIndexing.sequential(out);
    }

    /** 保留每个子块的页、段、行位置，只共享同章节连续短块的回答上下文。 */
    private void joinParents(List<TextSegment> out, int limit, Runnable checkpoint) {
        for (int begin = 0; begin < out.size();) {
            checkpoint.run();
            var first = out.get(begin);
            int end = begin + 1;
            if (standalone(first)) {
                String body = first.text();
                while (end < out.size()) {
                    var next = out.get(end);
                    var previous = out.get(end - 1).metadata();
                    if (!standalone(next) || !continuous(previous, next)
                            || !java.util.Objects.equals(first.metadata().getString("breadcrumb"), next.metadata().getString("breadcrumb"))
                            || Integer.parseInt(next.metadata().getString("source_block")) !=
                               Integer.parseInt(previous.getString("source_block")) + 1) break;
                    String candidate = body + "\n\n" + next.text();
                    if (size(candidate) > limit) break;
                    body = candidate;
                    end++;
                }
                if (end > begin + 1) {
                    String id = first.metadata().getString(ParentChildSplitter.PARENT_ID);
                    for (int j = begin; j < end; j++) {
                        out.get(j).metadata().put(ParentChildSplitter.PARENT_ID,id);
                        out.get(j).metadata().put(ParentChildSplitter.PARENT_TEXT,body);
                    }
                }
            }
            begin = end;
        }
    }

    /** PDF 只对相邻页的显式例外条款续接，避免跨过空页或混入下一章。 */
    private boolean continuous(Metadata previous, TextSegment next) {
        var current = next.metadata();
        if (!previous.getString("source_kind").equals(current.getString("source_kind"))) return false;
        if (TEXT.equals(current.getString("source_kind"))) {
            // 重复标题可能具有完全相同的路径。碰到标题块仍须开启新父文。
            String section = current.getString("section");
            String body = next.text().strip();
            if (section == null) return true;
            if ("markdown".equals(current.getString("source_format")))
                return !body.startsWith("#") && !body.lines().skip(1).findFirst()
                        .map(line -> line.strip().matches("=+|-+")).orElse(false);
            return !body.equals(section.strip());
        }
        String page = previous.getString("source_page");
        String following = current.getString("source_page");
        String text = next.text().stripLeading().toLowerCase(java.util.Locale.ROOT);
        return page != null && following != null && Integer.parseInt(page) + 1 == Integer.parseInt(following)
                && (text.startsWith("except ") || text.startsWith("但") || text.startsWith("以下情形除外"));
    }

    private boolean standalone(TextSegment item) {
        return item.metadata().getString("parent_partial") == null && (TEXT.equals(item.metadata().getString("source_kind"))
                || "pdf".equals(item.metadata().getString("source_format")) && PAGE.equals(item.metadata().getString("source_kind")))
                && item.text().equals(item.metadata().getString(ParentChildSplitter.PARENT_TEXT))
                && "0".equals(item.metadata().getString("source_start"))
                && item.metadata().getString(ParentChildSplitter.PARENT_ID) != null;
    }

    private void table(Block block, Metadata base, List<TextSegment> out, Runnable checkpoint) {
        List<Row> rows = block.rows();
        Row header = rows.stream().filter(row -> row.cells().stream().anyMatch(cell -> !cell.isBlank())).findFirst().orElse(null);
        if (header == null) return;
        int width = rows.stream().mapToInt(row -> row.cells().size()).max().orElse(0);
        List<List<Integer>> groups = new ArrayList<>();
        List<Integer> group = new ArrayList<>(); group.add(0);
        for (int column = 1; column < width; column++) {
            List<Integer> candidate = new ArrayList<>(group); candidate.add(column);
            // 宽表列组保留首列便于识别记录；列标题预算留出正文空间。
            if (size(render(header,candidate) + "\n") > maxSize / 2 && group.size() > 1) {
                groups.add(List.copyOf(group)); group = new ArrayList<>(List.of(0));
            }
            group.add(column);
        }
        groups.add(List.copyOf(group));
        for (List<Integer> columns : groups) {
            String prefix = render(header,columns) + "\n";
            if (size(prefix) >= maxSize) fail(); // 单个超长字段名也不能静默丢弃或截断。
            List<Row> pending = new ArrayList<>(); StringBuilder body = new StringBuilder();
            for (Row row : rows) {
                checkpoint.run();
                if (row.number() <= header.number()) continue;
                String raw = render(row,columns) + "\n";
                if (!body.isEmpty() && size(prefix + body + raw) > maxSize) {
                    tableChunk(out,prefix + body,base,pending.getFirst().number(),pending.getLast().number(),columns,0);
                    pending.clear(); body.setLength(0);
                }
                if (size(prefix + raw) > maxSize) {
                    // 长行先按列收窄，避免在不同单元格之间盲切，把字段标识拆成无法检索的两半。
                    // 仅将首列作为行锚点，不能只索引一个脱离数据的键。
                    for (Integer column : columns) {
                        if (column == 0 && columns.size() > 1) continue;
                        List<Integer> cellColumns = column == 0 ? List.of(0) : List.of(0,column);
                        String cellHeader = render(header,cellColumns) + "\n";
                        String cellValue = render(row,cellColumns) + "\n";
                        if (size(cellHeader) >= maxSize) fail();
                        if (size(cellHeader + cellValue) <= maxSize)
                            tableChunk(out,cellHeader + cellValue,base,row.number(),row.number(),cellColumns,0);
                        else {
                            // 单个超长单元格最终分段，保留行/列/片段定位，不声称每片都是完整 CSV 记录。
                            int part = 0;
                            String anchor = column == 0 ? "" : render(row,List.of(0)) + ",";
                            if (size(cellHeader + anchor) >= maxSize) fail();
                            for (String fragment : fragments(cellHeader + anchor,cellValue.substring(anchor.length())))
                                tableChunk(out,fragment,base,row.number(),row.number(),cellColumns,++part);
                        }
                    }
                } else { pending.add(row); body.append(raw); }
            }
            if (!body.isEmpty()) tableChunk(out,prefix + body,base,pending.getFirst().number(),pending.getLast().number(),columns,0);
            else if (rows.stream().noneMatch(row -> row.number() > header.number()))
                tableChunk(out,prefix,base,header.number(),header.number(),columns,0);
        }
    }

    private String render(Row row, List<Integer> columns) {
        return csv(columns.stream().map(index -> index < row.cells().size() ? row.cells().get(index) : "").toList());
    }
    private void tableChunk(List<TextSegment> out, String text, Metadata base, int start, int end, List<Integer> columns, int part) {
        Metadata metadata = base.copy();
        metadata.put("source_row_start",Integer.toString(start)); metadata.put("source_row_end",Integer.toString(end));
        metadata.put("source_columns",columns.stream().map(c -> Integer.toString(c + 1)).collect(Collectors.joining(",")));
        metadata.put(SOURCE_LOCATION, (base.getString(SOURCE_LOCATION) == null ? "" : base.getString(SOURCE_LOCATION) + ";")
                + "rows=" + start + "-" + end + ";columns=" + metadata.getString("source_columns"));
        if (part > 0) metadata.put("source_row_fragment",Integer.toString(part));
        add(out,text,metadata);
    }

    /** 长单元格保留全部字符并记录同一行的分段；不在 UTF-16 代理对中间截断。 */
    private List<String> fragments(String prefix, String text) {
        List<String> result = new ArrayList<>();
        int start = 0;
        var boundaries = new java.util.BitSet(text.length() + 1);
        var matcher = SourceWindows.GRAPHEME.matcher(text);
        boundaries.set(0);
        while (matcher.find()) boundaries.set(matcher.end());
        while (start < text.length()) {
            // 字符预算直接定位；Token 模式指数扩窗，避免逐片反复编码大半篇剩余文档。
            int available = text.length() - start;
            int best = start + Math.min(available, Math.max(0, maxSize - prefix.length()));
            int low = start + 1, high = start + Math.min(available, maxSize);
            if (estimator != null) {
                best = start;
                while (high < text.length() && size(prefix + text.substring(start, high)) <= maxSize) {
                    best = high;
                    low = high + 1;
                    high = (int) Math.min(text.length(), start + 2L * (high - start));
                }
            }
            while (estimator != null && low <= high) {
                int end = (low + high) >>> 1;
                if (size(prefix + text.substring(start,end)) <= maxSize) { best = end; low = end + 1; }
                else high = end - 1;
            }
            best = boundaries.previousSetBit(best);
            while (best > start && size(prefix + text.substring(start,best)) > maxSize)
                best = boundaries.previousSetBit(best - 1);
            if (best == start) fail();
            // 在可用区间后半段优先保留完整行，其次选句末。没有合适边界时按硬预算切分。
            if (best < text.length()) {
                int lower = start + (best - start) / 2;
                int candidate = -1;
                for (int i = best - 1; i >= lower; i--) {
                    if (!boundaries.get(i + 1)) continue;
                    char current = text.charAt(i);
                    if (current == '\n') { candidate = i + 1; break; }
                    if (candidate < 0 && "。！？；!?;".indexOf(current) >= 0) candidate = i + 1;
                }
                // Token 数并非严格单调，换到语义边界后需要重新验证。
                if (candidate > start && candidate < best && size(prefix + text.substring(start,candidate)) <= maxSize) best = candidate;
            }
            result.add(prefix + text.substring(start,best)); start = best;
            if (result.size() > maxChunks) fail();
        }
        return result;
    }
    private void add(List<TextSegment> out, String text, Metadata metadata) {
        if (out.size() >= maxChunks || size(text) > maxSize || text.isBlank()
                || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(text)) fail();
        if(metadata.getString(com.lrj.platform.knowledge.SemanticChunkingSplitter.ACTUAL_STRATEGY)==null)
            metadata.put(com.lrj.platform.knowledge.SemanticChunkingSplitter.ACTUAL_STRATEGY,"structure");
        out.add(TextSegment.from(text,metadata));
    }
    private int size(String value) { return estimator == null ? value.length() : estimator.estimateTokenCountInText(value); }
    private static void fail() { throw new DocumentParsingException(DocumentParsingError.STRUCTURE_LIMIT,null); }
}
