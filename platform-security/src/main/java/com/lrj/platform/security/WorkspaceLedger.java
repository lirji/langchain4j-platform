package com.lrj.platform.security;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Base64;
import java.util.List;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/** 网关和对话服务共享的运营账本键。租户同槽，身份编码避免分隔符冲突。 */
public final class WorkspaceLedger {
    private WorkspaceLedger() {}
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    public static final int CAPACITY = 10000;
    public static final DefaultRedisScript<Long> APPEND = new DefaultRedisScript<>("""
        redis.call('lpush',KEYS[1],ARGV[1])
        redis.call('ltrim',KEYS[1],0,9999)
        redis.call('expire',KEYS[1],2592000)
        return 1
        """,Long.class);

    private static String encode(String id) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(id.getBytes(StandardCharsets.UTF_8));
    }

    public static String prefix(String tenant) { return "workspace:{"+encode(tenant)+"}:"; }

    /** 计数和限额同槽校验。日界线按北京时间，旧计数自动过期。 */
    public static List<String> keys(String tenant, String user) {
        return keys(tenant, user, null);
    }

    /** 部门来自认证身份，缺失或多部门时只计租户和个人。 */
    public static List<String> keys(String tenant, String user, String department) {
        String p = prefix(tenant);
        String day = LocalDate.now(ZONE).toString();
        String daily = p+"requests:"+day;
        String member = daily+":"+encode(user);
        if (department == null || department.isBlank()) return List.of(p+"quota",daily,member);
        return List.of(p+"quota",daily,member,daily+":"+departmentField(department));
    }

    /** 独立前缀防止部门与个人计数键重名。 */
    public static String departmentField(String department) {
        return "dept:"+encode(department);
    }

    public record Event(long at,String user,String operation,String resource,int status,long elapsed,
                        String model,String app,Long tokens,Double usd,String trace,String department,
                        String inferenceRequest,Integer nexusProject,String deployment,Long revision) {
        /** 旧事件没有推理回执。保留原构造器和历史 Redis 记录兼容性。 */
        public Event(long at,String user,String operation,String resource,int status,long elapsed,
                     String model,String app,Long tokens,Double usd,String trace,String department) {
            this(at,user,operation,resource,status,elapsed,model,app,tokens,usd,trace,department,null,null,null,null);
        }
        /** 兼容既有网关事件及没有部门信息的历史数据。 */
        public Event(long at,String user,String operation,String resource,int status,long elapsed,
                     String model,String app,Long tokens,Double usd,String trace) {
            this(at,user,operation,resource,status,elapsed,model,app,tokens,usd,trace,null);
        }
    }
}
