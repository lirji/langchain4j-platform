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
        var plan = BusinessKeyPlan.select(header,data,declared,checkpoint);
        if (plan.mode() == BusinessKeyPlan.Mode.REVIEW) throw new IllegalStateException(plan.reason());
        try {
            return render(header,data,plan,limit,maxChunks,measure,checkpoint);
        } catch (PrefixTooLong failure) {
            if (plan.mode() != BusinessKeyPlan.Mode.INFERRED) throw failure;
            return render(header,data,new BusinessKeyPlan(BusinessKeyPlan.Mode.LOCATOR,List.of(),
                    "TABLE_KEY_OVER_BUDGET"),limit,maxChunks,measure,checkpoint);
        }
    }

    private static Result render(Row header, List<Row> data, BusinessKeyPlan plan, int limit, int maxChunks,
                                 ToIntFunction<String> measure, Runnable checkpoint) {
        var out = new ArrayList<Fragment>();
        var keys = plan.columns();
        int previous = header.number();
        for (Row row : data) {
            checkpoint.run();
            if (row.number() <= previous || row.cells().size() != header.cells().size() || row.cells().isEmpty())
                throw new IllegalArgumentException("TABLE_SHAPE");
            previous = row.number();
            String context = keys.isEmpty() ? "row=" + row.number() + "\n"
                    : csv(keys.stream().map(header.cells()::get).toList()) + "\n"
                    + csv(keys.stream().map(row.cells()::get).toList()) + "\n";
            if (keys.size() == row.cells().size()) {
                if (measure.applyAsInt(context) > limit) throw new PrefixTooLong();
                append(out,new Fragment(row.number(),0,0,0,context),maxChunks);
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
                if (value.isEmpty()) append(out,new Fragment(row.number(),i+1,0,0,prefix),maxChunks);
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
                    append(out,new Fragment(row.number(),i+1,from,to,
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

    private static void append(List<Fragment> out,Fragment fragment,int maxChunks) {
        if (out.size() >= maxChunks) throw new DocumentParsingException(DocumentParsingError.STRUCTURE_LIMIT,null);
        out.add(fragment);
    }

    private static final class PrefixTooLong extends IllegalStateException {
        PrefixTooLong() { super("TABLE_KEY_OVER_BUDGET"); }
    }
}
