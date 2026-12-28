package com.lrj.platform.knowledge.lifecycle;

import java.util.*;
import static com.lrj.platform.knowledge.lifecycle.ParsedDocument.*;

/** 已分区的一张可见表。只在渲染时组合路径，原始表头保持物理坐标。 */
public record TableRegion(int block, int depth, List<Column> columns, List<Row> data) {
    /** 原列号从 1 开始，来源是相对本块起点的账本单元编号。 */
    public record Column(int number,List<String> path,int occurrence,List<Integer> sources) {
        public Column {
            path = List.copyOf(path);
            sources = List.copyOf(sources);
        }
        String label() {
            return path.isEmpty() ? "第" + number + "列" : String.join(" / ",path);
        }
    }

    public TableRegion {
        columns = List.copyOf(columns);
        data = List.copyOf(data);
    }

    /** 深度为零表示表头未知，保留首行。拒绝把数据区的合并关系扩散到表头。 */
    static TableRegion read(int index,Block block,int depth,List<SourceLedger.Merge> spans) {
        var rows = block.rows();
        if (!TABLE.equals(block.kind()) || depth < 0 || depth > 4 || rows.size() <= depth)
            throw new IllegalArgumentException("TABLE_SHAPE");
        int width = rows.stream().mapToInt(row -> row.cells().size()).max().orElse(0);
        if (width == 0 || depth > 0 && rows.stream().anyMatch(row -> row.cells().size() != width))
            throw new IllegalArgumentException("TABLE_SHAPE");
        var anchors = new HashMap<Integer,Integer>();
        for (var span : spans) {
            if (span.firstRow() >= depth) continue;
            if (span.lastRow() >= depth) throw new IllegalArgumentException("TABLE_HEADER_CONFLICT");
            for (int r=span.firstRow(); r<=span.lastRow(); r++)
                for (int c=span.firstCol(); c<=span.lastCol(); c++)
                    anchors.put(r*width+c,span.firstRow()*width+span.firstCol());
        }
        // 按展开后的表头计费，防止单个超长合并标题被数万列重复放大。
        long remaining = 1_000_000;
        var columns = new ArrayList<Column>();
        var occurrences = new HashMap<List<String>,Integer>();
        for (int c=0; c<width; c++) {
            var path = new ArrayList<String>();
            var sources = new ArrayList<Integer>();
            for (int r=0; r<depth; r++) {
                int source = anchors.getOrDefault(r*width+c,r*width+c);
                String text = rows.get(source/width).cells().get(source%width);
                remaining -= text.length();
                if (remaining < 0) throw new DocumentParsingException(DocumentParsingError.STRUCTURE_LIMIT,null);
                if (text.isBlank() || sources.contains(source)) continue;
                sources.add(source);
                path.add(text);
            }
            var canonical = path.stream().map(BusinessKeyPlan::name).toList();
            columns.add(new Column(c+1,path,occurrences.merge(canonical,1,Integer::sum),sources));
        }
        return new TableRegion(index,depth,columns,rows.subList(depth,rows.size()));
    }

    /** 渲染保留原文、单位和顺序。表头行号仅供兼容装箱器，实际来源使用列坐标。 */
    public Row header() {
        return new Row(Math.max(1,data.getFirst().number()-1),columns.stream().map(Column::label).toList());
    }

    /** 仅让已知业务路径参与推断，不能把“供应商 / 编码”当作物料主体。 */
    Row roles() {
        return new Row(1,columns.stream().map(column -> {
            var path = column.path().stream().map(BusinessKeyPlan::name).toList();
            if (path.equals(List.of("物料","编码"))) return "物料编码";
            if (path.size() == 2 && Set.of("供货","报价").contains(path.getFirst())) return path.getLast();
            return path.size() == 1 ? path.getFirst() : "";
        }).toList());
    }
}
