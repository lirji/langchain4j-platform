package com.lrj.platform.knowledge;

import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentSplitter;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.TokenCountEstimator;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.CosineSimilarity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 语义切分（semantic / embedding-based chunking）：不靠标点/标题硬切，而是按<strong>主题连续性</strong>下刀。
 * 把文本切成句子、逐句 embed、算相邻句的 cosine 距离，在距离「断崖」（超过分位阈值）处断开——
 * 主题连续的句子留在同一 chunk，话题切换才切。
 *
 * <p>对照 {@code recursive}（按字符/token 硬切，常把一句话或一个主题腰斩）与 {@code markdown-header}
 * （依赖文档有标题结构）：语义切分适合<strong>无明显结构、长段落、主题在文中渐变</strong>的文本
 * （会议纪要 / 访谈 / 论文正文），让每个 chunk 是一个语义自洽的单元，召回时不会「半个主题」或
 * 「一块塞两个不相关话题」。
 *
 * <p>算法（Kamradt「5 levels」/ LlamaIndex SemanticSplitter 同款思路）：
 * <ol>
 *   <li>{@link #splitSentences} 切句（中英文句末标点，小数点不误切）</li>
 *   <li>每句与前后各 {@code bufferSize} 句拼成窗口再 embed（{@code bufferSize>0} 平滑单句噪声，
 *       让边界判断更稳）</li>
 *   <li>相邻窗口算 cosine 距离 {@code 1 - similarity}；阈值取所有距离的第 {@code breakpointPercentile}
 *       分位 —— 只有显著高于「常态」的间隙才算话题切换（默认 95 分位 → 约 5% 的间隙成为断点）</li>
 *   <li>距离 {@code > 阈值} 处断开，断点之间的句子合成一个 chunk</li>
 *   <li>超过 {@code maxSize} 的语义块用 {@code fallbackForLongChunk}（recursive）再切；
 *       不足 {@code minSize} 的碎块向前并块</li>
 * </ol>
 *
 * <p><strong>代价</strong>：入库时额外向量化句子窗口（切分阶段按预算分批），换来更贴主题的边界。
 * 大语料用云 embedding 时注意成本；本地 Ollama/vLLM 同样占用 CPU/GPU 与时间预算。
 *
 * <p><strong>韧性</strong>：embedding 调用失败时不让入库整体崩——降级用 {@code fallbackForLongChunk}
 * 把整篇按 recursive 切（log warn）。
 *
 * <p>size 阈值（{@code maxSize}/{@code minSize}）的计量单位由 {@code tokenEstimator} 决定
 * （null=字符，非 null=token），与 knowledge-service 后续 splitter factory 的 {@code unit} 对齐。
 */
public class SemanticChunkingSplitter implements DocumentSplitter {
    public static final String ACTUAL_STRATEGY = "chunking_actual_strategy";

    private static final Logger log = LoggerFactory.getLogger(SemanticChunkingSplitter.class);

    /** 句末标点：中文 。！？； + 英文 .!?; + 省略号 + 换行。 */
    private static final String ENDERS = "。！？；.!?;…\n";

    /** 常见非句末缩写；网址/版本等词内句点另由相邻字符判断，不扩大为自然语言识别器。 */
    private static final Set<String> ABBREVIATIONS = Set.of(
            "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "e.g", "i.e");
    private static final Pattern INITIALISM = Pattern.compile("(?:[a-z]\\.)+[a-z]");
    private static final String CLOSING_PUNCTUATION = "\"')]}»”’";

    private final EmbeddingModel embeddingModel;
    private final int bufferSize;
    private final double breakpointPercentile;
    private final int maxSize;
    private final int minSize;
    private final DocumentSplitter fallbackForLongChunk;
    private final TokenCountEstimator tokenEstimator;
    private final com.lrj.platform.knowledge.ingest.job.IngestionModelWork work;
    private final boolean interpolatePercentile;

    public SemanticChunkingSplitter(EmbeddingModel embeddingModel,
                                    int bufferSize,
                                    double breakpointPercentile,
                                    int maxSize,
                                    int minSize,
                                    DocumentSplitter fallbackForLongChunk,
                                    TokenCountEstimator tokenEstimator) {
        this(embeddingModel,bufferSize,breakpointPercentile,maxSize,minSize,fallbackForLongChunk,tokenEstimator,null,false);
    }

    /** 显式共享文档预算；线性分位是可选实验，缺省 nearest-rank 行为不变。 */
    public SemanticChunkingSplitter(EmbeddingModel embeddingModel,int bufferSize,double breakpointPercentile,
            int maxSize,int minSize,DocumentSplitter fallbackForLongChunk,TokenCountEstimator tokenEstimator,
            com.lrj.platform.knowledge.ingest.job.IngestionModelWork work,boolean interpolatePercentile) {
        if (embeddingModel == null) throw new IllegalArgumentException("embeddingModel is required");
        if (maxSize <= 0) throw new IllegalArgumentException("maxSize must be > 0");
        if (!Double.isFinite(breakpointPercentile) || breakpointPercentile <= 0 || breakpointPercentile > 100) {
            throw new IllegalArgumentException("breakpointPercentile must be in (0, 100]");
        }
        this.embeddingModel = embeddingModel;
        this.bufferSize = Math.max(0, bufferSize);
        this.breakpointPercentile = breakpointPercentile;
        this.maxSize = maxSize;
        this.minSize = Math.max(0, minSize);
        this.fallbackForLongChunk = fallbackForLongChunk;
        this.tokenEstimator = tokenEstimator;
        this.work=work;this.interpolatePercentile=interpolatePercentile;
    }

    @Override
    public List<TextSegment> split(Document document) {
        String text = document.text();
        Metadata baseMeta = document.metadata();
        if (text == null || text.isBlank()) {
            return List.of();
        }

        List<String> sentences = splitSentences(text);
        // 0/1 句无从算「相邻距离」，整篇 1 块（仍走 size 上限兜底）
        if (sentences.size() <= 1) {
            return actual(emit(List.of(text.strip()), baseMeta),"semantic");
        }

        List<String> groups;
        try {
            var documentWork=work==null?new com.lrj.platform.knowledge.ingest.job.IngestionModelWork(
                    new com.lrj.platform.knowledge.ingest.job.IngestionResourceProperties(),()->{}):work;
            double[] distances = adjacentDistances(sentences,documentWork);
            double threshold = interpolatePercentile ? linearPercentile(distances,breakpointPercentile) : percentile(distances, breakpointPercentile);
            groups = group(sentences, distances, threshold);
        } catch (com.lrj.platform.knowledge.ingest.job.IngestionResourceException
                 | com.lrj.platform.knowledge.ingest.job.IngestionJobConflictException stopped) {
            // 预算/失租是停止指令，不能伪装模型降级后继续最终 embedding。
            throw stopped;
        } catch (Exception e) {
            log.warn("Semantic embedding unavailable; falling back to recursive split");
            return actual(fallbackForLongChunk != null
                    ? fallbackForLongChunk.split(Document.from(text, baseMeta))
                    : emit(List.of(text.strip()), baseMeta),"recursive-fallback");
        }
        if (minSize > 0) {
            groups = mergeTiny(groups);
        }
        return actual(emit(groups, baseMeta),"semantic");
    }

    /** v9 以账本句界计算相似度，只传递断点。渲染使用原文，不拼回规范化句子。 */
    List<SourceSlice> located(String text, List<Integer> ends) {
        var sentences = new ArrayList<String>();
        var cuts = new ArrayList<Integer>();
        int start = 0;
        for (int end : ends) {
            String sentence = text.substring(start,end).strip();
            if (!sentence.isEmpty()) {
                sentences.add(sentence);
                cuts.add(end);
            }
            start = end;
        }
        if (sentences.size() < 2) return List.of(new SourceSlice(0,text.length()));
        double[] distances;
        try {
            distances = adjacentDistances(sentences,java.util.Objects.requireNonNull(work));
        } catch (com.lrj.platform.knowledge.ingest.job.IngestionResourceException
                 | com.lrj.platform.knowledge.ingest.job.IngestionJobConflictException stopped) {
            throw stopped;
        } catch (RuntimeException unavailable) {
            log.warn("Semantic windows unavailable, preserving source offsets with recursive splitting");
            return List.of();
        }
        double threshold = interpolatePercentile ? linearPercentile(distances,breakpointPercentile)
                : percentile(distances,breakpointPercentile);
        var groups = new ArrayList<SourceSlice>();
        start = 0;
        for (int i = 0; i < cuts.size(); i++) {
            if (i < distances.length && distances[i] <= threshold) continue;
            int end = i == cuts.size()-1 ? text.length() : cuts.get(i);
            if (minSize > 0 && !groups.isEmpty() && sizeOf(text.substring(start,end)) < minSize)
                start = groups.removeLast().from();
            groups.add(new SourceSlice(start,end));
            start = end;
        }
        if (groups.size() > 1 && minSize > 0 && sizeOf(text.substring(0,groups.getFirst().to())) < minSize) {
            groups.removeFirst();
            groups.set(0,new SourceSlice(0,groups.getFirst().to()));
        }
        return groups;
    }

    /** 把分好的语义块落成 segment：超长块 fallback 再切，metadata 注入连续 index。 */
    private List<TextSegment> emit(List<String> groups, Metadata baseMeta) {
        List<TextSegment> out = new ArrayList<>();
        int idx = 0;
        for (String group : groups) {
            if (group.isBlank()) continue;
            Metadata meta = baseMeta.copy();
            meta.put("index", String.valueOf(idx));
            if (sizeOf(group) <= maxSize || fallbackForLongChunk == null) {
                out.add(TextSegment.from(group, meta));
            } else {
                out.addAll(fallbackForLongChunk.split(Document.from(group, meta)));
            }
            idx++;
        }
        return ChunkIndexing.sequential(out);
    }

    /** 相邻窗口的 cosine 距离 {@code 1 - similarity}；窗口 = 句子 ± bufferSize 个邻居拼接。 */
    private double[] adjacentDistances(List<String> sentences,com.lrj.platform.knowledge.ingest.job.IngestionModelWork documentWork) {
        documentWork.preflightWindowCount(sentences.size());long tokens=0,bytes=0;
        List<TextSegment> windows = new ArrayList<>(sentences.size());
        for (int i = 0; i < sentences.size(); i++) {
            int from = Math.max(0, i - bufferSize);
            int to = (int)Math.min(sentences.size() - 1, (long)i + bufferSize);
            String window=String.join(" ", sentences.subList(from, to + 1));
            var size=documentWork.preflightWindow(embeddingModel,window,tokens,bytes);tokens=size.tokens();bytes=size.bytes();
            windows.add(TextSegment.from(window));
        }
        List<Embedding> embeddings = documentWork.embed(embeddingModel,windows,
                com.lrj.platform.knowledge.ingest.job.IngestionModelWork.Stage.SEMANTIC);
        double[] distances = new double[embeddings.size() - 1];
        for (int i = 0; i < distances.length; i++) {
            distances[i] = 1.0 - CosineSimilarity.between(embeddings.get(i), embeddings.get(i + 1));
            if(!Double.isFinite(distances[i])) throw new com.lrj.platform.knowledge.ingest.job.IngestionResourceException(
                    com.lrj.platform.knowledge.ingest.job.IngestionResourceError.MODEL_RESPONSE);
        }
        return distances;
    }

    /** 第 p 分位值（线性最近秩）；空数组返回 0（不切）。 */
    static double percentile(double[] values, double p) {
        if (values.length == 0) return 0.0;
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int rank = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        rank = Math.max(0, Math.min(sorted.length - 1, rank));
        return sorted[rank];
    }

    /** 线性分位避免少量距离在 p95 落到最大值；仅实验开关开启时使用，不承诺检索收益。 */
    static double linearPercentile(double[] values,double p) {
        if(values.length==0) return 0;
        double[] sorted=values.clone();Arrays.sort(sorted);
        double at=(sorted.length-1)*p/100.0;int lower=(int)Math.floor(at),upper=(int)Math.ceil(at);
        return sorted[lower]+(sorted[upper]-sorted[lower])*(at-lower);
    }
    private static List<TextSegment> actual(List<TextSegment> segments,String strategy) {
        return segments.stream().map(segment->{var metadata=segment.metadata().copy();metadata.put(ACTUAL_STRATEGY,strategy);
            return TextSegment.from(segment.text(),metadata);}).toList();
    }

    /** 距离 {@code > threshold} 的间隙即断点，断点之间的句子合成一块。 */
    private static List<String> group(List<String> sentences, double[] distances, double threshold) {
        List<String> groups = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < sentences.size(); i++) {
            if (cur.length() > 0) cur.append(' ');
            cur.append(sentences.get(i));
            boolean breakHere = i < distances.length && distances[i] > threshold;
            if (breakHere) {
                groups.add(cur.toString());
                cur.setLength(0);
            }
        }
        if (cur.length() > 0) groups.add(cur.toString());
        return groups;
    }

    /** 不足 minSize 的块向前并入上一块（首块不足则并入下一块）。 */
    private List<String> mergeTiny(List<String> groups) {
        List<String> merged = new ArrayList<>();
        for (String g : groups) {
            if (sizeOf(g) < minSize && !merged.isEmpty()) {
                merged.set(merged.size() - 1, merged.get(merged.size() - 1) + " " + g);
            } else {
                merged.add(g);
            }
        }
        // 首块仍不足且有后继 → 并进下一块
        if (merged.size() > 1 && sizeOf(merged.get(0)) < minSize) {
            String head = merged.remove(0);
            merged.set(0, head + " " + merged.get(0));
        }
        return merged;
    }

    private int sizeOf(String s) {
        return tokenEstimator == null ? s.length() : tokenEstimator.estimateTokenCountInText(s);
    }

    /** 切句：中英文句末标点处断（小数点夹在数字间不切），保留标点；连续空白/换行规整。 */
    static List<String> splitSentences(String text) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int n = text.length();
        for (int i = 0; i < n; i++) {
            char c = text.charAt(i);
            cur.append(c);
            if (ENDERS.indexOf(c) >= 0) {
                if (c == '.' && !isPeriodBoundary(text, i)) {
                    continue;
                }
                // 保留既有数字之间分号的行为；小数和版本号由词内句点检查保护。
                if (c == ';' && i > 0 && i < n - 1
                        && Character.isDigit(text.charAt(i - 1)) && Character.isDigit(text.charAt(i + 1))) {
                    continue;
                }
                // 引号/括号留在前一句，避免下一块以孤立的关闭符号开头。
                while (i + 1 < n && CLOSING_PUNCTUATION.indexOf(text.charAt(i + 1)) >= 0) {
                    cur.append(text.charAt(++i));
                }
                String s = cur.toString().strip();
                if (!s.isEmpty()) out.add(s);
                cur.setLength(0);
            }
        }
        String tail = cur.toString().strip();
        if (!tail.isEmpty()) out.add(tail);
        return out;
    }

    /** 句号只在词尾形成边界，避免拆开 URL、小数、版本、姓名首字母和常用缩写。 */
    private static boolean isPeriodBoundary(String text, int index) {
        int after = index + 1;
        while (after < text.length() && CLOSING_PUNCTUATION.indexOf(text.charAt(after)) >= 0) after++;
        if (after == text.length()) {
            return true;
        }
        char next = text.charAt(after);
        if (!Character.isWhitespace(next)) {
            return false;
        }
        int start = index;
        while (start > 0) {
            char previous = text.charAt(start - 1);
            if (!Character.isLetter(previous) && previous != '.') break;
            start--;
        }
        String token = text.substring(start, index).toLowerCase(Locale.ROOT);
        if (ABBREVIATIONS.contains(token)) return false;
        // J. Brown / U.S. policy 保持在一起；省略号的最终句点仍可以结束句子。
        return !(token.length() == 1 && Character.isUpperCase(text.charAt(start)))
                && !INITIALISM.matcher(token).matches();
    }
}
