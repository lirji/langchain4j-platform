package com.lrj.platform.knowledge;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证分区快照与并发修改的计数边界。 */
class DocumentMirrorTest {
    private final DocumentMirror mirror = new DocumentMirror();

    @Test
    void partitionsKeepOrderAndOldSnapshots() {
        var one = segment("a", "1");
        var two = segment("a", "2");
        var other = segment("b", "3");
        mirror.add(List.of(one, other, two));
        var snapshot = mirror.all("a");
        assertThatThrownBy(snapshot::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThat(mirror.removeWhere(one::equals)).isOne();
        mirror.add(List.of(one));
        assertThat(snapshot).containsExactly(one, two);
        assertThat(mirror.all("a")).containsExactly(two, one);
        assertThat(mirror.all("b")).containsExactly(other);
    }

    @Test
    void concurrentRemovalsCountOnlyTheirOwnDeletesAndKeepNewWrites() throws Exception {
        mirror.add(List.of(segment("a", "old")));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = IntStream.range(0, 100).mapToObj(i -> pool.submit(() -> {
                int count = mirror.removeWhere(s -> s.text().equals("old"));
                mirror.add(List.of(segment("a", String.valueOf(i))));
                return count;
            })).toList();
            int removed = 0;
            for (var task : tasks) removed += task.get();
            assertThat(removed).isOne();
            assertThat(mirror.all("a")).hasSize(100).doesNotHaveDuplicates();
        }
    }

    private TextSegment segment(String tenant, String text) {
        return TextSegment.from(text, new Metadata().put("tenantId", tenant));
    }
}
