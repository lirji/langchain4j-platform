package com.lrj.platform.protocol.knowledge;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** 仅在受信服务间传输的逐句证据。回执不得进入提示词、前端或历史消息。 */
public record SentenceEvidence(String receipt, List<Group> groups, boolean partial) {
    public SentenceEvidence {
        groups = List.copyOf(groups);
        if (groups.size() > 128 || (groups.isEmpty() ? receipt != null :
                receipt == null || !receipt.matches("[a-f0-9]{64}"))) throw invalid();
        var ids = new HashSet<String>();
        int entries = 0, chars = 0;
        for (var group : groups) {
            if (!ids.add(group.id())) throw invalid();
            for (var entry : group.entries()) {
                chars += entry.text().length() + (entries == 0 ? 0 : 1);
                if (++entries > 128 || chars > 16384) throw invalid();
            }
        }
    }

    /** 保留原件内位置，不携带对象地址和权限元数据。 */
    public record Range(int unit, int from, int to, Integer page, Integer paragraph, String sheet,
                        Integer table, Integer row, Integer column, Integer lineStart, Integer lineEnd) {
        public Range {
            if (unit < 0 || from < 0 || to <= from || sheet != null && sheet.length() > 256) throw invalid();
            for (Integer value : Arrays.asList(page, paragraph, table, row, column, lineStart, lineEnd))
                if (value != null && value < 1) throw invalid();
            if (lineStart != null && lineEnd != null && lineEnd < lineStart) throw invalid();
        }
    }

    public record Entry(String text, Range range) {
        public Entry {
            if (text.length() != range.to() - range.from() || text.length() > 8192) throw invalid();
        }
    }

    /** 同组所有条目均为必需项，不能裁剪例外或金额单位。 */
    public record Group(String id, String document, long version, List<Entry> entries) {
        public Group {
            entries = List.copyOf(entries);
            if (!id.matches("g[1-9][0-9]{0,2}") || document.isBlank() || document.length() > 256 ||
                    version < 1 || entries.isEmpty() || entries.size() > 64 ||
                    entries.stream().mapToInt(e -> e.text().length()+1).sum()-1 > 8192) throw invalid();
        }

        /** 分字段编码，防止客户端替换原文或坐标后沿用旧回执。 */
        public String digest() {
            try {
                var hash = MessageDigest.getInstance("SHA-256");
                add(hash, "sentence-group/1", id, document, version);
                for (var entry : entries) {
                    var r = entry.range;
                    add(hash, entry.text, r.unit, r.from, r.to, r.page, r.paragraph, r.sheet,
                            r.table, r.row, r.column, r.lineStart, r.lineEnd);
                }
                return HexFormat.of().formatHex(hash.digest());
            } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        }
    }

    private static void add(MessageDigest hash, Object... fields) {
        for (var field : fields) {
            if (field == null) {
                hash.update(ByteBuffer.allocate(4).putInt(-1).array());
                continue;
            }
            String value = field.toString();
            if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)) throw invalid();
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            hash.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
            hash.update(bytes);
        }
    }

    /** 复核请求只携带已选组的编号和摘要。 */
    public record Proof(String receipt, Map<String,String> groups) {
        public Proof {
            groups = Map.copyOf(groups);
            if (!receipt.matches("[a-f0-9]{64}") || groups.isEmpty() || groups.size() > 128) throw invalid();
            groups.forEach((id, digest) -> {
                if (!id.matches("g[1-9][0-9]{0,2}") || !digest.matches("[a-f0-9]{64}")) throw invalid();
            });
        }
        @Override public String toString() { return "Proof[groups=" + groups.size() + "]"; }
    }

    /** 只能针对实际装入提示的组生成复核请求。 */
    public Proof proof() {
        var required = new LinkedHashMap<String,String>();
        for (var group : groups) required.put(group.id(), group.digest());
        return new Proof(receipt, required);
    }

    @Override public String toString() { return "SentenceEvidence[groups=" + groups.size() + "]"; }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("EVIDENCE_INVALID"); }
}
