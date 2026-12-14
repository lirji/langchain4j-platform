package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.security.WorkspaceLedger;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import static com.lrj.platform.conversation.memory.profile.WorkspaceController.*;

/** 按租户查询运营记录。普通成员仅能看自己的日配额，管理员写入带乐观并发检查。 */
@RestController
@RequestMapping("/chat/workspace")
@ConditionalOnProperty(name="app.workspace.ledger",havingValue="true")
public class OperationsController {
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private static final DefaultRedisScript<Long> UPDATE = new DefaultRedisScript<>("""
        if tonumber(redis.call('hget',KEYS[1],ARGV[1]) or '0')~=tonumber(ARGV[2]) then return 0 end
        redis.call('hset',KEYS[1],ARGV[1],ARGV[3])
        return 1
        """,Long.class);

    public OperationsController(StringRedisTemplate redis,ObjectMapper json) {
        this.redis=redis;
        this.json=json;
    }

    @ModelAttribute public void noCache(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
    }

    /** 限制单页大小；丢弃超过保留期的事件，禁止按用户指定租户读取。 */
    @GetMapping("/events")
    public List<WorkspaceLedger.Event> events(@RequestParam(defaultValue="0") int offset) {
        if(!actor().hasScope("role-admin"))require("usage.read");
        check(offset>=0&&offset<WorkspaceLedger.CAPACITY);
        long cutoff=Instant.now().minus(Duration.ofDays(30)).toEpochMilli();
        return redis.opsForList().range(WorkspaceLedger.prefix(actor().tenantId())+"events",offset,offset+499L)
                .stream().map(line->json.readValue(line,WorkspaceLedger.Event.class))
                .filter(e->e.at()>=cutoff).toList();
    }

    public record Quota(String user,long tenantLimit,long tenantUsed,long userLimit,long userUsed,boolean admin) {}
    public record Change(String user,long expected,long limit) {}

    private static long number(Object n) { return n==null?0:Long.parseLong(n.toString()); }

    @GetMapping("/quota")
    public Quota quota(@RequestParam(defaultValue="") String user) {
        var a=actor();
        boolean admin=a.hasScope("role-admin");
        String target=user.isBlank()?a.userId():user.trim();
        if(!target.equals(a.userId()))require("role-admin");
        var keys=WorkspaceLedger.keys(a.tenantId(),target);
        var limits=redis.opsForHash().multiGet(keys.getFirst(),List.of("tenant","user:"+target));
        long tenantUsed=admin||a.hasScope("usage.read")?number(redis.opsForValue().get(keys.get(1))):-1;
        return new Quota(target,number(limits.get(0)),tenantUsed,number(limits.get(1)),
                number(redis.opsForValue().get(keys.get(2))),admin);
    }

    @PutMapping("/quota")
    public Quota update(@RequestBody Change change) {
        require("role-admin");
        check(change.limit()>=0&&change.limit()<=100000000 && change.user()!=null && change.user().length()<=128);
        String user=change.user().trim();
        String field=user.isEmpty()?"tenant":"user:"+user;
        Long updated=redis.execute(UPDATE,List.of(WorkspaceLedger.prefix(actor().tenantId())+"quota"),
                field,Long.toString(change.expected()),Long.toString(change.limit()));
        if(!Long.valueOf(1).equals(updated))throw new ResponseStatusException(HttpStatus.CONFLICT);
        return quota(user);
    }
}
