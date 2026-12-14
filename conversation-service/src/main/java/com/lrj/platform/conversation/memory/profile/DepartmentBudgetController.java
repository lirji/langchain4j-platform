package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.security.WorkspaceLedger;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.*;

import static com.lrj.platform.conversation.memory.profile.WorkspaceController.*;

/** 部门日请求预算。每个部门最多一笔在途变更，复核、写限额和审计共用租户槽。 */
@RestController
@RequestMapping("/chat/workspace/departments")
@ConditionalOnProperty(name="app.workspace.ledger",havingValue="true")
public class DepartmentBudgetController {
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public DepartmentBudgetController(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    public record Budget(String department, long used, long limit, boolean admin) {}
    public record Change(String department, Long expected, Long limit) {}
    public record Pending(String id, String department, String author, long expected, long limit, long expires) {}
    public record Review(Pending request, boolean mine) {}

    // 请求编号由服务端生成。比较完整待审快照，拒绝重复、过期和被替换的审批。
    private static final DefaultRedisScript<Long> CHANGE = new DefaultRedisScript<>("""
        local field,op,raw,now=ARGV[1],ARGV[2],ARGV[3],tonumber(ARGV[4])
        local item=cjson.decode(raw)
        local current=redis.call('hget',KEYS[2],field)
        if op=='REQUEST' then
          local entries=redis.call('hgetall',KEYS[2])
          for i=1,#entries,2 do
            if cjson.decode(entries[i+1]).expires<=now then redis.call('hdel',KEYS[2],entries[i]) end
          end
          if redis.call('hexists',KEYS[2],field)==1 or redis.call('hlen',KEYS[2])>=100 then return 0 end
          if tonumber(redis.call('hget',KEYS[1],field) or '0')~=item.expected then return 0 end
          redis.call('hset',KEYS[2],field,raw)
          redis.call('expire',KEYS[2],604800)
        else
          if current~=raw or item.expires<=now then return 0 end
          if op=='APPROVE' then
            if tonumber(redis.call('hget',KEYS[1],field) or '0')~=item.expected then return 0 end
            redis.call('hset',KEYS[1],field,item.limit)
          end
          redis.call('hdel',KEYS[2],field)
        end
        redis.call('lpush',KEYS[3],ARGV[5])
        redis.call('ltrim',KEYS[3],0,9999)
        redis.call('expire',KEYS[3],2592000)
        return 1
        """,Long.class);

    private String prefix() { return WorkspaceLedger.prefix(actor().tenantId()); }

    @ModelAttribute
    public void noCache(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
    }

    /** 成员仅查自己所属部门，管理员可按完整部门编号查询。 */
    @GetMapping
    public Budget budget(@RequestParam(defaultValue="") String department) {
        var a = actor();
        boolean admin = a.hasScope("role-admin");
        if (!department.isBlank()) require("role-admin");
        String target = department.isBlank() ? a.department() : department.trim();
        if (blank(target)) return new Budget("",0,0,admin);
        check(target.length()<=256);
        var keys = WorkspaceLedger.keys(a.tenantId(),a.userId(),target);
        Object limit = redis.opsForHash().get(keys.getFirst(),WorkspaceLedger.departmentField(target));
        String used = redis.opsForValue().get(keys.getLast());
        return new Budget(target,used==null?0:Long.parseLong(used),limit==null?0:Long.parseLong(limit.toString()),admin);
    }

    /** 仅返回当前租户尚未过期的申请。 */
    @GetMapping("/pending")
    public List<Review> pending() {
        require("role-admin");
        long now = System.currentTimeMillis();
        return redis.opsForHash().values(prefix()+"dept-pending").stream()
                .map(raw -> json.readValue(raw.toString(),Pending.class)).filter(v -> v.expires()>now)
                .sorted(Comparator.comparingLong(Pending::expires))
                .map(v -> new Review(v,v.author().equals(actor().userId()))).toList();
    }

    /** 提交申请时不改变网关生效上限。 */
    @PostMapping
    public Pending request(@RequestBody Change body) {
        require("role-admin");
        check(!blank(body.department()) && body.department().length()<=256 && body.expected()!=null
                && body.limit()!=null && body.limit()>=0 && body.limit()<=100000000 && !body.limit().equals(body.expected()));
        var item = new Pending(UUID.randomUUID().toString(),body.department().trim(),actor().userId(),
                body.expected(),body.limit(),System.currentTimeMillis()+Duration.ofDays(7).toMillis());
        apply(item,"REQUEST",json.writeValueAsString(item));
        return item;
    }

    /** 申请人只能撤回，其他管理员只能批准或驳回。 */
    @PostMapping("/{id}/{action}")
    public void decide(@PathVariable UUID id, @PathVariable String action) {
        require("role-admin");
        check(Set.of("APPROVE","REJECT","CANCEL").contains(action));
        for (var raw : redis.opsForHash().values(prefix()+"dept-pending")) {
            var item = json.readValue(raw.toString(),Pending.class);
            if (!id.toString().equals(item.id())) continue;
            if (item.author().equals(actor().userId()) != "CANCEL".equals(action))
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            apply(item,action,raw.toString());
            return;
        }
        throw new ResponseStatusException(HttpStatus.CONFLICT);
    }

    private void apply(Pending item, String action, String raw) {
        String prefix = prefix();
        String field = WorkspaceLedger.departmentField(item.department());
        long now = System.currentTimeMillis();
        var event = new WorkspaceLedger.Event(now,actor().userId(),"DEPT_"+action,
                "dept/"+JdbcUserProfileStore.ownerKey(actor().tenantId(),item.department()).substring(0,12)
                        +" "+item.expected()+" → "+item.limit(),200,0,null,null,null,null,item.id());
        Long result = redis.execute(CHANGE,List.of(prefix+"quota",prefix+"dept-pending",prefix+"events"),
                field,action,raw,Long.toString(now),json.writeValueAsString(event));
        if (!Long.valueOf(1).equals(result)) throw new ResponseStatusException(HttpStatus.CONFLICT);
    }
}
