package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.migrations.SchemaMigrationRunner;
import com.lrj.platform.migrations.SchemaName;
import com.lrj.platform.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;
import java.util.Set;
import java.util.List;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 以真实迁移和 Mapper 校验模板的身份边界、旧版本冲突及草稿隔离。 */
class AgentTemplateControllerTest {
    @AfterEach
    void clear() { TenantContext.clear(); }

    @Test
    void versionsArePrivateAndAppendOnly() throws Exception {
        UUID id = UUID.randomUUID();
        var env = System.getenv();
        String url = env.getOrDefault("PROFILE_TEST_DB_URL", "jdbc:h2:mem:" + id + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var source = new DriverManagerDataSource(url, env.getOrDefault("PROFILE_TEST_DB_USER", "sa"),
                env.getOrDefault("PROFILE_TEST_DB_PASSWORD", ""));
        SchemaMigrationRunner.migrate(new DriverManagerDataSource(url,
                env.getOrDefault("PROFILE_TEST_MIGRATION_DB_USER", "sa"),
                env.getOrDefault("PROFILE_TEST_MIGRATION_DB_PASSWORD", "")), SchemaName.CONVERSATION);
        var controller = new AgentTemplateController(source);
        assertThat(assertThrows(ResponseStatusException.class, () -> controller.list(0)).getStatusCode().value()).isEqualTo(403);
        TenantContext.set(new TenantContext.Tenant("one", "a", Set.of("agent")));
        var original = new AgentTemplateController.Change(0L, "分析", "agent.run", "检查", true);
        controller.save(id, original);
        assertThat(assertThrows(ResponseStatusException.class, () -> controller.save(id, original)).getStatusCode().value()).isEqualTo(409);
        controller.save(id, new AgentTemplateController.Change(1L, "分析", "agent.run", "新内容", false));
        assertThat(controller.published(id).prompt()).isEqualTo("检查");
        assertThat(controller.list(0).getFirst().prompt()).isEqualTo("新内容");
        assertThat(controller.history(id, 2)).hasSize(1);
        // 同一个基线并发保存，只有一次可以推进版本。
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var tasks = java.util.stream.IntStream.range(0, 2).mapToObj(index -> pool.submit(() -> {
                TenantContext.set(new TenantContext.Tenant("one", "a", Set.of("agent")));
                try {
                    controller.save(id, new AgentTemplateController.Change(2L, "分析", "agent.run", "草稿" + index, false));
                    return 200;
                } catch (ResponseStatusException e) {
                    return e.getStatusCode().value();
                } finally {
                    TenantContext.clear();
                }
            })).toList();
            assertThat(List.of(tasks.getFirst().get(), tasks.getLast().get())).containsExactlyInAnyOrder(200, 409);
        }
        TenantContext.set(new TenantContext.Tenant("two", "a", Set.of("agent")));
        assertThat(controller.list(0)).isEmpty();
        TenantContext.set(new TenantContext.Tenant("one", "b", Set.of("agent")));
        assertThat(controller.history(id, Long.MAX_VALUE)).isEmpty();
        assertThat(assertThrows(ResponseStatusException.class, () -> controller.published(id)).getStatusCode().value()).isEqualTo(404);
    }
}
