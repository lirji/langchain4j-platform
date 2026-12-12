package com.lrj.platform.audit;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.lrj.platform.security.TenantContext;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 在只有 Jackson 3 的自动配置中写日志，并用旧版采集器口径解析实际输出。 */
class AuditLoggerTest {

    @Test
    void retainsTenantTraceAndIsoTimeInOneJsonLine() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
                .withUserConfiguration(PlatformAuditAutoConfiguration.class)
                .run(context -> {
                    var logger = (Logger) LoggerFactory.getLogger("AUDIT");
                    var sink = new ListAppender<ILoggingEvent>();
                    sink.start();
                    logger.addAppender(sink);
                    try (var ignored = MDC.putCloseable("traceId", "trace-8")) {
                        TenantContext.set(new TenantContext.Tenant("tenant-8", "reader", Set.of("chat")));
                        context.getBean(AuditLogger.class).record(AuditEventType.AUTH_DENIED,
                                Map.of("reason", "first\nsecond", "observedAt", Instant.EPOCH));
                    } finally {
                        TenantContext.clear();
                        logger.detachAppender(sink);
                        sink.stop();
                    }
                    assertThat(sink.list).hasSize(1);
                    String line = sink.list.getFirst().getFormattedMessage();
                    assertThat(line).doesNotContain("\n", "\r");
                    var event = new com.fasterxml.jackson.databind.ObjectMapper().readTree(line);
                    assertThat(event.path("type").asText()).isEqualTo("auth.denied");
                    assertThat(event.path("tenantId").asText()).isEqualTo("tenant-8");
                    assertThat(event.path("userId").asText()).isEqualTo("reader");
                    assertThat(event.path("traceId").asText()).isEqualTo("trace-8");
                    assertThat(event.path("reason").asText()).isEqualTo("first\nsecond");
                    assertThat(event.path("observedAt").asText()).isEqualTo(Instant.EPOCH.toString());
                    Instant.parse(event.path("ts").asText());
                });
    }
}
