package com.lrj.platform.edge;

import com.lrj.platform.security.WorkspaceLedger;
import com.lrj.platform.security.TenantContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.gateway.filter.*;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import java.util.Set;

/** 仅记录通过认证的业务请求，路径只保存固定操作类别与规范资源 UUID，不保存查询参数、正文或凭据。 */
@Component
@ConditionalOnProperty(name="app.workspace.ledger",havingValue="true")
final class WorkspaceAuditFilter implements GlobalFilter, Ordered {
    private static final DefaultRedisScript<Long> ADMIT = new DefaultRedisScript<>("""
        local t=tonumber(redis.call('hget',KEYS[1],'tenant') or '0')
        local u=tonumber(redis.call('hget',KEYS[1],'user:'..ARGV[1]) or '0')
        local d=0
        if #KEYS==4 then d=tonumber(redis.call('hget',KEYS[1],ARGV[2]) or '0') end
        if (d>0 and tonumber(redis.call('get',KEYS[4]) or '0')>=d) or
           (t>0 and tonumber(redis.call('get',KEYS[2]) or '0')>=t) or
           (u>0 and tonumber(redis.call('get',KEYS[3]) or '0')>=u) then return 0 end
        for i=2,#KEYS do
          if redis.call('incr',KEYS[i])==1 then redis.call('expire',KEYS[i],172800) end
        end
        return 1
        """,Long.class);
    private final ReactiveStringRedisTemplate redis;
    private final ObjectMapper json;
    private static final Set<String> ROOTS=Set.of("chat","agent","analytics","vision","voice","extract");

    WorkspaceAuditFilter(ReactiveStringRedisTemplate redis,ObjectMapper json) {
        this.redis=redis;
        this.json=json;
    }

    @Override public int getOrder() { return -85; }

    static boolean metered(String method,String path) {
        if(!"POST".equals(method)) return false;
        String[] parts=path.split("/");
        if(parts.length<2||!ROOTS.contains(parts[1])) return false;
        if(!path.startsWith("/chat/workspace/")) return true;
        return path.matches("/chat/workspace/(probe|run|test|invoke|compare)(/.*)?");
    }

    @Override public Mono<Void> filter(ServerWebExchange exchange,GatewayFilterChain chain) {
        var actor=EdgeAuthenticatedTenant.get(exchange);
        String path=exchange.getRequest().getPath().value();
        if(actor==null||EdgeOpenPaths.isOpen(path)||path.equals("/chat/workspace/events"))return chain.filter(exchange);
        String method=exchange.getRequest().getMethod().name();
        var start=System.nanoTime();
        var keys = WorkspaceLedger.keys(actor.tenantId(),actor.userId(),actor.department());
        var args = keys.size()==4 ? List.of(actor.userId(),WorkspaceLedger.departmentField(actor.department()))
                : List.of(actor.userId());
        Mono<Long> admission=metered(method,path)
                ?redis.execute(ADMIT,keys,args)
                    .single().timeout(Duration.ofSeconds(1)).onErrorReturn(-1L)
                :Mono.just(1L);
        return admission.flatMap(code->{
            if(code!=1) {
                exchange.getResponse().setStatusCode(code==0?HttpStatus.TOO_MANY_REQUESTS:HttpStatus.SERVICE_UNAVAILABLE);
                return exchange.getResponse().setComplete();
            }
            return chain.filter(exchange);
        }).doFinally(signal->{
            var status=exchange.getResponse().getStatusCode();
            int code=signal==reactor.core.publisher.SignalType.CANCEL?499:status==null?500:status.value();
            write(exchange,actor,method,path,code,start);
        });
    }

    private void write(ServerWebExchange exchange,TenantContext.Tenant actor,String method,String path,int code,long start) {
        var route=exchange.getAttribute(org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        if(!(route instanceof org.springframework.cloud.gateway.route.Route target))return;
        var task=path.startsWith("/chat/workspace/")?path.split("/"):new String[0];
        String resource=task.length>3 && task[3].matches("assets|run|test|probe|invoke|quota|keys|plugins|compare|read")
                ? "workspace/"+task[3] : target.getId();
        // 仅记录规范资源标识，不采集请求正文、查询参数和密钥。
        if (task.length > 4 && resource.startsWith("workspace/") &&
                task[4].matches("(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
            resource += "/" + task[4];
        }
        var event=new WorkspaceLedger.Event(System.currentTimeMillis(),actor.userId(),method,resource,code,
                (System.nanoTime()-start)/1000000,null,null,null,null,exchange.getRequest().getId());
        // 完成信号包含取消和流结束；审计失败不能改变原请求，独立订阅有界超时。
        Mono.defer(()->redis.execute(WorkspaceLedger.APPEND,List.of(WorkspaceLedger.prefix(actor.tenantId())+"events"),
                List.of(json.writeValueAsString(event))).single()).timeout(Duration.ofSeconds(2))
                .subscribe(ignored->{},failure->org.slf4j.LoggerFactory.getLogger(getClass()).warn("工作台审计写入失败"));
    }
}
