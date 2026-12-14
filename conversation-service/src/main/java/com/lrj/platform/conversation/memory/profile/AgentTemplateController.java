package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.conversation.memory.profile.mapper.AgentVersionMapper;
import com.lrj.platform.conversation.memory.profile.mapper.AgentVersionMapper.Version;
import com.lrj.platform.persistence.PlusMapperFactory;
import com.lrj.platform.security.TenantContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import javax.sql.DataSource;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 个人工作台模板，发布仅选择本人使用的目标前缀，不授予工具执行权限。 */
@RestController
@RequestMapping("/chat/agent-templates")
@Conditional(ProfileJdbcConfig.JdbcEnabled.class)
public class AgentTemplateController {
    private static final Set<String> MODES = Set.of("agent.run", "agent.run.async", "agent.dag.plan-run", "agent.analyst.run");
    private final AgentVersionMapper db;

    public AgentTemplateController(DataSource profileDataSource) {
        db = PlusMapperFactory.create(profileDataSource, AgentVersionMapper.class, 10);
    }

    /** 模板可能包含用户输入的业务信息，禁止浏览器或代理复用响应。 */
    @ModelAttribute
    public void disableCache(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    private static String owner() {
        var actor = TenantContext.current();
        if (!actor.hasScope("agent") || TenantContext.ANONYMOUS.tenantId().equals(actor.tenantId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return JdbcUserProfileStore.ownerKey(actor.tenantId(), actor.userId());
    }

    /** 只列本人模板，每页至多二十条。 */
    @GetMapping
    public List<Version> list(@RequestParam(defaultValue = "0") int offset) {
        return db.latest(owner(), Math.max(0, offset));
    }

    /** 按版本号向前翻页，历史版本可以恢复成新草稿。 */
    @GetMapping("/{id}")
    public List<Version> history(@PathVariable UUID id, @RequestParam(defaultValue = "9223372036854775807") long before) {
        return db.history(owner(), id.toString(), before);
    }

    /** 读取最新发布版本，未发布时不返回草稿。 */
    @GetMapping("/{id}/published")
    public Version published(@PathVariable UUID id) {
        var version = db.published(owner(), id.toString());
        if (version == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return version;
    }

    public record Change(Long expected, String name, String capability, String prompt, boolean publish) {}

    /** 新建时用客户端生成的稳定 UUID 和版本零。重复提交不能覆盖已经发布的内容。 */
    @PutMapping("/{id}")
    public Version save(@PathVariable UUID id, @RequestBody Change command) {
        String key = owner();
        if (command.expected() == null || command.expected() < 0 || command.name() == null || command.name().isBlank()
                || command.name().length() > 80 || command.capability() == null || !MODES.contains(command.capability())
                || command.prompt() == null || command.prompt().isBlank() || command.prompt().length() > 8000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var latest = db.history(key, id.toString(), Long.MAX_VALUE);
        long revision = latest.isEmpty() ? 0 : latest.getFirst().revision();
        if (command.expected() != revision) throw new ResponseStatusException(HttpStatus.CONFLICT);
        var version = new Version(id.toString(), revision + 1, command.name().trim(), command.capability(),
                command.prompt().trim(), command.publish(), System.currentTimeMillis());
        try {
            db.append(key, version);
        } catch (DuplicateKeyException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        return version;
    }
}
