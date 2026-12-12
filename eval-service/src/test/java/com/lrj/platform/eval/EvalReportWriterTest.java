package com.lrj.platform.eval;

import com.lrj.platform.protocol.eval.EvalCaseResult;
import com.lrj.platform.protocol.eval.EvalRunReply;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * EvalReportWriterTest：验证 {@link EvalReportWriter} 在配置了报告目录时把
 * {@link com.lrj.platform.protocol.eval.EvalRunReply} 写成含 runId 的 JSON 文件，目录为空时跳过写入。
 */
class EvalReportWriterTest {

    @TempDir
    Path tempDir;

    @Test
    void writesReportWhenDirectoryIsConfigured() throws Exception {
        EvalProperties properties = new EvalProperties();
        properties.setReportDirectory(tempDir.toString());
        ObjectMapper objectMapper = new ObjectMapper();
        EvalReportWriter writer = new EvalReportWriter(objectMapper, properties);
        EvalRunReply report = new EvalRunReply(
                1,
                1,
                1.0,
                List.of(new EvalCaseResult("case-1", true, 200, null, "ok", 3)),
                "run-1",
                "suite",
                "http://edge",
                Instant.parse("2026-07-06T00:00:00Z"),
                4,
                null,
                Instant.parse("2026-07-06T00:00:01Z"));

        var path = writer.write(report);

        assertThat(path).isPresent();
        String json = Files.readString(Path.of(path.get()));
        assertThat(objectMapper.readValue(json, EvalRunReply.class)).isEqualTo(report);
        // 报告仍须供按 ISO 时间读取的旧版工具消费。
        assertThat(objectMapper.readTree(json).path("startedAt").stringValue()).isEqualTo("2026-07-06T00:00:00Z");
    }

    @Test
    void skipsWriteWhenDirectoryIsBlank() {
        EvalReportWriter writer = new EvalReportWriter(new ObjectMapper(), new EvalProperties());

        var path = writer.write(new EvalRunReply(0, 0, 0.0, List.of(), Instant.now()));

        assertThat(path).isEmpty();
    }
}
