package com.lrj.platform.knowledge.hybrid;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 默认分词器（零依赖）：字母/数字整词 + 中文 bigram。{@code app.rag.hybrid.tokenizer=hanlp} 时让位给
 * {@link HanLpKeywordTokenizer}（中文分词更准）。
 */
@Component
@ConditionalOnProperty(name = "app.rag.hybrid.tokenizer", havingValue = "simple", matchIfMissing = true)
public class SimpleKeywordTokenizer implements KeywordTokenizer {

    private static final Pattern TOKEN = Pattern.compile("[\\p{IsAlphabetic}\\p{IsDigit}]+|[\\p{IsHan}]+");
    private static final Pattern RUN = Pattern.compile("\\p{IsHan}+|\\P{IsHan}+");

    @Override
    public Set<String> tokenize(String text) {
        if (text == null || text.isBlank()) {
            return Set.of();
        }
        Set<String> tokens = new HashSet<>();
        Matcher matcher = TOKEN.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String token = matcher.group();
            // Alphabetic 同时包含汉字。保留原始整词，再按文字类型切分，避免“退款时限是7天”漏掉“退款”。
            if (token.length() > 1) {
                tokens.add(token);
            }
            Matcher runs = RUN.matcher(token);
            while (runs.find()) {
                String run = runs.group();
                if (Character.UnicodeScript.of(run.codePointAt(0)) == Character.UnicodeScript.HAN) {
                    addChineseTokens(tokens, run);
                } else if (run.length() > 1) {
                    tokens.add(run);
                }
            }
        }
        return tokens;
    }

    private static void addChineseTokens(Set<String> tokens, String token) {
        tokens.add(token);
        if (token.length() == 1) {
            return;
        }
        // 生僻汉字可能占两个 UTF-16 单元，二元组按 Unicode 码点移动。
        int next = token.offsetByCodePoints(0, 1);
        for (int i = 0; next < token.length(); ) {
            int end = token.offsetByCodePoints(next, 1);
            tokens.add(token.substring(i, end));
            i = next;
            next = end;
        }
    }
}
