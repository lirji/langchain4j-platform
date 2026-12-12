package com.lrj.platform.knowledge.lifecycle;

import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import java.nio.file.Path;

/** 固定 schema 的子进程 JSON 协议，无多态类加载；外层执行器另限制结果字节及临时盘。 */
final class ParsedDocumentCodec {
    private static final ObjectMapper MAPPER = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder()
                            .maxNestingDepth(32).maxStringLength(16 * 1024 * 1024).build())
                    .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private ParsedDocumentCodec() { }
    static void write(Path target, ParsedDocument document) { MAPPER.writeValue(target.toFile(), document); }
    static ParsedDocument read(byte[] bytes, DocumentParsingProperties limits) {
        try { return MAPPER.readValue(bytes, ParsedDocument.class).validate(limits); }
        catch (DocumentParsingException failure) { throw failure; }
        catch (tools.jackson.core.JacksonException | IllegalArgumentException failure) {
            throw new DocumentParsingException(DocumentParsingError.PROCESS_FAILED, failure);
        }
    }
}
