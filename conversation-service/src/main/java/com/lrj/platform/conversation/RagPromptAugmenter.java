package com.lrj.platform.conversation;

import com.lrj.platform.protocol.knowledge.KnowledgeHit;
import com.lrj.platform.protocol.knowledge.KnowledgeQueryReply;
import com.lrj.platform.protocol.knowledge.KnowledgeQueryRequest;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import com.lrj.platform.conversation.grounding.GroundingRules;
import org.springframework.stereotype.Component;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * RAG 提示增强器：调用 {@link KnowledgeClient} 检索知识库命中，拼成 {@code [Knowledge sources]} 上下文块注入
 * 系统提示（受 {@code app.conversation.rag.*} 的开关、top-k、min-score、类目与最大上下文字符数控制，并支持
 * per-request 类目覆盖）。默认策略下无可用证据时返回空上下文，强制策略下阻止无依据的回答；同时带回真正进入上下文块的
 * 结构化命中 {@link RagContext} 供 grounding 事后核对。
 */
@Component
public class RagPromptAugmenter {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RagPromptAugmenter.class);
    private final KnowledgeClient knowledgeClient;
    private final boolean enabled;
    private final int topK;
    private final Double minScore;
    private final String category;
    private final int maxContextChars;
    private final Policy policy;
    private int evidenceBytes;
    private int dynamicBytes;

    /** 供独立候选部署开启。证据先扣除本次问题字节，实际系统提示和工具由客户端发送前复核。 */
    @Value("${app.conversation.rag.dynamic-bytes:0}")
    void dynamicBudget(int value) {
        if (value < 0 || value > 61440) throw new IllegalArgumentException("动态检索预算无效");
        dynamicBytes = value;
    }

    /** 为历史和指令保留容量。0 保持旧字符预算，启用时只接收完整的授权证据。 */
    @Value("${app.conversation.rag.evidence-bytes:0}")
    void evidenceBudget(int bytes) {
        if (bytes < 0 || bytes > 61440) throw new IllegalArgumentException("RAG 证据字节预算无效");
        evidenceBytes = bytes;
    }

    private static int utf8(String value) {
        return value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }
    private ObservationRegistry observations = ObservationRegistry.NOOP;

    @Autowired(required = false)
    void setObservations(ObservationRegistry observations) {
        this.observations = observations;
    }

    /** 配置枚举名和响应状态作为稳定协议值。 */
    public enum Policy { OPTIONAL, REQUIRED, STRICT_CITATION }
    public enum Status { HIT, DISABLED, NO_HITS, TIMEOUT, UNAVAILABLE, OVER_BUDGET }

    public RagPromptAugmenter(KnowledgeClient client, boolean enabled, int topK, Double minScore,
                              String category, int maxContextChars) {
        this(client, enabled, topK, minScore, category, maxContextChars, Policy.OPTIONAL);
    }

    @Autowired

    public RagPromptAugmenter(KnowledgeClient knowledgeClient,
                              @Value("${app.conversation.rag.enabled:false}") boolean enabled,
                              @Value("${app.conversation.rag.top-k:5}") int topK,
                              @Value("${app.conversation.rag.min-score:0.0}") Double minScore,
                              @Value("${app.conversation.rag.category:}") String category,
                              @Value("${app.conversation.rag.max-context-chars:4000}") int maxContextChars,
                              @Value("${app.conversation.rag.policy:OPTIONAL}") Policy policy) {
        this.policy = policy;
        this.knowledgeClient = knowledgeClient;
        this.enabled = enabled;
        this.topK = Math.max(1, topK);
        this.minScore = minScore;
        this.category = category == null || category.isBlank() ? null : category;
        this.maxContextChars = Math.max(256, maxContextChars);
    }

    /**
     * 老式「上下文 + 用户问题」合并串（保留兼容：把知识来源与问题拼进单条消息）。
     * 新的多轮记忆流程改用 {@link #contextFor(String)}，把来源与用户消息分开。
     */
    public String augment(String message) {
        String block = sourcesBlock(message);
        if (block == null) {
            return message;
        }
        return block + "\n[User question]\n" + message;
    }

    /**
     * 只返回「知识来源」上下文块（不含用户问题），供经 {@code @V("context")} 注入系统提示。
     * 未开启 / 无命中 / 空问题时返回空串——此时对话与无 RAG 完全一致。
     */
    public String contextFor(String message) {
        return contextWithHits(message).context();
    }

    /**
     * 与 {@link #contextFor(String)} 相同的检索，但同时带回真正进入上下文块的结构化命中，
     * 供 grounding 事后校验（F3.5）用答案 vs 来源核对。未开启 / 无命中时 {@code context=""、hits=[]}。
     */
    public RagContext contextWithHits(String message) {
        return contextWithHits(message, null);
    }

    /**
     * 同 {@link #contextWithHits(String)}，但支持 <strong>per-request 类目</strong>：{@code categoryOverride}
     * 非空时限定检索到该 {@code metadata.category} 的文档（对齐单体 {@code /chat/category} 的 ThreadLocal 语义），
     * 否则回退配置默认 {@code app.conversation.rag.category}。knowledge-service 已按 {@code KnowledgeQueryRequest.category}
     * 过滤，故此处只需把有效类目透传下去。
     */
    public RagContext contextWithHits(String message, String categoryOverride) {
        // 以统一状态标记可选降级和严格失败，避免请求文本、用户和文档 ID 进入指标。
        var observation = Observation.createNotStarted("rag.context", observations)
                .lowCardinalityKeyValue("policy", policy.name())
                .lowCardinalityKeyValue("status", "ERROR");
        RagContext result = observation.observe(() -> {
            var context = retrieve(message, categoryOverride);
            observation.lowCardinalityKeyValue("status", context.status().name());
            return context;
        });
        // 仅新增响应头，旧客户端仍按原来的 JSON 和 SSE 协议消费。
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes request
                && request.getResponse() != null) {
            request.getResponse().setHeader("X-Rag-Status", result.status().name());
        }
        com.lrj.platform.security.RequestDeadlineContext.requireActive();
        if (policy != Policy.OPTIONAL && result.status() != Status.HIT) {
            HttpStatus code = switch (result.status()) {
                case NO_HITS, OVER_BUDGET -> HttpStatus.UNPROCESSABLE_CONTENT;
                default -> HttpStatus.SERVICE_UNAVAILABLE;
            };
            throw new ResponseStatusException(code, "RAG_" + result.status().name());
        }
        return result;
    }

    private RagContext retrieve(String message, String categoryOverride) {
        if (!enabled) return unavailable(Status.DISABLED);
        if (message == null || message.isBlank()) return unavailable(Status.NO_HITS);
        String effectiveCategory = categoryOverride == null || categoryOverride.isBlank() ? category : categoryOverride;
        int budget = evidenceBytes;
        int requested = topK;
        if (dynamicBytes > 0) {
            int remaining = dynamicBytes - utf8(message);
            if (remaining <= 0) return unavailable(Status.OVER_BUDGET);
            budget = evidenceBytes == 0 ? remaining : Math.min(evidenceBytes, remaining);
            // 用约一千字节的文档块估算候选数量，最终按实际长度逐条复核，不扩大配置的检索上限。
            requested = Math.min(topK, Math.max(1, (budget + 1023) / 1024));
        }
        KnowledgeQueryReply reply;
        try {
            reply = knowledgeClient.query(new KnowledgeQueryRequest(message, requested, minScore, effectiveCategory, null, null, true));
        } catch (RestClientException failure) {
            // 不把下游响应正文、检索词或凭据写入日志。
            Throwable cause = failure.getMostSpecificCause();
            boolean timeout = cause instanceof java.net.SocketTimeoutException
                    || cause instanceof java.net.http.HttpTimeoutException
                    || cause instanceof java.util.concurrent.TimeoutException
                    || failure instanceof org.springframework.web.client.RestClientResponseException response
                        && (response.getStatusCode().value() == 504 || response.getStatusCode().value() == 408);
            log.warn("knowledge query failed policy={} type={}", policy, cause.getClass().getSimpleName());
            return unavailable(timeout ? Status.TIMEOUT : Status.UNAVAILABLE);
        }
        if (reply == null) return unavailable(Status.UNAVAILABLE);
        List<KnowledgeHit> hits = reply.hits().stream()
                .filter(hit -> hit.text() != null && !hit.text().isBlank())
                .toList();
        if (hits.isEmpty()) {
            return unavailable(Status.NO_HITS);
        }
        StringBuilder context = new StringBuilder();
        context.append("[Knowledge sources]\n");
        List<KnowledgeHit> included = new ArrayList<>();
        String suffix = "\n</source>\n";
        int remainingBytes = budget - utf8(context.toString());
        KnowledgeHit fallback = null;
        String fallbackPrefix = null;
        var used = new java.util.HashSet<String>();
        for (KnowledgeHit hit : hits) {
            String citation = sourceId(hit, used);
            String prefix = "<source id=\"" + citation + "\" type=\"" + hit.source() + "\">\n";
            int remaining = maxContextChars - context.length() - prefix.length() - suffix.length();
            // 父文不可截成可能丢失例外条件的半句，无法完整容纳时跳过。
            boolean expanded = hit.contextText() != null && hit.contextText().contains(hit.text());
            String text = expanded ? hit.contextText() : hit.text().trim();
            if (expanded && text.length() > remaining) continue;
            if (budget > 0) {
                int required = utf8(prefix) + utf8(text) + utf8(suffix);
                if (required > remainingBytes || text.length() > remaining) continue;
                remainingBytes -= required;
            }
            if (text.length() > remaining) {
                // 优先保留完整证据。仅在没有任何完整命中时使用首个可容纳的摘录。
                if (included.isEmpty() && fallback == null && remaining > 0) {
                    String excerpt = excerpt(text, remaining);
                    if (!excerpt.isBlank()) {
                        fallback = withText(hit, excerpt);
                        fallbackPrefix = prefix;
                    }
                }
                continue;
            }
            context.append(prefix).append(text).append(suffix);
            used.add(citation);
            included.add(expanded ? hit : withText(hit, text));
        }
        if (included.isEmpty() && fallback != null) {
            context.append(fallbackPrefix).append(fallback.text()).append(suffix);
            included.add(fallback);
        }
        return included.isEmpty() ? unavailable(Status.OVER_BUDGET)
                : new RagContext(context.toString(), List.copyOf(included), Status.HIT, policy);
    }

    private RagContext unavailable(Status status) {
        return new RagContext("", List.of(), status, policy);
    }

    /** 尽量保留完整句子，单句超长时避免截断 UTF-16 代理对。 */
    private static String excerpt(String text, int limit) {
        var sentences = BreakIterator.getSentenceInstance(Locale.ROOT);
        sentences.setText(text);
        int end = sentences.preceding(limit + 1);
        if (end <= 0) {
            end = Character.isHighSurrogate(text.charAt(limit - 1)) ? limit - 1 : limit;
        }
        return text.substring(0, end).stripTrailing();
    }

    /** 引用核对只使用模型实际看到的正文，同时保留原始定位和版本。 */
    private static KnowledgeHit withText(KnowledgeHit hit, String text) {
        return hit.text().equals(text) ? hit : new KnowledgeHit(hit.id(), hit.score(), hit.docId(),
                hit.displayName(), hit.category(), hit.index(), text, hit.source(), hit.visibility(),
                hit.version(), hit.sourceMetadata());
    }

    /**
     * 检索并拼出 {@code [Knowledge sources]} 来源块；未开启 / 空问题 / 无有效命中时返回 {@code null}。
     */
    private String sourcesBlock(String message) {
        RagContext rag = contextWithHits(message);
        return rag.context().isEmpty() ? null : rag.context();
    }

    /**
     * RAG 检索结果：注入系统提示的 {@code context} 文本块 + 真正进入该块的结构化命中 {@code hits}
     * （已按 {@code max-context-chars} 截断）。
     */
    public record RagContext(String context, List<KnowledgeHit> hits, Status status, Policy policy) {
        public static final RagContext EMPTY = new RagContext("", List.of());

        public RagContext(String context, List<KnowledgeHit> hits) {
            this(context, hits, hits.isEmpty() ? Status.NO_HITS : Status.HIT, Policy.OPTIONAL);
        }

        /** 严格模式只允许返回至少带一个真实来源、且没有未知来源的回答。 */
        public void verifyCitations(String answer) {
            if (policy == Policy.STRICT_CITATION && !GroundingRules.hasOnlyKnownCitations(answer, hits)) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "RAG_INVALID_CITATION");
            }
        }
    }

    /** 来源 id：{@code displayName#index}（与注入上下文块里 {@code <source id=...>} 一致，供 grounding 引用核对复用）。 */
    public static String sourceId(KnowledgeHit hit) {
        String displayName = hit.displayName() == null || hit.displayName().isBlank() ? "doc" : hit.displayName();
        String index = hit.index() == null || hit.index().isBlank() ? "0" : hit.index();
        return displayName + "#" + index;
    }

    /** 仅在本次实际展示的来源重名时分配后缀，核对端按同一顺序复算。 */
    public static String sourceId(KnowledgeHit hit, java.util.Set<String> used) {
        String base = sourceId(hit);
        String id = base;
        for (int n = 2; used.contains(id); n++) id = base + "-" + n;
        return id;
    }
}
