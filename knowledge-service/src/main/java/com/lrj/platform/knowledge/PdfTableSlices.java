package com.lrj.platform.knowledge;

import com.lrj.platform.knowledge.lifecycle.*;
import com.lrj.platform.knowledge.lifecycle.SourceLedger.Range;
import java.util.*;
import java.util.function.ToIntFunction;

/** 只为已核实网格建立逐行证据。整份预检通过后才交给规划器，任何不确定处保留原页路径。 */
final class PdfTableSlices {
    record Slice(String text,String strategy,List<Range> sources) {}
    private PdfTableSlices() {}

    static Map<Integer,List<Slice>> prepare(SourceLedger ledger,Runnable checkpoint,ToIntFunction<String> measure,
                                             int limit,int maximum) {
        if (!"pdf".equalsIgnoreCase(ledger.document().format())
                || ledger.document().blocks().stream().anyMatch(b -> !ParsedDocument.PAGE.equals(b.kind())))
            return Map.of();
        var tables = PdfTables.inspect(ledger,checkpoint);
        if (tables.regions().isEmpty() || !tables.limitedBlocks().isEmpty()) return Map.of();
        var result = new TreeMap<Integer,List<Slice>>();
        var occupied = new TreeMap<Integer,BitSet>();
        var remaining = new Budget(maximum);
        for (var record : tables.records()) {
            checkpoint.run();
            if (record.required().size()>64) return Map.of();
            var ranges = new ArrayList<Range>();
            var rendered = new StringBuilder();
            int last = -1;
            for (var box : record.required()) {
                int id = box.block();
                if (ledger.units().get(id).block()!=id || rendered.length()+box.to()-box.from()+1>8192) return Map.of();
                if (!rendered.isEmpty()) rendered.append(id==last ? '\t' : '\n');
                rendered.append(ledger.text(id),box.from(),box.to());
                ranges.add(new Range(id,box.from(),box.to()));
                occupied.computeIfAbsent(id,k -> new BitSet()).set(box.from(),box.to());
                last=id;
            }
            var slice = new Slice(rendered.toString(),record.continued() ? "pdf-description" : "pdf-row",List.copyOf(ranges));
            if (!remaining.accept(slice,measure,limit)) return Map.of();
            result.computeIfAbsent(ranges.getFirst().unit(),k -> new ArrayList<>()).add(slice);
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
            out.sort(Comparator.comparingInt(slice -> slice.sources.getFirst().from()));
        }
        return result;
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
