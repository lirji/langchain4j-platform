package com.lrj.platform.interop;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.NestedConfigurationProperty;

import java.time.Duration;

/**
 * {@code app.interop.*} 配置绑定：AgentScope / conversation-service 基址与连接/读超时、
 * live 能力发现开关（{@link #discoveryEnabled}）与缓存 TTL，以及内嵌的 A2A Agent Card 元数据与
 * push 回调中继参数（{@link A2a}）。由 {@link InteropConfig} 消费。
 */
@ConfigurationProperties(prefix = "app.interop")
public class InteropProperties {

    private String agentBaseUrl = "http://localhost:18085";
    private String conversationBaseUrl = "http://localhost:8081";
    /** 单实例访问 AgentScope 的连接上限与排队上限。 */
    private int agentPoolSize = 16;
    private Duration agentPoolAcquireTimeout = Duration.ofSeconds(1);
    private Duration connectTimeout = Duration.ofSeconds(1);
    private Duration readTimeout = Duration.ofSeconds(30);
    /** conversation /chat/stream 代理的读超时；须大于 A2A 流式 emitter 超时，避免中途截断。 */
    private Duration streamReadTimeout = Duration.ofSeconds(120);

    /**
     * live capability discovery 开关。默认开；关闭时只暴露 interop 本地工具，不再回退一份
     * Java 静态 Agent 工具目录。开启后 interop 懒加载 + TTL 从 AgentScope 拉取能力，
     * 下游不可达时仅使用 last-known-good。
     */
    private boolean discoveryEnabled = true;

    /** live discovery 缓存 TTL；过期后下次访问触发懒刷新。 */
    private Duration capabilityTtl = Duration.ofSeconds(60);
    /** memory（本地）或 redis（生产，多副本共享 A2A context 与 capability LKG）。 */
    private String stateStore = "memory";
    private String stateNamespace = "platform:interop:a2a";
    private Duration stateTtl = Duration.ofDays(7);
    private String capabilityRegistryKey = "platform:interop:capability-registry:v1";

    @NestedConfigurationProperty
    private A2a a2a = new A2a();

    public String getAgentBaseUrl() {
        return agentBaseUrl;
    }

    public void setAgentBaseUrl(String agentBaseUrl) {
        this.agentBaseUrl = agentBaseUrl;
    }

    public String getConversationBaseUrl() {
        return conversationBaseUrl;
    }

    public void setConversationBaseUrl(String conversationBaseUrl) {
        this.conversationBaseUrl = conversationBaseUrl;
    }

    public int getAgentPoolSize() {
        return agentPoolSize;
    }

    public void setAgentPoolSize(int agentPoolSize) {
        this.agentPoolSize = agentPoolSize;
    }

    public Duration getAgentPoolAcquireTimeout() {
        return agentPoolAcquireTimeout;
    }

    public void setAgentPoolAcquireTimeout(Duration agentPoolAcquireTimeout) {
        this.agentPoolAcquireTimeout = agentPoolAcquireTimeout;
    }

    public Duration getConnectTimeout() {
        return connectTimeout;
    }

    public void setConnectTimeout(Duration connectTimeout) {
        this.connectTimeout = connectTimeout;
    }

    public Duration getReadTimeout() {
        return readTimeout;
    }

    public void setReadTimeout(Duration readTimeout) {
        this.readTimeout = readTimeout;
    }

    public Duration getStreamReadTimeout() {
        return streamReadTimeout;
    }

    public void setStreamReadTimeout(Duration streamReadTimeout) {
        this.streamReadTimeout = streamReadTimeout;
    }

    public boolean isDiscoveryEnabled() {
        return discoveryEnabled;
    }

    public void setDiscoveryEnabled(boolean discoveryEnabled) {
        this.discoveryEnabled = discoveryEnabled;
    }

    public Duration getCapabilityTtl() {
        return capabilityTtl;
    }

    public String getStateStore() {
        return stateStore;
    }

    public void setStateStore(String stateStore) {
        this.stateStore = stateStore;
    }

    public String getStateNamespace() {
        return stateNamespace;
    }

    public void setStateNamespace(String stateNamespace) {
        this.stateNamespace = stateNamespace;
    }

    public Duration getStateTtl() {
        return stateTtl;
    }

    public void setStateTtl(Duration stateTtl) {
        this.stateTtl = stateTtl;
    }

    public String getCapabilityRegistryKey() {
        return capabilityRegistryKey;
    }

    public void setCapabilityRegistryKey(String capabilityRegistryKey) {
        this.capabilityRegistryKey = capabilityRegistryKey;
    }

    public void setCapabilityTtl(Duration capabilityTtl) {
        this.capabilityTtl = capabilityTtl;
    }

    public A2a getA2a() {
        return a2a;
    }

    public void setA2a(A2a a2a) {
        this.a2a = a2a;
    }

    /** 真 A2A Agent Card 元数据（发布在 {@code /.well-known/agent-card.json}）。 */
    public static class A2a {

        private String agentName = "langchain4j-platform";
        private String agentDescription =
                "Platform agent exposed over the A2A protocol: sync chat and async deep-research tasks, "
                        + "proxied to AgentScope.";
        private String baseUrl = "http://localhost:8080";
        private String version = "0.1.0";
        /** edge 认证合同：only（Bearer）| dual（Bearer/API key 二选一）| apikey（legacy）。 */
        private String authMode = "only";

        /** push 中继回调基址：agent 任务终态 webhook 回到 interop 自己（内网直连、不经 edge-gateway）。 */
        private String pushCallbackBaseUrl = "http://localhost:8088";
        /** A2A push 回推客户端时的 HMAC 签名密钥。 */
        private String pushHmacSecret = "dev-only-a2a-webhook-signing-secret-change-me-32b";
        /** AES-256 key（base64）for encrypted notification token persistence. */
        private String pushEncryptionKey = "";
        private Duration pushConnectTimeout = Duration.ofSeconds(2);
        private Duration pushReadTimeout = Duration.ofSeconds(10);
        private int pushMaxRetries = 2;
        private Duration pushBackoff = Duration.ofMillis(500);

        /** 完整 push 回调 URL（供 message/send 作 agent 任务的 webhookUrl）。 */
        public String getPushCallbackUrl() {
            return pushCallbackBaseUrl + "/interop/a2a/push-callback";
        }

        public String getAgentName() {
            return agentName;
        }

        public void setAgentName(String agentName) {
            this.agentName = agentName;
        }

        public String getAgentDescription() {
            return agentDescription;
        }

        public void setAgentDescription(String agentDescription) {
            this.agentDescription = agentDescription;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getVersion() {
            return version;
        }

        public void setVersion(String version) {
            this.version = version;
        }

        public String getAuthMode() {
            return authMode;
        }

        public void setAuthMode(String authMode) {
            this.authMode = authMode;
        }

        public String getPushCallbackBaseUrl() {
            return pushCallbackBaseUrl;
        }

        public void setPushCallbackBaseUrl(String pushCallbackBaseUrl) {
            this.pushCallbackBaseUrl = pushCallbackBaseUrl;
        }

        public String getPushHmacSecret() {
            return pushHmacSecret;
        }

        public void setPushHmacSecret(String pushHmacSecret) {
            this.pushHmacSecret = pushHmacSecret;
        }

        public Duration getPushConnectTimeout() {
            return pushConnectTimeout;
        }

        public String getPushEncryptionKey() {
            return pushEncryptionKey;
        }

        public void setPushEncryptionKey(String pushEncryptionKey) {
            this.pushEncryptionKey = pushEncryptionKey;
        }

        public void setPushConnectTimeout(Duration pushConnectTimeout) {
            this.pushConnectTimeout = pushConnectTimeout;
        }

        public Duration getPushReadTimeout() {
            return pushReadTimeout;
        }

        public void setPushReadTimeout(Duration pushReadTimeout) {
            this.pushReadTimeout = pushReadTimeout;
        }

        public int getPushMaxRetries() {
            return pushMaxRetries;
        }

        public void setPushMaxRetries(int pushMaxRetries) {
            this.pushMaxRetries = pushMaxRetries;
        }

        public Duration getPushBackoff() {
            return pushBackoff;
        }

        public void setPushBackoff(Duration pushBackoff) {
            this.pushBackoff = pushBackoff;
        }
    }
}
