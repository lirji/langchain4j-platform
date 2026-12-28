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

    /** 工件摘要由受信部署清单提供，拒绝把可变别名、路径或密钥当作版本。 */
    public record Artifacts(String parser,String ocrEngine,String languages,String rules,String templates,
                            String enrichment,String sinks,Space space) {
        public Artifacts {
            for (String digest : List.of(parser,ocrEngine,languages,rules,templates,enrichment,sinks))
                checkDigest(digest);
            java.util.Objects.requireNonNull(space);
        }
    }

    /** 从实际切片及解析配置生成受控规格。客户端地址、临时目录和动态并发不参与。 */
    public static GenerationSpec from(com.lrj.platform.knowledge.DocumentSplitterFactory factory,
                                      com.lrj.platform.knowledge.lifecycle.DocumentParsingProperties parser,
                                      Artifacts artifacts) {
        var ocr = parser.getOcr();
        var configuration = new TreeMap<>(factory.processingConfiguration());
        configuration.put("visibility","visible-only-v1");
        configuration.put("evidence","source-v2/evidence-1");
        configuration.put("table.templates",artifacts.templates);
        configuration.put("enrichment",artifacts.enrichment);
        configuration.put("parse.pages",String.valueOf(parser.getMaxPages()));
        configuration.put("parse.chars",String.valueOf(parser.getMaxTextChars()));
        configuration.put("parse.units",String.valueOf(parser.getMaxStructureUnits()));
        configuration.put("parse.bytes",String.valueOf(parser.getMaxResultBytes()));
        configuration.put("ocr.enabled",String.valueOf(ocr.isEnabled()));
        if (ocr.isEnabled()) {
            configuration.put("ocr.engine",artifacts.ocrEngine);
            configuration.put("ocr.data",artifacts.languages);
            configuration.put("ocr.languages",ocr.getLanguages());
            configuration.put("ocr.dpi",String.valueOf(ocr.getDpi()));
            configuration.put("ocr.pages",String.valueOf(ocr.getMaxPages()));
            configuration.put("ocr.native",String.valueOf(ocr.getMinNativeChars()));
            configuration.put("ocr.coverage",String.valueOf(ocr.getImageCoverage()));
            configuration.put("ocr.confidence",String.valueOf(ocr.getMinConfidence()));
            configuration.put("ocr.pagePixels",String.valueOf(ocr.getMaxPagePixels()));
            configuration.put("ocr.totalPixels",String.valueOf(ocr.getMaxTotalPixels()));
            configuration.put("ocr.maxBytes",String.valueOf(ocr.getMaxOutputBytes()));
        }
        return new GenerationSpec(configuration,artifacts.parser,artifacts.rules,artifacts.sinks,artifacts.space);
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

    /** 使用与代次身份一致的带长度编码，避免字段拼接歧义。 */
    public static String hash(List<String> fields) {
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
