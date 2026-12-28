package com.lrj.platform.knowledge;

import com.lrj.platform.knowledge.lifecycle.SourceLedger;
import com.lrj.platform.knowledge.lifecycle.SourceLedger.Range;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import com.lrj.platform.knowledge.lifecycle.BusinessKeyPlan;

/** 单份文档的不可变证据计划。位置由切分时的区间计算，禁止用显示文本或排名寻找来源。 */
public final class EvidencePlan {
    /** 原件页内物理网格号及行列号均从 1 开始，合并单元格引用左上角锚点。 */
    public record CellAddress(int table,int row,int column) {}
    private final Map<Range,CellAddress> pdfCells;
    public Map<Range,CellAddress> pdfCells() { return pdfCells; }
    private final SourceLedger ledger;
    private final Map<Integer,BusinessKeyPlan> tableKeys;

    /** 记录实际装箱后的最终方案，不含任何业务键值。 */
    public Map<Integer,BusinessKeyPlan> tableKeys() { return tableKeys; }
    private final List<Chunk> chunks;
    private final List<Group> groups;
    private final List<Parent> parents;

    /** 限定由同包规划器构造，外部输入不能直接拼装可归档证据。 */
    EvidencePlan(SourceLedger ledger,List<Chunk> chunks,List<Group> groups,List<Parent> parents,
                 Map<Integer,BusinessKeyPlan> tableKeys,Map<Range,CellAddress> pdfCells) {
        this.pdfCells=Map.copyOf(pdfCells);
        this.tableKeys = Map.copyOf(tableKeys);
        this.ledger = ledger;
        this.chunks = List.copyOf(chunks);
        this.groups = List.copyOf(groups);
        this.parents = List.copyOf(parents);
    }

    public SourceLedger ledger() { return ledger; }
    public List<Chunk> chunks() { return chunks; }
    public List<Group> groups() { return groups; }
    public List<Parent> parents() { return parents; }

    /** 子片的 evidence 指向完整条款，sources 只表示本片实际覆盖的原件部分。 */
    public record Chunk(String text,String strategy,List<Range> sources,List<Integer> evidence,Integer parent) {
        public Chunk {
            sources = List.copyOf(sources);
            evidence = List.copyOf(evidence);
        }
    }

    public record Parent(List<Range> sources) {
        public Parent { sources = List.copyOf(sources); }
    }

    public record Group(List<Range> required) {
        public Group { required = List.copyOf(required); }
    }

    /** 命中按排名处理，跨片重复组只取一次。每组要么带齐限制条件，要么不输出。 */
    public List<Group> select(List<Integer> ranked,int charBudget,int entryBudget) {
        int chars = Math.min(charBudget,16_384);
        int entries = Math.min(entryBudget,128);
        var seen = new LinkedHashSet<Integer>();
        var selected = new ArrayList<Group>();
        for (int hit : ranked) {
            for (int id : chunks.get(hit).evidence()) {
                if (!seen.add(id)) continue;
                var group = groups.get(id);
                int count = group.required.size();
                if (count == 0 || count > 64 || count > entries) continue;
                long size = count - 1L;
                for (var range : group.required) size += range.to()-range.from();
                long cost = size + (selected.isEmpty() ? 0 : 1);
                if (size > 8192 || cost > chars) continue;
                chars -= (int)cost;
                entries -= count;
                selected.add(group);
            }
        }
        return List.copyOf(selected);
    }
}
