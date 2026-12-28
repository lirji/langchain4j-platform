package com.lrj.platform.knowledge.generation;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 固化处理配置和模型空间。只接收调用方从受控配置提取的制品摘要，不读取环境或连接信息。 */
public record GenerationSpec(Map<String,String> splitting, String parserDigest, String rulesDigest,
                             String sinksDigest, Space space) {
    public GenerationSpec {
        splitting = java.util.Collections.unmodifiableMap(new TreeMap<>(Map.copyOf(splitting)));
        if (space == null || splitting.isEmpty()) throw new IllegalArgumentException("missing profile");
        for (String digest : List.of(parserDigest, rulesDigest, sinksDigest)) checkDigest(digest);
    }

    /** 查询指令和文档指令都改变向量空间，维度相同不能推断兼容。 */
    public record Space(String provider, String modelDigest, String tokenizerDigest, String preprocessingDigest,
                        String queryInstruction, String documentInstruction, int dimension,
                        boolean normalized, String distance) {
        public Space {
            checkDigest(modelDigest);
            checkDigest(tokenizerDigest);
            checkDigest(preprocessingDigest);
            if (provider.isBlank() || dimension <= 0 || distance.isBlank()
                    || queryInstruction == null || documentInstruction == null)
                throw new IllegalArgumentException("invalid embedding space");
        }

        /** 仅相同空间的查询才可以复用向量。 */
        public String id() {
            return hash(List.of("embedding/1", provider, modelDigest, tokenizerDigest, preprocessingDigest,
                    queryInstruction, documentInstruction, Integer.toString(dimension),
                    Boolean.toString(normalized), distance));
        }
    }

    /** 明确字段顺序，分隔符出现在正文中也不改变字段边界。 */
    public String fingerprint() {
        var fields = new java.util.ArrayList<>(List.of("knowledge-structured-v9", parserDigest,
                rulesDigest, sinksDigest, space.id()));
        new TreeMap<>(splitting).forEach((key,value) -> { fields.add(key); fields.add(value); });
        return hash(fields);
    }

    static void checkDigest(String digest) {
        if (digest == null || !digest.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("invalid digest");
    }

    static String hash(List<String> fields) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            for (String value : fields) {
                if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)) throw new IllegalArgumentException("bad UTF-16");
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                md.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                md.update(bytes);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
