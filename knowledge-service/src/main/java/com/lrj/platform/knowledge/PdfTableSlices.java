package com.lrj.platform.knowledge;

import com.lrj.platform.knowledge.lifecycle.*;
import com.lrj.platform.knowledge.lifecycle.SourceLedger.Range;
import java.util.*;
import java.util.function.ToIntFunction;

/** 只为已核实网格建立逐行证据。整份预检通过后才交给规划器，任何不确定处保留原页路径。 */
final class PdfTableSlices {
    record Slice(String text,String strategy,List<Range> sources) {}
    private PdfTableSlices() {}

    static Map<Integer,List<Slice>> prepare(SourceLedger ledger,TablePolicy policy,Runnable checkpoint,ToIntFunction<String> measure,
                                             int limit,int maximum,Map<Range,EvidencePlan.CellAddress> addresses) {
        if (!"pdf".equalsIgnoreCase(ledger.document().format())
                || ledger.document().blocks().stream().anyMatch(b -> !ParsedDocument.PAGE.equals(b.kind())))
            return Map.of();
        var tables = PdfTables.inspect(ledger,policy,checkpoint);
        if (tables.regions().isEmpty() || !tables.limitedBlocks().isEmpty()) return Map.of();
        var result = new TreeMap<Integer,List<Slice>>();
        var occupied = new TreeMap<Integer,BitSet>();
        var remaining = new Budget(maximum);
        for (var record : tables.records()) {
            checkpoint.run();
            if (record.required().size()>64) return Map.of();
            var ranges = new ArrayList<Range>();
            var rendered = new StringBuilder();
            int last=-1;
            for (var field:record.fields()) {
                boolean first=true;
                for (var box:field.parts()) {
                    int id=box.block();
                    String separator=rendered.isEmpty() ? "" : id!=last ? "\n" :
                            first ? "\t" : field.heading() ? " / " : " ";
                    if (ledger.units().get(id).block()!=id
                            || (long)rendered.length()+separator.length()+box.to()-box.from()>8192) return Map.of();
                    rendered.append(separator).append(ledger.text(id),box.from(),box.to());
                    first=false;
                    last=id;
                }
            }
            for (var box:record.required()) {
                int id=box.block();
                ranges.add(new Range(id,box.from(),box.to()));
                occupied.computeIfAbsent(id,k -> new BitSet()).set(box.from(),box.to());
            }
            var slice = new Slice(rendered.toString(),record.continued() ? "pdf-description" : "pdf-row",List.copyOf(ranges));
            if (!remaining.accept(slice,measure,limit)) return Map.of();
            // 续表使用首页的真实表头，片段仍按承载数据的物理页装箱。
            int page=record.continued() ? ranges.getFirst().unit() : ranges.getLast().unit();
            result.computeIfAbsent(page,k -> new ArrayList<>()).add(slice);
        }
        // 只回收表格占用区间的补集。保留正文真实偏移，避免重复把整页作为正文入片。
        for (var entry : occupied.entrySet()) {
            checkpoint.run();
            int id = entry.getKey();
            var out = result.computeIfAbsent(id,k -> new ArrayList<>());
            String original = ledger.text(id);
            var mask = entry.getValue();
            for (int from=mask.nextClearBit(0); from<original.length();) {
                int end = mask.nextSetBit(from);
                if (end<0) end=original.length();
                String text = original.substring(from,end);
                if (!text.isBlank()) {
                    var slice = new Slice(text,"pdf-prose",List.of(new Range(id,from,end)));
                    if (!remaining.accept(slice,measure,limit)) return Map.of();
                    out.add(slice);
                }
                from=mask.nextClearBit(end);
            }
            out.sort(Comparator.comparingInt(slice -> slice.sources.stream().filter(r -> r.unit()==id)
                    .findFirst().orElseThrow().from()));
        }
        indexCells(ledger,tables,addresses,checkpoint);
        return result;
    }

    /** 只登记已通过整表验证的物理范围。续表继承首页表头，不能给标题或正文虚构行列。 */
    private static void indexCells(SourceLedger ledger,PdfTables tables,Map<Range,EvidencePlan.CellAddress> addresses,
                                   Runnable checkpoint) {
        var pages=ledger.grids().stream().collect(java.util.stream.Collectors.groupingBy(PdfGrid::block));
        for (var region:tables.regions()) {
            checkpoint.run();
            var grids=pages.get(region.block());
            if (grids==null) continue;
            var grid=grids.get(region.index());
            int width=grid.x().size()-1;
            var anchors=grid.anchors();
            for (var line:region.rows()) for (var parts:line.parts()) for (var box:parts) {
                if (box.block()!=region.block()) continue;
                int anchor=anchors[grid.row(box.top())][grid.column(box.left())];
                var address=new EvidencePlan.CellAddress(region.index()+1,anchor/width+1,anchor%width+1);
                var key=new Range(region.block(),box.from(),box.to());
                var existing=addresses.putIfAbsent(key,address);
                if (existing!=null && !existing.equals(address)) throw new IllegalStateException("TABLE_SOURCE_CONFLICT");
            }
        }
    }

    private static final class Budget {
        private int chunks;
        private int bytes = 16*1024*1024;
        private int references = 1_000_000;
        Budget(int maximum) { chunks=maximum; }
        boolean accept(Slice slice,ToIntFunction<String> measure,int limit) {
            if (--chunks<0 || slice.text.length()>8192 || measure.applyAsInt(slice.text)>limit) return false;
            bytes-=slice.text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            references-=slice.sources.size()+1;
            return bytes>=0 && references>=0;
        }
    }
}
