package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.conversation.memory.profile.mapper.WorkspaceMapper;
import com.lrj.platform.conversation.memory.profile.mapper.WorkspaceMapper.Asset;
import com.lrj.platform.persistence.PlusMapperFactory;
import com.lrj.platform.security.TenantContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import javax.sql.DataSource;
import java.util.*;

/** 管理知识集合及工作台配置。共享不改变底层文档、模型或工具的访问授权。 */
@RestController
@RequestMapping("/chat/workspace")
@Conditional(ProfileJdbcConfig.JdbcEnabled.class)
public class WorkspaceController {
    private final WorkspaceMapper db;
    private final ObjectMapper json;
    static final Set<String> TYPES = Set.of("library","route","agent","prompt","app");
    static final Set<String> STATES = Set.of("DRAFT", "PERSONAL", "TEAM", "OFF");

    public WorkspaceController(DataSource profileDataSource, ObjectMapper json) {
        db = PlusMapperFactory.create(profileDataSource, WorkspaceMapper.class, 10);
        this.json = json;
    }

    /** 身份只取自服务端上下文，不使用请求内的归属信息。 */
    static TenantContext.Tenant actor() {
        var t = TenantContext.current();
        if (t.tenantId() == null || t.tenantId().isBlank() || t.userId() == null || t.userId().isBlank()
                || "anonymous".equals(t.tenantId())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return t;
    }

    static String tenant() { return JdbcUserProfileStore.ownerKey(actor().tenantId(), "workspace"); }
    static String owner() { return JdbcUserProfileStore.ownerKey(actor().tenantId(), actor().userId()); }
    static void require(String scope) {
        if (!actor().hasScope(scope)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    static void check(boolean valid) {
        if (!valid) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }

    /** 目录和标签只组织集合中的引用，不变更原文权限。 */
    public record Placement(String folder, String tags) {}
    public record Config(List<String> documents, String prompt, String model, String library, String tool,
                         String fallback, Integer rpm, String provider, Map<String,Long> pins, Map<String,Placement> locations) {
        public Config(List<String> documents, String prompt, String model, String library, String tool,
                      String fallback, Integer rpm, String provider, Map<String,Long> pins) {
            this(documents, prompt, model, library, tool, fallback, rpm, provider, pins, null);
        }
        public Config(List<String> documents, String prompt, String model, String library, String tool,
                      String fallback, Integer rpm, String provider) {
            this(documents, prompt, model, library, tool, fallback, rpm, provider, null);
        }
    }
    public record Save(long expected, String kind, String title, Config config, String state) {}
    public record View(String id, long revision, String kind, String title, Config config, String state,
                       long createdAt, boolean mine) {}

    View view(Asset row) {
        return new View(row.id(), row.revision(), row.kind(), row.title(), json.readValue(row.payload(), Config.class),
                row.state(), row.createdAt(), owner().equals(row.owner()));
    }

    /** 所有配置响应都禁止缓存。 */
    @ModelAttribute
    public void noCache(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    List<View> list(String kind, int offset) {
        return list(kind, offset, "", false);
    }

    List<View> list(String kind, int offset, String term, boolean live) {
        return list(kind, offset, term, live, 50, "", "updated");
    }

    /** 依赖选择只列出生效版本，标题搜索在分页前执行。 */
    @GetMapping("/assets")
    public List<View> list(@RequestParam String kind, @RequestParam(defaultValue="0") int offset,
                           @RequestParam(defaultValue="") String term, @RequestParam(defaultValue="false") boolean live,
                           @RequestParam(defaultValue="50") int limit, @RequestParam(defaultValue="") String state,
                           @RequestParam(defaultValue="updated") String sort) {
        check(limit >= 1 && limit <= 101 && Set.of("", "DRAFT", "PERSONAL", "TEAM", "OFF").contains(state)
                && Set.of("updated", "title", "oldest").contains(sort));
        check(TYPES.contains(kind) && term.length() <= 120);
        return db.list(tenant(), owner(), kind, Math.max(0, offset), term.trim(), live, limit, state, sort).stream().map(this::view).toList();
    }

    /** 再按结构化字段匹配，避免提示词中出现的 UUID 误判。 */
    @GetMapping("/assets/{id}/references")
    public List<View> references(@PathVariable UUID id) {
        var own = history(id,Long.MAX_VALUE);
        if (own.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        String key = id.toString();
        return db.references(tenant(),owner(),key).stream().map(this::view).filter(v -> {
            var c = v.config();
            return key.equals(c.model()) || key.equals(c.library()) || (c.pins()!=null && c.pins().containsKey(key));
        }).toList();
    }

    @GetMapping("/assets/{id}/history")
    public List<View> history(@PathVariable UUID id, @RequestParam(defaultValue="9223372036854775807") long before) {
        return db.history(tenant(), id.toString(), owner(), before).stream().map(this::view).toList();
    }

    /** 生效版本供调用时再次解析，撤销后旧引用不可继续执行。 */
    @GetMapping("/assets/{id}")
    public View live(@PathVariable UUID id) {
        var row = db.latest(tenant(), id.toString(), true);
        if (row == null || "OFF".equals(row.state()) || (!"TEAM".equals(row.state()) && !owner().equals(row.owner()))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return view(row);
    }

    static boolean blank(String value) { return value==null || value.isBlank(); }

    private void validate(Save body) {
        check(body.kind()!=null && TYPES.contains(body.kind()) && body.state()!=null && STATES.contains(body.state()));
        check(body.title()!=null && !body.title().isBlank() && body.title().length()<=120 && body.config()!=null);
        var c = body.config();
        if ("library".equals(body.kind())) {
            require("ingest");
            if (c.locations() != null) {
                check(c.documents() != null && c.locations().size() <= 500
                        && c.documents().containsAll(c.locations().keySet()));
                for (var placement : c.locations().values()) {
                    check(placement != null && placement.folder() != null && placement.folder().length() <= 120
                            && placement.tags() != null && placement.tags().length() <= 120);
                }
            }
            check(c.documents()!=null && c.documents().size()<=500 && c.documents().stream()
                    .allMatch(s -> s!=null && s.matches("[a-zA-Z0-9._:-]{1,128}")));
        }
        if ("route".equals(body.kind())) {
            require("role-admin");
            check(!blank(c.provider()) && c.provider().length()<=80 && !blank(c.model())
                    && !c.model().equals(c.fallback()) && c.rpm()!=null && c.rpm()>0 && c.rpm()<=10000);
        }
        if ("app".equals(body.kind())) {
            require("agent");
            check(!blank(c.model()));
            if (!"OFF".equals(body.state())) dependency(c.model(),"agent",body.state());
        }
        if ("prompt".equals(body.kind())) {
            require("agent");
            check(!blank(c.prompt()) && c.prompt().length()<=8000 && !blank(c.model()));
            if (!"OFF".equals(body.state())) dependency(c.model(),"route",body.state());
            check(blank(c.library()) && "none".equals(c.tool()));
        }
        if ("agent".equals(body.kind())) {
            require("agent");
            check(!blank(c.prompt()) && c.prompt().length()<=8000 && !blank(c.model())
                    && c.tool()!=null && Set.of("none","clock","mcp").contains(c.tool()));
            if (!"OFF".equals(body.state())) {
                dependency(c.model(),"route",body.state());
                if (!blank(c.library())) dependency(c.library(),"library",body.state());
            }
        }
        check(json.writeValueAsString(c).length()<=70000);
    }

    private View dependency(String id,String kind,String state) {
        check(id.matches("[0-9a-f-]{36}"));
        var ref=live(UUID.fromString(id));
        check(kind.equals(ref.kind()) && (!"TEAM".equals(state)||"TEAM".equals(ref.state())));
        return ref;
    }

    /** 仅信任服务端查到的发布版本，客户端不可指定旧版本来绕过撤销。 */
    private Config snapshot(Save body) {
        var c = body.config();
        Map<String,Long> pins = null;
        if ("app".equals(body.kind()) && Set.of("TEAM","PERSONAL").contains(body.state())) {
            var agent = dependency(c.model(), "agent", body.state());
            var route = dependency(agent.config().model(), "route", body.state());
            pins = new LinkedHashMap<>();
            pins.put(agent.id(), agent.revision());
            pins.put(route.id(), route.revision());
            if (!blank(agent.config().library())) {
                var library = dependency(agent.config().library(), "library", body.state());
                pins.put(library.id(), library.revision());
            }
        }
        return new Config(c.documents(), c.prompt(), c.model(), c.library(), c.tool(), c.fallback(),
                c.rpm(), c.provider(), pins, "library".equals(body.kind()) ? c.locations() : null);
    }

    /** 联合发布只接收版本条件，正文从本人最新草稿读取。 */
    public record Release(long expected, String state, Map<String,Long> pins) {}

    /** 独立路径使旧服务明确拒绝此操作，不能静默忽略资源版本条件。 */
    @PutMapping("/assets/{id}/release")
    public View release(@PathVariable UUID id, @RequestBody Release body) {
        require("agent");
        check(body.expected()>0 && ("TEAM".equals(body.state()) || "PERSONAL".equals(body.state()))
                && body.pins()!=null && !body.pins().isEmpty());
        var draft = db.latest(tenant(), id.toString(), false);
        if (draft==null || !owner().equals(draft.owner()) || !"app".equals(draft.kind())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (draft.revision()!=body.expected() || !"DRAFT".equals(draft.state())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        return append(id,new Save(body.expected(),"app",draft.title(),view(draft).config(),body.state()),body.pins());
    }

    /** 旧版本恢复也追加新行，禁止覆盖已有历史。 */
    @PutMapping("/assets/{id}")
    public View save(@PathVariable UUID id, @RequestBody Save body) {
        return append(id,body,null);
    }

    private View append(UUID id, Save body, Map<String,Long> requiredPins) {
        validate(body);
        var old = db.latest(tenant(), id.toString(), false);
        if (old!=null && (!owner().equals(old.owner()) || !body.kind().equals(old.kind()))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (body.expected()!=(old==null ? 0 : old.revision())) throw new ResponseStatusException(HttpStatus.CONFLICT);
        var pinned = snapshot(body);
        if (requiredPins!=null && !requiredPins.equals(pinned.pins())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        var row = new Asset(id.toString(), body.expected()+1, owner(), body.kind(), body.title().trim(),
                json.writeValueAsString(pinned), body.state(), System.currentTimeMillis());
        try {
            db.append(tenant(), row);
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        return view(row);
    }
}
