package com.lrj.platform.conversation.memory.profile;

import org.springframework.context.annotation.Conditional;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import static com.lrj.platform.conversation.memory.profile.WorkspaceController.*;

/** 应用密钥是平台登录之外的第二重限制，不代替用户、租户和底层能力鉴权。 */
@RestController
@RequestMapping("/chat/workspace")
@Conditional(ProfileJdbcConfig.JdbcEnabled.class)
public class ApplicationController {
    private final WorkspaceController assets;
    private final StudioRuntime studio;
    private final StringRedisTemplate redis;
    private final SecureRandom random=new SecureRandom();

    public ApplicationController(WorkspaceController assets,StudioRuntime studio,StringRedisTemplate redis) {
        this.assets=assets;
        this.studio=studio;
        this.redis=redis;
    }

    @ModelAttribute public void noCache(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
    }

    private static String key(UUID id) { return "workspace:key:"+tenant()+":"+id; }

    private View application(UUID id) {
        require("agent");
        var app=assets.live(id);
        check("app".equals(app.kind()));
        return app;
    }

    /** 仅所有者可查询剩余时间，停用应用也应能核对并撤销残留密钥。 */
    @GetMapping("/keys/{id}")
    public Map<String,Long> keyStatus(@PathVariable UUID id) {
        requireOwner(id);
        return Map.of("seconds",redis.getExpire(key(id)));
    }

    private void requireOwner(UUID id) {
        require("agent");
        var history=assets.history(id,Long.MAX_VALUE);
        if(history.isEmpty()||!"app".equals(history.getFirst().kind())) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    public record Binding(String user) {}

    /** 定向密钥仍要求调用者能访问应用，不能通过发密钥扩大发布范围。 */
    @PutMapping("/keys/{id}/bound")
    public Map<String,String> bind(@PathVariable UUID id,@RequestBody Binding binding) {
        check(!blank(binding.user()) && binding.user().length()<=128);
        return issue(id,binding.user().trim());
    }

    /** 仅所有者可轮换。服务端只保存摘要，旧密钥立即失效。 */
    @PutMapping("/keys/{id}")
    public Map<String,String> rotate(@PathVariable UUID id) {
        return issue(id,null);
    }

    private Map<String,String> issue(UUID id,String user) {
        var app = application(id);
        if (!app.mine()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        check(user==null || "TEAM".equals(app.state()) || actor().userId().equals(user));
        byte[] bytes=new byte[32];
        random.nextBytes(bytes);
        String secret=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String digest = JdbcUserProfileStore.ownerKey(id.toString(),secret);
        if (user!=null) digest = "bound:"+JdbcUserProfileStore.ownerKey(digest,user);
        redis.opsForValue().set(key(id),digest,Duration.ofDays(90));
        return Map.of("secret",secret);
    }

    /** 即使停用也可撤销残留密钥。 */
    @DeleteMapping("/keys/{id}")
    public void revoke(@PathVariable UUID id) {
        requireOwner(id);
        redis.delete(key(id));
    }

    /** 应用只能调用其绑定的生效智能体，禁止由调用方指定模型或替换工具。 */
    @PostMapping("/invoke/{id}")
    public StudioRuntime.Answer invoke(@PathVariable UUID id,@RequestHeader("X-Application-Key") String secret,
                                       @RequestBody StudioRuntime.Input input) {
        var app=application(id);
        var hash=redis.opsForValue().get(key(id));
        String digest = JdbcUserProfileStore.ownerKey(id.toString(),secret);
        if (hash!=null && hash.startsWith("bound:")) {
            digest = "bound:"+JdbcUserProfileStore.ownerKey(digest,actor().userId());
        }
        if(hash==null||!MessageDigest.isEqual(hash.getBytes(StandardCharsets.UTF_8),digest.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        var agent=assets.live(UUID.fromString(app.config().model()));
        check("agent".equals(agent.kind()));
        // 旧应用保持兼容，重新发布后切换到固定版本校验。
        if (app.config().pins() == null) return studio.invoke(agent,input.question(),id.toString());
        return studio.invokePinned(agent,input.question(),id.toString(),app.config().pins());
    }
}
