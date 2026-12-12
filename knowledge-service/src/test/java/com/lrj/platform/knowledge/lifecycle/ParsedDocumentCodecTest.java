package com.lrj.platform.knowledge.lifecycle;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.*;

/** 父进程只接受单个、符合约束的结构化解析结果。 */
class ParsedDocumentCodecTest {
    @Test
    void acceptsLegacyBytesAndRejectsTrailingUnknownOrDeepContent() throws Exception {
        var legacy = new com.fasterxml.jackson.databind.ObjectMapper();
        var document = ParsedDocument.plain("旧文档🙂");
        var limits = new DocumentParsingProperties();
        String json = legacy.writeValueAsString(document);
        assertThat(ParsedDocumentCodec.read(json.getBytes(StandardCharsets.UTF_8), limits)).isEqualTo(document);
        for (String broken : new String[]{json + " {}", "{\"unknown\":true," + json.substring(1),
                "{\"blocks\":" + "[".repeat(33) + "]".repeat(33) + "}"}) {
            assertThatThrownBy(() -> ParsedDocumentCodec.read(broken.getBytes(StandardCharsets.UTF_8), limits))
                    .isInstanceOfSatisfying(DocumentParsingException.class,
                            failure -> assertThat(failure.error()).isEqualTo(DocumentParsingError.PROCESS_FAILED));
        }
    }
}
