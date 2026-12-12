package com.lrj.platform.eval;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 仅装配 Boot 4 的 Jackson 3，证明评测文件读写不依赖旧版 mapper 或错误回退。 */
class EvalJsonCompatibilityTest {

    @Test
    void malformedExternalFilesNeverFallBackToBundledData(@TempDir Path dir) throws Exception {
        var properties = new EvalProperties();
        properties.setBaselineDirectory(dir.toString());
        properties.setSnapshotDirectory(dir.toString());
        Files.writeString(dir.resolve("platform-smoke.json"), "{");
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
                .withBean(EvalProperties.class, () -> properties)
                .withUserConfiguration(EvalSuiteLoader.class, EvalSnapshotLoader.class, EvalReportWriter.class,
                        AgentScopeShadowReportReader.class)
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(EvalReportWriter.class);
                    assertThatThrownBy(() -> ctx.getBean(EvalSuiteLoader.class).load("platform-smoke"))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessage("failed to load eval suite: platform-smoke");
                    assertThatThrownBy(() -> ctx.getBean(EvalSnapshotLoader.class).load("platform-smoke"))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessage("failed to load oracle snapshot: platform-smoke");
                    var invalid = new ByteArrayInputStream("{".getBytes(StandardCharsets.UTF_8));
                    assertThatThrownBy(() -> ctx.getBean(AgentScopeShadowReportReader.class).read(invalid))
                            .isInstanceOf(IllegalArgumentException.class).hasMessage("invalid AgentScope shadow report JSON");
                });
    }
}
