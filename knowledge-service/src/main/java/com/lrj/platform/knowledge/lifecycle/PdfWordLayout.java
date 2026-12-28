package com.lrj.platform.knowledge.lifecycle;

import java.util.ArrayList;
import java.util.List;
import static com.lrj.platform.knowledge.lifecycle.SourceLedger.Box;

/** 混合页的词级布局视图。去重只改变布局，保留账本中的原生和 OCR 两条物理来源。 */
public record PdfWordLayout(List<Box> words,List<Match> matches,boolean requiresReview,boolean limited) {
    public record Match(Box nativeWord,Box recognized,boolean conflict) {}

    private static final int MAX_WORDS = 8192;
    private static final int MAX_COMPARISONS = 1_000_000;
    private static final double MIN_IOU = .8;

    public PdfWordLayout {
        words = List.copyOf(words);
        matches = List.copyOf(matches);
    }

    /** 仅在两侧都是唯一候选、重叠充分且逐字一致时省略 OCR 副本。 */
    static PdfWordLayout resolve(String text,List<Box> boxes) {
        if (boxes.size() > MAX_WORDS) return new PdfWordLayout(boxes,List.of(),true,true);
        var nativeWords = boxes.stream().filter(box -> box.ocr() == null).toList();
        var recognized = boxes.stream().filter(box -> box.ocr() != null).toList();
        if ((long)nativeWords.size()*recognized.size() > MAX_COMPARISONS)
            return new PdfWordLayout(boxes,List.of(),true,true);
        var words = new ArrayList<>(nativeWords);
        var matches = new ArrayList<Match>();
        int[] counts = new int[nativeWords.size()];
        int[] partners = new int[recognized.size()];
        boolean review = boxes.isEmpty();
        int cursor = 0;
        for (var word : boxes) {
            if (!text.substring(cursor,word.from()).isBlank()) review = true;
            cursor = word.to();
        }
        if (!text.substring(cursor).isBlank()) review = true;
        for (int i=0; i<recognized.size(); i++) {
            var a = recognized.get(i);
            review |= a.ocr().requiresReview();
            int partner = -1;
            for (int j=0; j<nativeWords.size(); j++) {
                var b = nativeWords.get(j);
                double width = Math.min(a.right(),b.right()) - Math.max(a.left(),b.left());
                double height = Math.min(a.bottom(),b.bottom()) - Math.max(a.top(),b.top());
                if (width <= 0 || height <= 0) continue;
                counts[j]++;
                double intersection = width*height;
                double union = area(a)+area(b)-intersection;
                if (partner != -1 || union <= 0 || intersection < MIN_IOU*union) {
                    partner = -2;
                    review = true;
                } else partner = j;
            }
            partners[i] = partner;
        }
        for (int i=0; i<recognized.size(); i++) {
            var a = recognized.get(i);
            int j = partners[i];
            if (j < 0 || counts[j] != 1) {
                review |= j >= 0;
                words.add(a);
                continue;
            }
            var b = nativeWords.get(j);
            boolean conflict = !text.substring(a.from(),a.to()).equals(text.substring(b.from(),b.to()));
            matches.add(new Match(b,a,conflict));
            if (conflict) {
                review = true;
                words.add(a);
            }
        }
        return new PdfWordLayout(words,matches,review,false);
    }

    private static double area(Box word) {
        return (word.right()-word.left())*(word.bottom()-word.top());
    }
}
