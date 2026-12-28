package com.lrj.platform.knowledge.lifecycle;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.ToIntFunction;
import static com.lrj.platform.knowledge.lifecycle.ParsedDocument.*;
import static com.lrj.platform.knowledge.lifecycle.SourceLedger.Range;

/** 隔离解析与证据预览。没有发布、模型调用或访问在线目录的能力。 */
public final class ChunkingPreview implements AutoCloseable {
    private final ForkedDocumentParser parser;
    private final DocumentParsingProperties limits;

    /** 同一实例共享子进程准入额度，调用方负责关闭。 */
    public ChunkingPreview(DocumentParsingProperties limits) {
        this.limits = limits;
        this.parser = new ForkedDocumentParser(limits);
    }

    /** 先校验跨进程账本，再生成完整原文组。表格由单独入口显式指定可信表头。 */
    public Preview inspect(InputStream source, String filename) {
        var ledger = parser.parseLedger(source,filename);
        return fromLedger(ledger,limits.getMaxResultBytes());
    }

    /** 仅使用已复核的解析账本建立必需集合。 */
    static Preview fromLedger(SourceLedger ledger,int byteLimit) {
        return new Preview(ledger,groupsFor(ledger),byteLimit);
    }

    private static List<Group> groupsFor(SourceLedger ledger) {
        var groups = new ArrayList<Group>();
        var current = new ArrayList<Range>();
        int previous = -1;
        for (int id = 0; id < ledger.units().size(); id++) {
            var unit = ledger.units().get(id);
            if (unit.row() >= 0) continue;
            var block = ledger.document().blocks().get(unit.block());
            String text = ledger.text(id);
            int from = 0;
            for (int end : unit.ends()) {
                String raw = text.substring(from,end);
                // 只对同段或紧邻同章节的明确限制词求闭包，绝不跨表或代码块。
                boolean joined = previous >= 0 && adjacent(ledger,previous,id) && limitation(raw);
                if (!joined && !current.isEmpty()) {
                    groups.add(new Group(current));
                    current.clear();
                }
                current.add(new Range(id,from,end));
                previous = CODE.equals(block.kind()) ? -1 : id;
                from = end;
            }
        }
        if (!current.isEmpty()) groups.add(new Group(current));
        return List.copyOf(groups);
    }

    private static boolean adjacent(SourceLedger ledger,int previous,int next) {
        if (previous == next) return true;
        int a = ledger.units().get(previous).block();
        int b = ledger.units().get(next).block();
        if (a+1 != b) return false;
        var blocks = ledger.document().blocks();
        var left = blocks.get(a);
        var right = blocks.get(b);
        if (!left.headings().equals(right.headings())) return false;
        if (PAGE.equals(left.kind()) && PAGE.equals(right.kind())) {
            Integer page = left.location().page();
            return page != null && Integer.valueOf(page+1).equals(right.location().page());
        }
        return TEXT.equals(left.kind()) && TEXT.equals(right.kind())
                && (right.headings().isEmpty() || !right.text().strip().equals(right.headings().getLast().strip()));
    }

    /** 父块合并与证据绑定共用限制条款规则。 */
    public static boolean limitation(String raw) {
        String text = raw.strip().toLowerCase(Locale.ROOT);
        return text.startsWith("以下情形除外") || text.startsWith("但") || text.startsWith("仅当") || text.startsWith("除非")
                || text.startsWith("except ") || text.endsWith("除外。") || text.endsWith("除外");
    }

    public record Group(List<Range> required) {
        public Group { required = List.copyOf(required); }
    }

    public record Link(int fromPage, int toPage, TableContinuation.Decision decision) {}

    public record Preview(SourceLedger ledger, List<Group> groups, int byteLimit) {
        public Preview {
            groups = List.copyOf(groups);
            if (byteLimit <= 0) throw new IllegalArgumentException("invalid byte limit");
        }

        /** 保留历史构造器，进入证据规划前拒绝调用者重排或截短必需集合。 */
        public void verifyGroups() {
            if (!groups.equals(groupsFor(ledger))) throw new IllegalArgumentException("invalid evidence groups");
        }

        /** 按原件块号读取布局。位置不充分时保留原页，禁止把低置信结果当成自动续行依据。 */
        public PdfWordLayout layout(int block) {
            var page = ledger.document().blocks().get(block);
            if (!PAGE.equals(page.kind())) throw new IllegalArgumentException("PDF_PAGE_REQUIRED");
            var words = ledger.boxes().stream().filter(box -> box.block()==block).toList();
            return PdfWordLayout.resolve(page.text(),words);
        }

        /** 只报告连续性，不改写来源。每次连接均核对链首，空页重置候选。 */
        public List<Link> links() {
            var byBlock = ledger.boxes().stream().collect(java.util.stream.Collectors.groupingBy(SourceLedger.Box::block));
            var result = new ArrayList<Link>();
            PdfTableDetector.Region first = null, previous = null;
            for (int i = 0; i < ledger.document().blocks().size(); i++) {
                var region = PdfTableDetector.detect(ledger,i,byBlock.getOrDefault(i,List.of())).orElse(null);
                if (previous != null && region != null) {
                    var decision = TableContinuation.resolve(first.edge(true),List.of(previous.edge(true)),
                            List.of(region.edge(false))).getFirst();
                    result.add(new Link(previous.page(),region.page(),decision));
                    if (decision.outcome() != TableContinuation.Outcome.JOIN) first = region;
                } else first = region;
                previous = region;
            }
            return List.copyOf(result);
        }

        /** 命中任意一句时同时返回规则和例外。放不下则整组不可用。 */
        public List<Range> resolve(int unit,int offset,int maxChars) {
            for (Group group : groups) {
                if (group.required.stream().noneMatch(r -> r.unit() == unit && r.from() <= offset && offset < r.to()))
                    continue;
                if (group.required.size() > 64) return List.of();
                long length = group.required.size()-1;
                for (var range : group.required) length += range.to()-range.from();
                if (length > Math.min(8192,maxChars)) return List.of();
                return group.required;
            }
            return List.of();
        }

        /** 仅对调用者确认为单表且首行为表头的块执行，不自动丢弃首个数据行。 */
        public TableFragmenter.Result table(int block,List<Integer> declared,int size,int count,
                                            ToIntFunction<String> measure,Runnable checkpoint) {
            var source = ledger.document().blocks().get(block);
            if (!TABLE.equals(source.kind()) || source.rows().size() < 2 || size < 1 || count < 1)
                throw new IllegalArgumentException("TABLE_SHAPE");
            var rows = source.rows();
            return TableFragmenter.split(rows.getFirst(),rows.subList(1,rows.size()),declared,
                    size,Math.min(count,20_000),measure,checkpoint,byteLimit);
        }
    }

    @Override public void close() { parser.close(); }
}
