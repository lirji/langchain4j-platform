package com.lrj.platform.knowledge.lifecycle;

import dev.langchain4j.data.document.Metadata;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;
import static com.lrj.platform.knowledge.lifecycle.ParsedDocument.*;
import static org.junit.jupiter.api.Assertions.*;

/** 从历史探针移植固定种子，逐个比较原始输入，保留可定位的失败样本序号。 */
class ChunkingV9BaselineTest {
    @Test void codeRoundTrip() {
        var splitter = new StructuredDocumentSplitter(300, 20000, null, null);
        var rng = new Random(8537);
        String[] atoms = {"中", "😄", "e\u0301", "。", "\r\n", "\n", " ", "\t", "Q"};
        for (int i = 0; i < 4000; i++) {
            var sb = new StringBuilder("f");
            for (int j = 0; j < i % 780; j++) sb.append(atoms[rng.nextInt(atoms.length)]);
            if (i % 3 == 0) sb.append(" ".repeat(i % 409));
            var block = new Block(CODE, sb.toString(), Location.none(), List.of(), List.of());
            var parts = splitter.split(new ParsedDocument(1, "md", List.of(block), List.of()), new Metadata());
            assertEquals(sb.toString(), parts.stream().map(SourceProvenance::restoreCode)
                    .collect(Collectors.joining()), "seed=8537 sample=" + i);
            for (var part : parts) {
                String text = part.text();
                assertFalse(text.isBlank());
                assertTrue(text.length() <= 300);
                assertFalse(Character.isLowSurrogate(text.charAt(0)));
                assertFalse(Character.isHighSurrogate(text.charAt(text.length() - 1)));
            }
        }
    }
}
