package com.lrj.platform.conversation.memory;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Objects;

/** 各入口统一使用可信身份和会话号。旧键缺少所有者，不能回读或自动归属。 */
public final class ConversationMemoryKey {

    private ConversationMemoryKey() {
    }

    /** 逐段编码，分隔符不会与字段内容或旧格式的双冒号混淆。 */
    public static String of(String tenantId, String userId, String chatId) {
        if (tenantId == null || tenantId.isBlank() || userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("会话缺少租户或用户身份");
        }
        return "v2." + encode(tenantId) + "." + encode(userId) + "." + encode(Objects.requireNonNull(chatId));
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
