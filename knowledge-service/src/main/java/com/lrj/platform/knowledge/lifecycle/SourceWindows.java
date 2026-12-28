package com.lrj.platform.knowledge.lifecycle;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentSplitter;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.TokenCountEstimator;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 在原始块上规划窗口，切点与重叠起点都限定在完整字素边界。 */
public final class SourceWindows implements DocumentSplitter {
    static final Pattern GRAPHEME = Pattern.compile("\\X");
    private final int limit, overlap, maximum;
    private final TokenCountEstimator estimator;

    private final Runnable checkpoint;

    /** 上限以本次工厂选定的字符或 Token 单位计算，检查点由同一份文档的工作预算提供。 */
    public SourceWindows(int limit, int overlap, int maximum, TokenCountEstimator estimator, Runnable checkpoint) {
        this.checkpoint = checkpoint;
        if (limit <= 0 || overlap < 0 || overlap >= limit || maximum <= 0)
            throw new IllegalArgumentException("invalid chunk window");
        this.limit = limit;
        this.overlap = overlap;
        this.maximum = maximum;
        this.estimator = estimator;
    }

    private int size(String text) {
        return estimator == null ? text.length() : estimator.estimateTokenCountInText(text);
    }

    private static DocumentParsingException invalid() {
        return new DocumentParsingException(DocumentParsingError.STRUCTURE_LIMIT, null);
    }

    /** 按行、句末、空格递归选择边界。使用半开区间定位，重复句不依赖全文搜索。 */
    @Override public List<TextSegment> split(Document doc) {
        String text = doc.text();
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(text)) throw invalid();
        var m = GRAPHEME.matcher(text);
        int[] cuts = new int[text.length() + 1];
        int count = 0;
        while (m.find()) {
            cuts[++count] = m.end();
            if ((count & 4095) == 0) checkpoint.run();
        }
        List<TextSegment> out = new ArrayList<>();
        int covered = 0, start = 0, lineOffset = 0;
        String base = doc.metadata().getString("source_line_start");
        int line = base == null ? 1 : Integer.parseInt(base);
        while (covered < count) {
            checkpoint.run();
            int end = fit(text, cuts, start, count, limit, false);
            if (end <= covered) {
                if (start < covered) { start = covered; continue; }
                throw invalid();
            }
            if (end < count) {
                int best = 0;
                int bound = Math.max(covered + 1, start + (end - start) / 2);
                for (int i = end; i >= bound; i--) {
                    char c = text.charAt(cuts[i]-1);
                    int rank = c == '\n' || c == '\r' ? 3 : "。！？；!?;.".indexOf(c) >= 0 ? 2 :
                            Character.isWhitespace(c) ? 1 : 0;
                    if (rank > best && size(text.substring(cuts[start],cuts[i])) <= limit) {
                        best = rank;
                        end = i;
                        if (rank == 3) break;
                    }
                }
            }
            // 空白尾片能随最后一个有效字素放入下一片时，回退切点以保留原始空白。
            if (overlap == 0 && end < count && end > start + 1 && text.length()-cuts[end] <= limit
                    && text.substring(cuts[end]).isBlank()) {
                int last = end - 1;
                while (last > start && text.substring(cuts[last],cuts[last+1]).isBlank()) last--;
                if (last > start && size(text.substring(cuts[last])) <= limit) end = last;
            }
            String part = text.substring(cuts[start],cuts[end]);
            if (!part.isBlank()) {
                if (out.size() >= maximum) throw invalid();
                var meta = doc.metadata().copy();
                meta.put("source_start", Integer.toString(cuts[start]));
                meta.put("source_end", Integer.toString(cuts[end]));
                if (base != null) {
                    while (lineOffset < cuts[start]) {
                        char c = text.charAt(lineOffset++);
                        if (c == '\n' || (c == '\r' && text.charAt(lineOffset) != '\n')) line++;
                    }
                    int last = line + (int) part.lines().count() - 1;
                    meta.put("source_line_start", Integer.toString(line));
                    meta.put("source_line_end", Integer.toString(last));
                    meta.put("source_location", "line_start=" + line + ";line_end=" + last);
                }
                out.add(TextSegment.from(part, meta));
            }
            covered = end;
            if (covered == count) break;
            start = overlap == 0 || part.isBlank() ? end :
                    fit(text, cuts, end, start + 1, overlap, true);
        }
        return out;
    }

    /** 先指数扩窗再二分，Token 估值只接受实际测过的候选，反向时计算重叠。 */
    private int fit(String text, int[] cuts, int origin, int stop, int budget, boolean reverse) {
        int distance = Math.abs(stop - origin);
        int low = 0, high = Math.min(distance, budget);
        while (low < high) {
            int next = reverse ? origin - high : origin + high;
            if (cost(text,cuts,origin,next) > budget) break;
            low = high;
            high = (int)Math.min(distance, 2L * high);
        }
        while (high - low > 1) {
            int mid = (low + high) >>> 1;
            if (cost(text,cuts,origin, reverse ? origin-mid : origin+mid) <= budget) low = mid;
            else high = mid;
        }
        return reverse ? origin-low : origin+low;
    }

    private int cost(String text, int[] cuts, int a, int b) {
        int from = cuts[Math.min(a,b)], to = cuts[Math.max(a,b)];
        return estimator == null ? to-from : size(text.substring(from,to));
    }
}
