package com.lrj.platform.gateway;

import com.lrj.platform.gateway.tenant.TenantAttributionMode;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 指向外部 AI 网关（LiteLLM Proxy）的配置。前缀 {@code platform.gateway}。
 *
 * <p>所有服务的 ChatModel 统一走 LiteLLM 的 OpenAI 兼容端点；provider/model 选择与跨 provider
 * failover 下沉到 LiteLLM 的 {@code config.yaml}（model_list + fallbacks）。本地默认指向
 * docker-compose 里的 litellm 容器。
 */
@ConfigurationProperties(prefix = "platform.gateway")
public class GatewayClientProperties {

    /** LiteLLM OpenAI-compat base-url。 */
    private String baseUrl = "http://localhost:4000/v1";

    /** LiteLLM master key / 虚拟 key。 */
    private String apiKey = "sk-litellm-master";

    /** 逻辑模型名（对应 LiteLLM config.yaml 里 model_list 的 model_name）。 */
    private String modelName = "chat-default";

    /** 非空时启用单独项目凭据，旧 LiteLLM 配置保持原行为。 */
    private String nexusBaseUrl = "";
    public String getNexusBaseUrl() { return nexusBaseUrl; }
    public void setNexusBaseUrl(String url) { nexusBaseUrl = url; }
    public String chatBaseUrl() {
        if (!nexusEnabled()) return baseUrl;
        var target = java.net.URI.create(nexusBaseUrl);
        if (target.getHost() == null || target.getUserInfo() != null || target.getQuery() != null
                || target.getFragment() != null || !java.util.Set.of("http", "https").contains(target.getScheme())
                || !target.getPath().matches("/v1/?")) {
            throw new IllegalArgumentException("Nexus 需要独立的 /v1 推理地址");
        }
        return nexusBaseUrl;
    }
    private String nexusBindings = "";
    private String nexusPinnedModel = "";
    public String getNexusPinnedModel() { return nexusPinnedModel; }
    public void setNexusPinnedModel(String model) { nexusPinnedModel = model; }

    /** 仅改变发往网关的型号，租户和阶段仍按原逻辑别名分配项目。 */
    String wireModel(String alias) {
        if (nexusPinnedModel.isEmpty()) return alias;
        if (!nexusEnabled() || !java.util.Set.of("gpt-4.1", "gpt-4.1-mini").contains(nexusPinnedModel)) {
            throw new IllegalArgumentException("指定 GPT 型号需要 Nexus 项目映射及受支持的模型");
        }
        return nexusPinnedModel;
    }

    /** 仅配置受限目录时持久化对账事件，默认保持原部署无本地写入。 */
    private String nexusEventDir = "";
    private String nexusApplication = "java";
    public String getNexusEventDir() { return nexusEventDir; }
    public void setNexusEventDir(String dir) { nexusEventDir = dir; }
    public String getNexusApplication() { return nexusApplication; }
    public void setNexusApplication(String name) {
        if (!name.matches("[a-z0-9-]{1,64}")) throw new IllegalArgumentException("无效的计量应用名");
        nexusApplication = name;
    }

    private int nexusContextWindow;
    public int getNexusContextWindow() { return nexusContextWindow; }
    /** 零表示保留旧行为。由部署清单配置不超过实际模型窗口的保守上限。 */
    public void setNexusContextWindow(int size) {
        if (size < 0) throw new IllegalArgumentException("上下文窗口不能为负");
        nexusContextWindow = size;
    }

    private int nexusMaxOutput = 1024;
    public String getNexusBindings() { return nexusBindings; }
    public void setNexusBindings(String file) { nexusBindings = file; }
    public boolean nexusEnabled() { return nexusBindings != null && !nexusBindings.isBlank(); }
    public int getNexusMaxOutput() { return nexusMaxOutput; }
    public void setNexusMaxOutput(int n) {
        if (n < 1 || n > 4096) throw new IllegalArgumentException("Nexus 输出上限无效");
        nexusMaxOutput = n;
    }

    private Double temperature = 0.7;
    private Duration timeout = Duration.ofSeconds(60);
    private int maxRetries = 3;
    private boolean logRequests = false;
    private boolean logResponses = false;

    /**
     * 租户归因三档开关：{@code none}（默认，与接入前逐字一致）/ {@code user}（请求体 user=tenantId，
     * LiteLLM 按 end-user 记账）/ {@code virtual-key}（另加 per-tenant key，LiteLLM 预算/限流硬保底）。
     * 非法值绑定失败 → 启动失败。virtual key 本身<strong>不在</strong>本 bean 承载（避免
     * configprops 暴露），见 {@code EnvironmentTenantVirtualKeyResolver}。
     */
    private TenantAttributionMode tenantAttribution = TenantAttributionMode.NONE;

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    public String getModelName() { return modelName; }
    public void setModelName(String modelName) { this.modelName = modelName; }
    public Double getTemperature() { return temperature; }
    public void setTemperature(Double temperature) { this.temperature = temperature; }
    public Duration getTimeout() { return timeout; }
    public void setTimeout(Duration timeout) { this.timeout = timeout; }
    public int getMaxRetries() { return maxRetries; }
    public void setMaxRetries(int maxRetries) { this.maxRetries = maxRetries; }
    public boolean isLogRequests() { return logRequests; }
    public void setLogRequests(boolean logRequests) { this.logRequests = logRequests; }
    public boolean isLogResponses() { return logResponses; }
    public void setLogResponses(boolean logResponses) { this.logResponses = logResponses; }
    public TenantAttributionMode getTenantAttribution() { return tenantAttribution; }
    public void setTenantAttribution(TenantAttributionMode tenantAttribution) { this.tenantAttribution = tenantAttribution; }
}
