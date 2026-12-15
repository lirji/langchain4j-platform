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
        redis.call('lpush',KEYS[2],ARGV[4])
        redis.call('ltrim',KEYS[2],0,9999)
        redis.call('expire',KEYS[2],2592000)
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
    public List<WorkspaceLedger.Event> events(@RequestParam(defaultValue="0") int offset,
            @RequestParam(defaultValue="") String model, @RequestParam(defaultValue="false") boolean failures,
            @RequestParam(defaultValue="30") int days) {
        if(!actor().hasScope("role-admin"))require("usage.read");
        check(offset>=0&&offset<WorkspaceLedger.CAPACITY);
        check(days >= 1 && days <= 30 && model.length() <= 256);
        long cutoff=Instant.now().minus(Duration.ofDays(days)).toEpochMilli();
        // 告警下钻先匹配再分页，不能把首批没有命中误报成窗口内没有故障。
        if (failures || !model.isEmpty()) {
            return redis.opsForList().range(WorkspaceLedger.prefix(actor().tenantId())+"events",
                    0, WorkspaceLedger.CAPACITY-1L).stream()
                    .map(line -> json.readValue(line, WorkspaceLedger.Event.class))
                    .filter(e -> e.at() >= cutoff && "MODEL".equals(e.operation()))
                    .filter(e -> !failures || e.status() >= 400)
                    .filter(e -> model.isEmpty() || model.equals(e.model() == null || e.model().isBlank() ? "未标记" : e.model()))
                    .skip(offset).limit(500).toList();
        }
        return redis.opsForList().range(WorkspaceLedger.prefix(actor().tenantId())+"events",offset,offset+499L)
                .stream().map(line->json.readValue(line,WorkspaceLedger.Event.class))
                .filter(e->e.at()>=cutoff).toList();
    }

    /** 只查本租户保留的模型事件，按实际完成时间还原重试与降级顺序。 */
    @GetMapping("/traces/{id}")
    public List<WorkspaceLedger.Event> trace(@PathVariable UUID id) {
        if (!actor().hasScope("role-admin")) require("usage.read");
        long cutoff = Instant.now().minus(Duration.ofDays(30)).toEpochMilli();
        String trace = id.toString();
        return redis.opsForList().range(WorkspaceLedger.prefix(actor().tenantId())+"events",
                0,WorkspaceLedger.CAPACITY-1L).stream()
                .filter(line -> line.contains(trace))
                .map(line -> json.readValue(line,WorkspaceLedger.Event.class))
                .filter(event -> event.at()>=cutoff && "MODEL".equals(event.operation()) && trace.equals(event.trace()))
                .sorted(Comparator.comparingLong(WorkspaceLedger.Event::at)).toList();
    }

    public record Summary(String label, long calls, long failures, long tokens, long measured,
                          long priced, java.math.BigDecimal usd, long elapsed) {}

    /** 单次读取有界租户快照，避免分页期间新事件插入导致重复统计。 */
    @GetMapping("/summary")
    public List<Summary> summary(@RequestParam(defaultValue="date") String group,
                                 @RequestParam(defaultValue="30") int days) {
        if (!actor().hasScope("role-admin")) require("usage.read");
        check(Set.of("date","user","model","app","status","department").contains(group) && days >= 1 && days <= 30);
        long cutoff = Instant.now().minus(Duration.ofDays(days)).toEpochMilli();
        var lines = redis.opsForList().range(WorkspaceLedger.prefix(actor().tenantId())+"events",
                0, WorkspaceLedger.CAPACITY - 1L);
        var totals = new TreeMap<String,Summary>();
        for (String line : lines) {
            var event = json.readValue(line,WorkspaceLedger.Event.class);
            if (event.at() < cutoff || !"MODEL".equals(event.operation())) continue;
            String key = switch (group) {
                case "department" -> event.department();
                case "status" -> Integer.toString(event.status());
                case "model" -> event.model();
                case "app" -> event.app();
                case "user" -> event.user();
                default -> Instant.ofEpochMilli(event.at()).atZone(WorkspaceLedger.ZONE).toLocalDate().toString();
            };
            if (key == null || key.isBlank()) key = "未标记";
            var prev = totals.getOrDefault(key,new Summary(key,0,0,0,0,0,java.math.BigDecimal.ZERO,0));
            totals.put(key,new Summary(key,prev.calls()+1,prev.failures()+(event.status()>=400?1:0),
                    prev.tokens()+(event.tokens()==null?0:event.tokens()),prev.measured()+(event.tokens()==null?0:1),
                    prev.priced()+(event.usd()==null?0:1),
                    event.usd()==null?prev.usd():prev.usd().add(java.math.BigDecimal.valueOf(event.usd())),
                    prev.elapsed()+event.elapsed()));
        }
        return List.copyOf(totals.values());
    }

    public record AgentMetric(String agent, long runs, long succeeded, long retrievals, long matched, long tools) {}

    /** 每次智能体执行最多发起一次集合检索，失败重试和模型降级不重复累计执行次数。 */
    @GetMapping("/agent-metrics")
    public List<AgentMetric> agentMetrics(@RequestParam(defaultValue="7") int days) {
        if (!actor().hasScope("role-admin")) require("usage.read");
        check(days >= 1 && days <= 30);
        long cutoff = Instant.now().minus(Duration.ofDays(days)).toEpochMilli();
        var totals = new TreeMap<String,AgentMetric>();
        for (String line : redis.opsForList().range(WorkspaceLedger.prefix(actor().tenantId())+"agent-runs",
                0, WorkspaceLedger.CAPACITY - 1L)) {
            var run = json.readValue(line, UsageJournal.Run.class);
            if (run.at() < cutoff) continue;
            var previous = totals.getOrDefault(run.agent(), new AgentMetric(run.agent(),0,0,0,0,0));
            totals.put(run.agent(), new AgentMetric(run.agent(),previous.runs()+1,
                    previous.succeeded()+(run.success()?1:0),previous.retrievals()+(run.hits()!=null?1:0),
                    previous.matched()+(run.hits()!=null && run.hits()>0?1:0),previous.tools()+run.tools()));
        }
        return totals.values().stream().sorted(Comparator.comparingLong(AgentMetric::runs).reversed()).toList();
    }

    public record Audience(int active, int previous, int returning, int firstSeen, int calls,
                           int failures, long elapsed, boolean capped) {}

    /** 比较相邻等长窗口。首次出现只基于有限账本，不能推断用户注册日期。 */
    @GetMapping("/audience")
    public Audience audience(@RequestParam(defaultValue = "7") int days) {
        if (!actor().hasScope("role-admin")) require("usage.read");
        check(days >= 1 && days <= 15);
        var now = Instant.now();
        long start = now.minus(Duration.ofDays(days)).toEpochMilli();
        long baseline = now.minus(Duration.ofDays(days * 2L)).toEpochMilli();
        var lines = redis.opsForList().range(WorkspaceLedger.prefix(actor().tenantId()) + "events",
                0, WorkspaceLedger.CAPACITY - 1L);
        Set<String> current = new HashSet<>(), previous = new HashSet<>(), seen = new HashSet<>();
        int calls = 0, failures = 0;
        long elapsed = 0;
        for (String line : lines) {
            var event = json.readValue(line, WorkspaceLedger.Event.class);
            if (!"MODEL".equals(event.operation())) continue;
            if (event.at() >= start) {
                calls++;
                elapsed += event.elapsed();
                if (event.status() >= 400) failures++;
            }
            if (event.user() == null || event.user().isBlank()) continue;
            if (event.at() >= start) current.add(event.user());
            else {
                seen.add(event.user());
                if (event.at() >= baseline) previous.add(event.user());
            }
        }
        int prior = previous.size();
        previous.retainAll(current);
        int active = current.size();
        current.removeAll(seen);
        return new Audience(active, prior, previous.size(), current.size(), calls, failures, elapsed,
                lines.size() >= WorkspaceLedger.CAPACITY);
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
        // 同槽记录成功变更，目标用户只保留摘要，避免记录用户输入原文。
        String prefix = WorkspaceLedger.prefix(actor().tenantId());
        String target = user.isEmpty() ? "tenant" : "user/"+JdbcUserProfileStore.ownerKey(actor().tenantId(),user).substring(0,12);
        var audit = new WorkspaceLedger.Event(System.currentTimeMillis(),actor().userId(),"QUOTA",
                target+" "+change.expected()+" → "+change.limit(),200,0,null,null,null,null,null);
        Long updated=redis.execute(UPDATE,List.of(prefix+"quota",prefix+"events"),
                field,Long.toString(change.expected()),Long.toString(change.limit()),json.writeValueAsString(audit));
        if(!Long.valueOf(1).equals(updated))throw new ResponseStatusException(HttpStatus.CONFLICT);
        return quota(user);
    }
}
