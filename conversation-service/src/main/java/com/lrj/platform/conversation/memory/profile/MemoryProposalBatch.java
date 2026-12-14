package com.lrj.platform.conversation.memory.profile;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** 自动提取的正文即用户连续原文。只持久化候选片段，避免复制整条用户消息。 */
public record MemoryProposalBatch(String chatId, Long generation, List<Fact> facts) {
    private static final Set<String> TYPES = Set.of("personal", "work", "technology", "communication",
            "goal", "event", "project", "habit");
    private static final Pattern SENSITIVE = Pattern.compile(
            "密码|口令|密钥|验证码|身份证|银行卡|token|password|secret|api[ _-]?key|bearer|sk-|[0-9]{8,}|@",
            Pattern.CASE_INSENSITIVE);

    /** 只接受固定类别及有界的模型自评，置信度不替代用户授权。 */
    public record Fact(String text, String type, Integer confidence) {
        private boolean valid() {
            return text != null && text.strip().length() >= 2 && text.length() <= 200
                    && !ProfileMemoryText.normalize(text).isBlank() && !SENSITIVE.matcher(text).find()
                    && type != null && TYPES.contains(type)
                    && confidence != null && confidence >= 0 && confidence <= 100;
        }
    }

    /** 整批校验通过后才能进入所有者事务。 */
    boolean valid() {
        return chatId != null && chatId.matches("[A-Za-z0-9_-]{1,96}") && generation != null && generation >= 0
                && facts != null && !facts.isEmpty() && facts.size() <= 5
                && facts.stream().allMatch(fact -> fact != null && fact.valid());
    }

    /** 长度定界的内容指纹限定会话、代次与完整输入。记录号仍由数据库分配。 */
    String prefix(String owner) {
        var input = new StringBuilder(owner).append(':').append(chatId).append(':').append(generation);
        for (var fact : facts) {
            input.append(':').append(fact.type()).append(':').append(fact.confidence())
                    .append(':').append(fact.text().length()).append(':').append(fact.text());
        }
        try {
            return "batch:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(input.toString().getBytes(StandardCharsets.UTF_8))) + ":";
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
