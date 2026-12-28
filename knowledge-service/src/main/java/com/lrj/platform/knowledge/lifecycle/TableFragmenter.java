package com.lrj.platform.knowledge.lifecycle;

import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntFunction;
import static com.lrj.platform.knowledge.lifecycle.ParsedDocument.*;

/** 对可信表区按值拆片。先切原值再转义，重复的键只作上下文。 */
public final class TableFragmenter {
    private TableFragmenter() {}
    public record Fragment(int row, int column, int from, int to, String rendered) {}
    public record Result(BusinessKeyPlan key, List<Fragment> fragments) {
        public Result { fragments = List.copyOf(fragments); }
    }

    /** 同一表统一使用业务键或物理定位。声明键失效时不得降级发布。 */
    public static Result split(Row header, List<Row> data, List<Integer> declared, int limit, int maxChunks,
                               ToIntFunction<String> measure, Runnable checkpoint) {
        return split(header,data,declared,limit,maxChunks,measure,checkpoint,16*1024*1024);
    }

    static Result split(Row header, List<Row> data, List<Integer> declared, int limit, int maxChunks,
                        ToIntFunction<String> measure, Runnable checkpoint, int maxBytes) {
        if (!data.isEmpty() && data.getFirst().number() <= header.number()) throw new IllegalArgumentException("TABLE_SHAPE");
        var plan = BusinessKeyPlan.select(header,data,declared,checkpoint);
        return split(header,data,plan,plan.mode() == BusinessKeyPlan.Mode.INFERRED,limit,maxChunks,measure,checkpoint,maxBytes);
    }

    /** 只接受同一次服务端判定，不能在装箱时重新推断或缩短键。 */
    public static Result split(TablePolicy.Decision decision,int limit,int maxChunks,
                               ToIntFunction<String> measure,Runnable checkpoint,int maxBytes) {
        var region = decision.region();
        return split(region.header(),region.data(),decision.plan(),decision.allowLocator(),
                limit,maxChunks,measure,checkpoint,maxBytes);
    }

    private static Result split(Row header,List<Row> data,BusinessKeyPlan plan,boolean allowLocator,
                                int limit,int maxChunks,ToIntFunction<String> measure,Runnable checkpoint,int maxBytes) {
        if (plan.mode() == BusinessKeyPlan.Mode.REVIEW) throw new IllegalStateException(plan.reason());
        try {
            return render(header,data,plan,limit,maxChunks,measure,checkpoint,maxBytes);
        } catch (PrefixTooLong failure) {
            if (!allowLocator || plan.columns().isEmpty()) throw failure;
            return render(header,data,new BusinessKeyPlan(BusinessKeyPlan.Mode.LOCATOR,List.of(),
                    "TABLE_KEY_OVER_BUDGET"),limit,maxChunks,measure,checkpoint,maxBytes);
        }
    }

    private static Result render(Row header, List<Row> data, BusinessKeyPlan plan, int limit, int maxChunks,
                                 ToIntFunction<String> measure, Runnable checkpoint, int maxBytes) {
        var out = new ArrayList<Fragment>();
        var keys = plan.columns();
        long remaining = maxBytes;
        int previous = 0;
        for (Row row : data) {
            checkpoint.run();
            if (row.number() <= previous || row.cells().size() > header.cells().size()
                    || !keys.isEmpty() && row.cells().size() != header.cells().size())
                throw new IllegalArgumentException("TABLE_SHAPE");
            previous = row.number();
            // 缺列不补值。零单元行只保留物理位置，不生成空引用。
            if (row.cells().isEmpty()) continue;
            String context = keys.isEmpty() ? "row=" + row.number() + "\n"
                    : csv(keys.stream().map(header.cells()::get).toList()) + "\n"
                    + csv(keys.stream().map(row.cells()::get).toList()) + "\n";
            if (keys.size() == row.cells().size()) {
                if (measure.applyAsInt(context) > limit) throw new PrefixTooLong();
                remaining = append(remaining,out,new Fragment(row.number(),0,0,0,context),maxChunks);
                continue;
            }
            for (int i = 0; i < row.cells().size(); i++) {
                if (keys.contains(i)) continue;
                String prefix = context + "col=" + (i+1) + "," + csv(List.of(header.cells().get(i))) + "\n";
                String value = row.cells().get(i);
                if (measure.applyAsInt(prefix) > limit) throw new PrefixTooLong();
                var matcher = SourceWindows.GRAPHEME.matcher(value);
                var cuts = new ArrayList<Integer>();
                cuts.add(0);
                while (matcher.find()) {
                    cuts.add(matcher.end());
                    if ((cuts.size() & 4095) == 0) checkpoint.run();
                }
                if (value.isEmpty()) remaining = append(remaining,out,new Fragment(row.number(),i+1,0,0,prefix),maxChunks);
                int start = 0;
                while (start < cuts.size()-1) {
                    checkpoint.run();
                    // 指数扩窗后只对已经通过实际渲染预算的候选切点提交。
                    int best = start, high = start+1;
                    while (fits(prefix,value,cuts.get(start),cuts.get(high),measure,limit)) {
                        best = high;
                        if (high == cuts.size()-1) break;
                        high = Math.min(cuts.size()-1,start+2*(high-start));
                    }
                    while (best+1 < high) {
                        int mid = (best+high) >>> 1;
                        if (fits(prefix,value,cuts.get(start),cuts.get(mid),measure,limit)) best = mid;
                        else high = mid;
                    }
                    if (best == start) throw new PrefixTooLong();
                    int from = cuts.get(start), to = cuts.get(best);
                    remaining = append(remaining,out,new Fragment(row.number(),i+1,from,to,
                            prefix + csv(List.of(value.substring(from,to)))),maxChunks);
                    start = best;
                }
            }
        }
        return new Result(plan,out);
    }

    private static boolean fits(String prefix,String value,int from,int to,ToIntFunction<String> measure,int limit) {
        return measure.applyAsInt(prefix + csv(List.of(value.substring(from,to)))) <= limit;
    }

    private static long append(long remaining,List<Fragment> out,Fragment fragment,int maxChunks) {
        remaining -= fragment.rendered().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (remaining < 0 || out.size() >= maxChunks) throw new DocumentParsingException(DocumentParsingError.STRUCTURE_LIMIT,null);
        out.add(fragment);
        return remaining;
    }

    private static final class PrefixTooLong extends IllegalStateException {
        PrefixTooLong() { super("TABLE_KEY_OVER_BUDGET"); }
    }
}
