package com.lrj.platform.conversation.memory;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConversationMemoryKeyTest {
    @Test
    void separatesOwnersSessionsAndLegacyKeys() {
        String key = ConversationMemoryKey.of("acme", "alice", "default");
        assertThat(key).doesNotContain("::")
                .isEqualTo(ConversationMemoryKey.of("acme", "alice", "default"))
                .isNotEqualTo(ConversationMemoryKey.of("acme", "bob", "default"))
                .isNotEqualTo(ConversationMemoryKey.of("acme", "alice", "other"))
                .isNotEqualTo(ConversationMemoryKey.of("other", "alice", "default"));
        assertThat(ConversationMemoryKey.of("a::b", "c", "小明"))
                .isNotEqualTo(ConversationMemoryKey.of("a", "b::c", "小明"));
        assertThatThrownBy(() -> ConversationMemoryKey.of("a", " ", "c"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
