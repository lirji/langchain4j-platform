package com.lrj.platform.conversation.memory.profile;

import dev.langchain4j.mcp.client.McpClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Conditional;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.time.Duration;
import java.util.*;
import static com.lrj.platform.conversation.memory.profile.WorkspaceController.*;

/** 插件来自受信任的部署清单。租户只能启停已接入的工具，不能提交命令或连接地址。 */
@RestController
@RequestMapping("/chat/workspace")
@Conditional(ProfileJdbcConfig.JdbcEnabled.class)
public class ExtensionsController {
    private final StringRedisTemplate redis;
    private final ObjectProvider<McpClient> mcp;

    public ExtensionsController(StringRedisTemplate redis,ObjectProvider<McpClient> mcp) {
        this.redis=redis;
        this.mcp=mcp;
    }

    public record Plugin(String id,String name,String description,boolean available,boolean enabled) {}
    public record Switch(boolean enabled) {}

    @ModelAttribute public void noCache(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
    }

    static boolean enabled(StringRedisTemplate redis,String id) {
        var value=redis.opsForHash().get("studio:tools:"+tenant(),id);
        return value==null?"clock".equals(id):"on".equals(value);
    }

    @GetMapping("/plugins")
    public List<Plugin> plugins() {
        boolean available=mcp.getIfUnique()!=null;
        return List.of(new Plugin("clock","北京时间","将当前北京时间作为参考加入问题。",true,enabled(redis,"clock")),
                new Plugin("mcp","MCP 工具组","使用平台已配置的 MCP 服务。工具调用需要 chat 权限。",
                        available,available&&enabled(redis,"mcp")));
    }

    /** 停用立即影响下次调用，现有版本仍保留绑定供追溯。 */
    @PutMapping("/plugins/{id}")
    public List<Plugin> change(@PathVariable String id,@RequestBody Switch body) {
        require("role-admin");
        check(Set.of("clock","mcp").contains(id));
        if(body.enabled() && "mcp".equals(id) && mcp.getIfUnique()==null) throw new ResponseStatusException(HttpStatus.CONFLICT);
        redis.opsForHash().put("studio:tools:"+tenant(),id,body.enabled()?"on":"off");
        return plugins();
    }

    @GetMapping("/plugins/mcp/tools")
    public List<String> inspect() {
        require("role-admin");
        var client=mcp.getIfUnique();
        if(client==null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        client.checkHealth();
        return client.listTools().stream().map(t->t.name()).sorted().toList();
    }

    /** 已读标记只存事件摘要，按当前身份隔离，短期过期防止无限增长。 */
    @PostMapping("/read")
    public List<String> read(@RequestBody List<String> ids,@RequestParam(defaultValue="false") boolean mark) {
        check(ids.size()<=200 && ids.stream().allMatch(s->s!=null && !s.isBlank() && s.length()<=512));
        if(ids.isEmpty())return List.of();
        String key="studio:read:"+owner();
        long now=System.currentTimeMillis();
        var set=redis.opsForZSet();
        var hashes=ids.stream().map(id->JdbcUserProfileStore.ownerKey(owner(),id)).toList();
        if(mark) {
            for(String hash:hashes)set.add(key,hash,now);
            redis.expire(key,Duration.ofDays(31));
            set.removeRangeByScore(key,0,now-Duration.ofDays(30).toMillis());
            set.removeRange(key,0,-5001);
            return ids;
        }
        var scores=set.score(key,hashes.toArray());
        List<String> seen=new ArrayList<>();
        for(int i=0;i<ids.size();i++) if(scores.get(i)!=null && scores.get(i)>now-Duration.ofDays(30).toMillis())seen.add(ids.get(i));
        return seen;
    }
}
