package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.migrations.SchemaMigrationRunner;
import com.lrj.platform.migrations.SchemaName;
import com.lrj.platform.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 使用真实迁移和数据库验证发布、撤销、并发版本和租户边界。 */
class WorkspaceControllerTest {
    @AfterEach void clear() { TenantContext.clear(); }

    @Test void releasesNeverExposeDrafts() {
        var id = UUID.randomUUID();
        var env = System.getenv();
        var url = env.getOrDefault("PROFILE_TEST_DB_URL", "jdbc:h2:mem:"+id+";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var ds = new DriverManagerDataSource(url,env.getOrDefault("PROFILE_TEST_DB_USER","sa"),env.getOrDefault("PROFILE_TEST_DB_PASSWORD",""));
        SchemaMigrationRunner.migrate(new DriverManagerDataSource(url,env.getOrDefault("PROFILE_TEST_MIGRATION_DB_USER","sa"),
                env.getOrDefault("PROFILE_TEST_MIGRATION_DB_PASSWORD","")),SchemaName.CONVERSATION);
        var c = new WorkspaceController(ds,new ObjectMapper());
        var config = new WorkspaceController.Config(List.of("d"),null,null,null,null,null,null,null);
        var first = new WorkspaceController.Save(0,"library","公开版本",config,"TEAM");
        var writer = new TenantContext.Tenant("a","alice",Set.of("ingest"));
        var reader = new TenantContext.Tenant("a","bob",Set.of("agent"));
        TenantContext.set(reader);
        assertThrows(ResponseStatusException.class,()->c.save(id,first));
        TenantContext.set(writer);
        var placement = new WorkspaceController.Placement("财务/对账", "待复核");
        var organized = new WorkspaceController.Config(List.of("d"), null, null, null, null, null, null,
                null, null, java.util.Map.of("d", placement));
        assertThat(c.save(id, new WorkspaceController.Save(0, "library", "公开版本", organized, "TEAM"))
                .config().locations().get("d")).isEqualTo(placement);
        assertThat(assertThrows(ResponseStatusException.class,()->c.save(id,first)).getStatusCode().value()).isEqualTo(409);
        c.save(id,new WorkspaceController.Save(1,"library","私有草稿",config,"DRAFT"));
        assertThat(c.list("library",0).getFirst().revision()).isEqualTo(2);
        assertThat(c.list("library",0,"公开",true)).extracting(WorkspaceController.View::revision).containsExactly(1L);
        assertThat(c.list("library",0,"草稿",true)).isEmpty();
        assertThat(c.list("library",50,"",true)).isEmpty();
        assertThat(c.list("library",0,"",false,1,"DRAFT","title")).hasSize(1);
        assertThat(c.list("library",0,"",true,1,"DRAFT","oldest")).isEmpty();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> c.list("library",0,"",true,102,"","title"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        TenantContext.set(reader);
        assertThat(c.live(id).revision()).isEqualTo(1);
        assertThat(c.list("library",0).getFirst().revision()).isEqualTo(1);
        assertThat(c.history(id,99)).isEmpty();
        TenantContext.set(new TenantContext.Tenant("b","alice",Set.of("ingest")));
        assertThat(c.list("library",0)).isEmpty();
        TenantContext.set(writer);
        TenantContext.set(new TenantContext.Tenant("a","alice",Set.of("agent","role-admin","ingest")));
        var route = UUID.randomUUID();
        var agent = UUID.randomUUID();
        var app = UUID.randomUUID();
        c.save(route,new WorkspaceController.Save(0,"route","模型",new WorkspaceController.Config(
                null,null,"primary",null,null,null,30,"test"),"TEAM"));
        c.save(agent,new WorkspaceController.Save(0,"agent","测试",new WorkspaceController.Config(
                null,"test",route.toString(),id.toString(),"none",null,null,null),"TEAM"));
        var saved = c.save(app,new WorkspaceController.Save(0,"app","应用",new WorkspaceController.Config(
                null,null,agent.toString(),null,null,null,null,null),"TEAM"));
        assertThat(saved.config().pins()).hasSize(3).containsEntry(id.toString(),1L);
        c.save(app,new WorkspaceController.Save(1,"app","新草稿",saved.config(),"DRAFT"));
        var release = new WorkspaceController.Release(2,"TEAM",saved.config().pins());
        var stale = new WorkspaceController.Release(2,"TEAM",java.util.Map.of(id.toString(),2L));
        assertThat(assertThrows(ResponseStatusException.class, () -> c.release(app,stale))
                .getStatusCode().value()).isEqualTo(409);
        TenantContext.set(new TenantContext.Tenant("other","alice",Set.of("agent","role-admin")));
        assertThrows(ResponseStatusException.class, () -> c.release(app,release));
        TenantContext.set(new TenantContext.Tenant("a","alice",Set.of("agent","role-admin","ingest")));
        assertThat(c.release(app,release).revision()).isEqualTo(3);
        assertThrows(ResponseStatusException.class, () -> c.release(app,release));
        assertThat(c.history(app,Long.MAX_VALUE)).hasSize(3);
        assertThat(c.references(id)).extracting(WorkspaceController.View::kind).containsExactlyInAnyOrder("app","agent");
        TenantContext.set(reader);
        assertThrows(ResponseStatusException.class,()->c.references(id));
        TenantContext.set(writer);
        c.save(id,new WorkspaceController.Save(2,"library","撤回",config,"OFF"));
        TenantContext.set(reader);
        assertThrows(ResponseStatusException.class,()->c.live(id));
        assertThat(c.list("library",0)).isEmpty();
    }
}
