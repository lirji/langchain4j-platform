package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.security.TenantContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/** 角色与中心任务由编排器签名，普通内部 JWT 或用户提供的子任务名不能单独选择作用域。 */
@RestController
@RequestMapping("/internal/agent-memory")
public class ScopedMemoryController {
    private final ObjectProvider<UserProfileStore> stores;
    private final String secret;

    public ScopedMemoryController(ObjectProvider<UserProfileStore> stores,
                                  @Value("${platform.security.jwt-secret}") String secret) {
        this.stores = stores;
        this.secret = secret;
    }

    public record Request(String role, String key, long timestamp, String signature) {}
    public record Scoped(String tenantId, String userId, long generation, List<Long> recordIds,
                         List<Long> versions, List<String> facts) {}

    /** 只读投影与普通用户池分离。每次节点执行都重新验证，过期和停用立即生效。 */
    @PostMapping("/scoped")
    public Scoped read(@RequestHeader("X-Internal-Token") String token, @RequestBody Request request) {
        var me = TenantContext.current();
        String role = request.role(), key = request.key();
        long now = System.currentTimeMillis() / 1000;
        if (!me.hasScope("agent") || role == null || key == null || !key.matches("[A-Za-z0-9_-]{0,128}")
                || !Set.of("session", "assistant", "worker", "synthesis").contains(role)
                || ("session".equals(role) && key.isEmpty())
                || (("session".equals(role) || key.isEmpty()) && !me.hasScope("chat"))
                || request.timestamp() < now - 30 || request.timestamp() > now + 30
                || request.signature() == null || !request.signature().matches("[a-f0-9]{64}")
                || !MessageDigest.isEqual(sign(secret, token, role, key, request.timestamp()),
                        HexFormat.of().parseHex(request.signature())))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (!(stores.getIfAvailable() instanceof GovernedProfileStore store))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        var snapshot = store.snapshot(me.tenantId(), me.userId());
        var matches = "session".equals(role) ? snapshot.visible("SESSION", key)
                : Stream.concat(snapshot.visible("AGENT", role),
                        key.isEmpty() ? Stream.empty() : snapshot.visible("TASK", key));
        var rows = matches.limit(12).toList();
        return new Scoped(me.tenantId(), me.userId(), snapshot.generation(),
                rows.stream().map(GovernedProfileStore.Entry::recordId).toList(),
                rows.stream().map(GovernedProfileStore.Entry::version).toList(),
                rows.stream().map(GovernedProfileStore.Entry::text).toList());
    }

    /** 将用途、短有效期、角色和任务绑定到同一份已认证令牌。 */
    static byte[] sign(String secret, String token, String role, String key, long timestamp) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(("memory-scope-v1\n" + timestamp + "\n" + role + "\n" + key + "\n" + token)
                    .getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }
}
