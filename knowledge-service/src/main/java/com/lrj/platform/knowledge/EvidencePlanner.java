package com.lrj.platform.knowledge;

import com.lrj.platform.knowledge.ingest.job.IngestionModelWork;
import com.lrj.platform.knowledge.lifecycle.*;
import com.lrj.platform.knowledge.lifecycle.SourceLedger.Range;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.model.TokenCountEstimator;

import java.util.*;
import static com.lrj.platform.knowledge.EvidencePlan.*;
import static com.lrj.platform.knowledge.lifecycle.ParsedDocument.*;

/** v9 逐文档规划器。语义、标题和父子策略共用原件坐标、额度与取消信号。 */
final class EvidencePlanner {
    private final SourceLedger ledger;
    private final IngestionModelWork work;
    private final TokenCountEstimator estimator;
    private final int size, overlap, maximum, parentSize, parentOverlap;
    private final String strategy;
    private final MarkdownHeaderSplitter markdown;
    private final SemanticChunkingSplitter semantic;
    private final List<Chunk> chunks = new ArrayList<>();
    private final List<Parent> parents = new ArrayList<>();
    private final List<Group> groups = new ArrayList<>();
    private final Map<Integer,List<Integer>> byUnit = new HashMap<>();
    private final BitSet[] coverage;
    private int bytes, references;

    EvidencePlanner(ChunkingPreview.Preview input,IngestionModelWork work,TokenCountEstimator estimator,
                    String strategy,int size,int overlap,int maximum,int parentSize,int parentOverlap,
                    MarkdownHeaderSplitter markdown,SemanticChunkingSplitter semantic) {
        input.verifyGroups();
        this.ledger = input.ledger();
        this.work = work;
        this.estimator = estimator;
        this.strategy = strategy;
        this.size = size;
        this.overlap = overlap;
        this.maximum = Math.min(maximum,20_000);
        this.parentSize = parentSize;
        this.parentOverlap = parentOverlap;
        this.markdown = markdown;
        this.semantic = semantic;
        coverage = new BitSet[ledger.units().size()];
        for (var group : input.groups()) {
            int index = groups.size();
            groups.add(new Group(group.required()));
            for (var range : group.required()) {
                byUnit.computeIfAbsent(range.unit(),ignored -> new ArrayList<>()).add(index);
            }
        }
        if (size <= 0 || overlap < 0 || overlap >= size) throw invalid();
    }

    EvidencePlan plan(Map<Integer,List<Integer>> tables,Map<Integer,TablePolicy.Decision> decisions,TablePolicy policy) {
        var keys = new TreeMap<Integer,BusinessKeyPlan>();
        var addresses = new HashMap<Range,CellAddress>();
        Map<Integer,List<PdfTableSlices.Slice>> pdf = decisions == null ? Map.of()
                : PdfTableSlices.prepare(ledger,policy,work::localCheckpoint,this::measure,size,maximum,addresses);
        // 避免表区替换拆散跨页的主规则与例外。原组含跨页依赖时保留原文路径。
        if (!pdf.isEmpty()) {
            for (var group : groups) {
                int unit = group.required().getFirst().unit();
                if (group.required().stream().anyMatch(range -> range.unit()!=unit)) {
                    pdf = Map.of();
                    break;
                }
            }
        }
        if (policy!=null && policy.requiresPdfSeries() && pdf.isEmpty())
            throw new IllegalStateException("TABLE_SERIES_UNVERIFIED");
        int id = 0;
        int tableCount = 0;
        for (int b=0; b<ledger.document().blocks().size(); b++) {
            work.localCheckpoint();
            var block = ledger.document().blocks().get(b);
            if (TABLE.equals(block.kind())) {
                // 只处理已绑定表头的表区。没有明确表头时不得默默吃掉第一行。
                if (decisions == null && !tables.containsKey(b)) throw new IllegalArgumentException("TABLE_HEADER_UNCONFIRMED");
                id = table(block,id,tables.get(b),decisions == null ? null : decisions.get(b),keys,b);
                tableCount++;
            } else if (pdf.containsKey(b)) {
                for (var row : pdf.get(b)) {
                    work.localCheckpoint();
                    groups.add(new Group(row.sources()));
                    add(row.text(),row.strategy(),row.sources(),List.of(groups.size()-1),null);
                }
                id++;
            } else {
                if (CODE.equals(block.kind()) && block.text().isBlank()) throw invalid();
                if (!block.text().isBlank()) prose(id,block);
                id++;
            }
        }
        if ((decisions == null ? tables : decisions).size() != tableCount || id != coverage.length || chunks.isEmpty()) throw invalid();
        for (int i=0; i<id; i++) {
            work.localCheckpoint();
            String original = ledger.text(i);
            var covered = coverage[i];
            if (covered == null) {
                if (!original.isBlank()) throw invalid();
                continue;
            }
            for (int gap=covered.nextClearBit(0); gap<original.length();) {
                int next = covered.nextSetBit(gap);
                if (!original.substring(gap,next < 0 ? original.length() : next).isBlank()) throw invalid();
                if (next < 0) break;
                gap = covered.nextClearBit(next);
            }
        }
        if ("parent-child".equals(strategy)) joinParents();
        work.checkpoint();
        return new EvidencePlan(ledger,chunks,groups,parents,keys,pdf.isEmpty() ? Map.of() : addresses);
    }

    /** 只合并同章节、相邻、各自完整且没有分片的父文。重复标题仍另起一组。 */
    private void joinParents() {
        var merged = new ArrayList<Parent>();
        for (int i=0; i<chunks.size();) {
            var head = chunks.get(i);
            if (head.parent() == null) { i++; continue; }
            var source = parents.get(head.parent()).sources().getFirst();
            var spans = new ArrayList<Range>();
            spans.add(source);
            int end = i+1;
            String body = head.text();
            if (whole(head,source)) {
                while (end < chunks.size() && spans.size() < 64) {
                    work.localCheckpoint();
                    var next = chunks.get(end);
                    if (next.parent() == null) break;
                    var anchor = parents.get(next.parent()).sources().getFirst();
                    if (!whole(next,anchor) || !consecutive(spans.getLast(),anchor)) break;
                    String joined = body + "\n\n" + next.text();
                    if (joined.length() > 8192 || measure(joined) > parentSize) break;
                    body = joined;
                    spans.add(anchor);
                    end++;
                }
            } else {
                while (end < chunks.size() && head.parent().equals(chunks.get(end).parent())) end++;
            }
            int index = merged.size();
            merged.add(new Parent(spans));
            while (i < end) {
                var current = chunks.get(i);
                chunks.set(i++,new Chunk(current.text(),current.strategy(),current.sources(),current.evidence(),index));
            }
        }
        parents.clear();
        parents.addAll(merged);
    }

    private boolean whole(Chunk c,Range span) {
        return c.sources().getFirst().equals(span) && span.from()==0 && span.to()==ledger.text(span.unit()).length();
    }

    private boolean consecutive(Range a,Range b) {
        int ordinal = ledger.units().get(a.unit()).block();
        if (ledger.units().get(b.unit()).block()!=ordinal+1) return false;
        var prev = ledger.document().blocks().get(ordinal);
        var next = ledger.document().blocks().get(ordinal+1);
        if (!prev.headings().equals(next.headings())) return false;
        if (PAGE.equals(prev.kind()) && PAGE.equals(next.kind())) {
            Integer page = prev.location().page();
            return page != null && Integer.valueOf(page+1).equals(next.location().page())
                    && ChunkingPreview.limitation(next.text());
        }
        return TEXT.equals(prev.kind()) && TEXT.equals(next.kind()) && !next.text().stripLeading().startsWith("#")
                && (next.headings().isEmpty() || !next.text().strip().equals(next.headings().getLast().strip()));
    }

    private void prose(int id,Block block) {
        String text = block.text();
        boolean code = CODE.equals(block.kind());
        boolean nested = !code && strategy.equals("parent-child");
        String actual = code ? "code" : strategy;
        List<SourceSlice> sections = List.of(new SourceSlice(0,text.length()));
        if (!code && markdown != null) sections = markdown.located(text);
        if (!code && semantic != null) {
            var result = semantic.located(text,ledger.units().get(id).ends());
            if (result.isEmpty()) actual = "recursive-fallback";
            else sections = result;
        }
        int restored = 0;
        for (var section : sections) {
            var windows = nested ? split(text,section,parentSize,parentOverlap) : List.of(section);
            for (var window : windows) {
                Integer parent = null;
                if (nested) {
                    parent = parents.size();
                    parents.add(new Parent(List.of(new Range(id,window.from(),window.to()))));
                }
                for (var cut : split(text,window,size,code ? 0 : overlap)) {
                    work.localCheckpoint();
                    // 同一原句跨片复用组号。二分首个相交句，避免为每片重扫全文。
                    var ends = ledger.units().get(id).ends();
                    int first = Collections.binarySearch(ends,cut.from());
                    first = first < 0 ? -first-1 : first+1;
                    var ids = byUnit.get(id);
                    var refs = new LinkedHashSet<Integer>();
                    for (int j=first; j<ends.size(); j++) {
                        refs.add(ids.get(j));
                        if (ends.get(j) >= cut.to()) break;
                    }
                    int start = code ? restored : cut.from();
                    int end = cut.to();
                    if (code) restored = end;
                    add(text.substring(cut.from(),end),actual,List.of(new Range(id,start,end)),List.copyOf(refs),parent);
                }
            }
        }
        if (code && restored < text.length()) {
            if (restored == 0 || !text.substring(restored).isBlank()) throw invalid();
            var last = chunks.getLast();
            var span = last.sources().getFirst();
            chunks.set(chunks.size()-1,new Chunk(last.text(),last.strategy(),
                    List.of(new Range(id,span.from(),text.length())),last.evidence(),null));
            coverage[id].set(restored,text.length());
        }
    }

    /** 子窗口相对当前父文计算，只平移一次，空白间隔不参与字符串反查。 */
    private List<SourceSlice> split(String text, SourceSlice outer,int limit,int repeated) {
        String source = text.substring(outer.from(),outer.to());
        if (limit <= 0 || repeated < 0 || repeated >= limit) throw invalid();
        if (measure(source) <= limit) return List.of(outer);
        var splitter = new SourceWindows(limit,repeated,maximum-chunks.size(),estimator,work::localCheckpoint);
        var result = new ArrayList<SourceSlice>();
        for (var item : splitter.split(Document.from(source))) {
            int start = Integer.parseInt(item.metadata().getString("source_start")) + outer.from();
            int end = Integer.parseInt(item.metadata().getString("source_end")) + outer.from();
            if (!text.substring(start,end).equals(item.text())) throw invalid();
            result.add(new SourceSlice(start,end));
        }
        return result;
    }

    private int table(Block block,int start,List<Integer> declared,TablePolicy.Decision decision,
                      Map<Integer,BusinessKeyPlan> keys,int index) {
        var rows = block.rows();
        if (decision == null && rows.size() < 2) throw invalid();
        var result = decision == null ? TableFragmenter.split(rows.getFirst(),rows.subList(1,rows.size()),declared,
                size,maximum-chunks.size(),this::measure,work::localCheckpoint)
                : TableFragmenter.split(decision,size,maximum-chunks.size(),this::measure,work::localCheckpoint,
                        16*1024*1024-bytes);
        keys.put(index,result.key());
        var units = new HashMap<Integer,Integer>();
        int next = start;
        for (var row : rows) {
            units.put(row.number(),next);
            next += row.cells().size();
        }
        var cells = new HashMap<Integer,Integer>();
        for (var f : result.fragments()) {
            work.localCheckpoint();
            int row = units.get(f.row());
            var sources = new ArrayList<Range>();
            var headings = new ArrayList<Integer>(result.key().columns());
            if (f.column() > 0) headings.add(f.column()-1);
            headings.sort(Integer::compare);
            // 合并格只引用锚点一次，生成的路径分隔符不属于原文。
            var headers = new TreeSet<Integer>();
            for (int col : headings) {
                if (decision == null) headers.add(col);
                else headers.addAll(decision.region().columns().get(col).sources());
            }
            for (int offset : headers) full(sources,start+offset);
            for (int col : headings) {
                if (col == f.column()-1) {
                    if (f.to() > f.from()) sources.add(new Range(row+col,f.from(),f.to()));
                } else full(sources,row+col);
            }
            // 同一字段的各碎片共享完整原值，生成的行号和 CSV 引号不能成为证据。
            var refs = new ArrayList<Integer>();
            if (f.column() == 0 || f.to() > f.from()) {
                int cell = row + Math.max(0,f.column()-1);
                refs.add(cells.computeIfAbsent(cell,ignored -> {
                    var required = new ArrayList<Range>();
                    for (int offset : headers) full(required,start+offset);
                    for (int col : headings) full(required,row+col);
                    groups.add(new Group(required));
                    return groups.size()-1;
                }));
            }
            add(f.rendered(),result.key().mode().name(),sources,refs,null);
        }
        return next;
    }

    private void full(List<Range> ranges,int id) {
        int length = ledger.text(id).length();
        if (length > 0) ranges.add(new Range(id,0,length));
    }

    private int measure(String text) {
        return estimator == null ? text.length() : estimator.estimateTokenCountInText(text);
    }

    private void add(String text,String actual,List<Range> ranges,List<Integer> ids,Integer parent) {
        bytes = Math.addExact(bytes,text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        references = Math.addExact(references,ranges.size()+ids.size());
        if (chunks.size() >= maximum || bytes > 16*1024*1024 || references > 1_000_000
                || measure(text) > size || text.isBlank()) throw invalid();
        for (var range : ranges) {
            int id = range.unit();
            if (coverage[id] == null) coverage[id] = new BitSet();
            coverage[id].set(range.from(),range.to());
        }
        chunks.add(new Chunk(text,actual,ranges,ids,parent));
    }

    private static DocumentParsingException invalid() {
        return new DocumentParsingException(DocumentParsingError.STRUCTURE_LIMIT,null);
    }
}
