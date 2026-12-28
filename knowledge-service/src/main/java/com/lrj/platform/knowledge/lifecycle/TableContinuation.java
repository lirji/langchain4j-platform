package com.lrj.platform.knowledge.lifecycle;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** 限定同一原件的相邻页边界。表关联与行拼接分别作决定。 */
public final class TableContinuation {
    private TableContinuation() {}
    public enum Outcome { JOIN, REVIEW, SEPARATE }

    /** 列起点与最右边界均以本表宽度归一化。未知单位须由上游标为不可信。 */
    public record Edge(int page, String lane, String section, String table, String unit, String template,
                       List<String> headers, List<Double> edges, double margin,
                       boolean reliable, boolean terminal, boolean continuation, Integer number) {
        public Edge {
            headers = List.copyOf(headers);
            edges = List.copyOf(edges);
            if (page < 1 || !(margin >= 0 && margin <= 1) || edges.size() < 3 || edges.size() > 257
                    || edges.getFirst() != 0d || edges.getLast() != 1d || lane.isBlank()
                    || !headers.isEmpty() && headers.size()+1 != edges.size())
                throw new IllegalArgumentException("invalid boundary");
            for (int i = 1; i < edges.size(); i++)
                if (!(edges.get(i) > edges.get(i-1))) throw new IllegalArgumentException("invalid grid");
        }
    }

    public record Decision(int left, int right, int score, Outcome outcome) {}

    /** 拒绝被截断的候选集合，不能把次优消失当作唯一最佳。 */
    public static List<Decision> resolve(Edge first, List<Edge> tails, List<Edge> heads) {
        if (tails.size() > 32 || heads.size() > 32 || tails.size()*heads.size() > 64)
            throw new IllegalArgumentException("TABLE_SEARCH_LIMIT");
        var candidates = new ArrayList<Decision>();
        for (int i = 0; i < tails.size(); i++) {
            for (int j = 0; j < heads.size(); j++) {
                var tail = tails.get(i);
                var head = heads.get(j);
                int score = score(first == null ? tail : first,tail,head);
                var result = score < 60 ? Outcome.SEPARATE : score < 80 ? Outcome.REVIEW : Outcome.JOIN;
                candidates.add(new Decision(i,j,score,result));
            }
        }
        return candidates.stream().map(d -> {
            if (d.outcome == Outcome.JOIN && candidates.stream().anyMatch(other -> d != other
                    && (other.left == d.left || other.right == d.right) && d.score - other.score < 15))
                return new Decision(d.left,d.right,d.score,Outcome.REVIEW);
            return d;
        }).toList();
    }

    private static boolean compatible(Edge left,Edge right) {
        if (!left.reliable || !right.reliable || !left.lane.equals(right.lane)
                || !Objects.equals(left.section,right.section) || !Objects.equals(left.unit,right.unit)
                || left.table != null && right.table != null && !left.table.equals(right.table)
                || !left.headers.isEmpty() && !right.headers.isEmpty() && !left.headers.equals(right.headers)
                || left.edges.size() != right.edges.size()) return false;
        for (int i = 0; i < left.edges.size(); i++) {
            if (Math.abs(left.edges.get(i)-right.edges.get(i)) > 0.020000000001) return false;
        }
        return true;
    }

    private static int score(Edge first,Edge left,Edge right) {
        if (left.terminal || left.page+1 != right.page || left.margin > .15 || right.margin > .15
                || first.page > left.page || !compatible(first,left) || !compatible(left,right)
                || !compatible(first,right) || first.headers.isEmpty()
                || first.headers.stream().anyMatch(String::isBlank)) return 0;
        boolean continuous = left.number != null && left.number > 0 && right.number != null
                && (long)left.number+1 == right.number;
        if (right.headers.isEmpty() && !(first.table != null && !first.table.isBlank()
                && first.table.equals(right.table) && first.template != null && !first.template.isBlank()
                && first.template.equals(right.template) && right.continuation && continuous)) return 0;
        return 65 + (right.continuation ? 20 : 0) + (continuous ? 15 : 0);
    }

    /** 仅连接相同列的描述，数字、冲突身份及不明空首列均保持独立。 */
    public static boolean joinsDescription(Decision link, boolean unfinished, boolean sameColumn,
                                           boolean marker, boolean confirmedSameKey, boolean newIdentity,
                                           boolean numericOrConflict) {
        return link.outcome == Outcome.JOIN && unfinished && sameColumn && !newIdentity && !numericOrConflict
                && (marker || confirmedSameKey);
    }
}
