package com.lrj.platform.conversation;

import com.lrj.platform.security.RequestDeadlineContext;
import com.lrj.platform.conversation.memory.ConversationMemoryKey;
import com.lrj.platform.conversation.cache.SemanticCache;
import com.lrj.platform.conversation.grounding.GroundingChecker;
import com.lrj.platform.conversation.grounding.GroundingResult;
import com.lrj.platform.conversation.guardrail.ConversationGuardrail;
import com.lrj.platform.conversation.history.HistoryAwareQueryCompressor;
import com.lrj.platform.conversation.memory.ConversationHistoryReader;
import com.lrj.platform.conversation.prompt.ResolvedAssistantStyle;
import com.lrj.platform.conversation.shadow.ConversationShadowObserver;
import com.lrj.platform.protocol.conversation.ConversationGenerationRequest;
import com.lrj.platform.security.TenantContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * /chat 入口。租户身份由 {@code InternalTokenAuthFilter}（platform-security）从内部 JWT 重建，
 * 这里直接读 {@link TenantContext} 即拿到跨网络跳过来的租户 —— 验证租户传播闭环。
 */
@RestController
public class ConversationController {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ConversationController.class);

    private final Assistant assistant;
    private final RagPromptAugmenter ragPromptAugmenter;
    private final SemanticCache semanticCache;
    private final ConversationGuardrail guardrail;
    private final HistoryAwareQueryCompressor historyCompressor;
    private final GroundingChecker groundingChecker;
    private final ResolvedAssistantStyle style;
    private final ConversationHistoryReader historyReader;
    private final ConversationShadowObserver shadowObserver;

    @Autowired
    public ConversationController(Assistant assistant,
                                  RagPromptAugmenter ragPromptAugmenter,
                                  SemanticCache semanticCache,
                                  ConversationGuardrail guardrail,
                                  HistoryAwareQueryCompressor historyCompressor,
                                  GroundingChecker groundingChecker,
                                  ResolvedAssistantStyle style,
                                  ConversationHistoryReader historyReader,
                                  ConversationShadowObserver shadowObserver) {
        this.assistant = assistant;
        this.ragPromptAugmenter = ragPromptAugmenter;
        this.semanticCache = semanticCache;
        this.guardrail = guardrail;
        this.historyCompressor = historyCompressor;
        this.groundingChecker = groundingChecker;
        this.style = style;
        this.historyReader = historyReader;
        this.shadowObserver = shadowObserver;
    }

    public ConversationController(Assistant assistant,
                                  RagPromptAugmenter ragPromptAugmenter,
                                  SemanticCache semanticCache,
                                  ConversationGuardrail guardrail,
                                  HistoryAwareQueryCompressor historyCompressor,
                                  GroundingChecker groundingChecker,
                                  ResolvedAssistantStyle style,
                                  ConversationShadowObserver shadowObserver) {
        this(assistant, ragPromptAugmenter, semanticCache, guardrail, historyCompressor,
                groundingChecker, style, (tenantId, userId, chatId) -> java.util.List.of(), shadowObserver);
    }

    ConversationController(Assistant assistant,
                           RagPromptAugmenter ragPromptAugmenter,
                           SemanticCache semanticCache,
                           ConversationGuardrail guardrail,
                           HistoryAwareQueryCompressor historyCompressor,
                           GroundingChecker groundingChecker,
                           ResolvedAssistantStyle style) {
        this(assistant, ragPromptAugmenter, semanticCache, guardrail, historyCompressor,
                groundingChecker, style, (tenantId, userId, currentChatId) -> java.util.List.of(),
                (request, primaryReply) -> {
                    // tests and direct construction default to no shadow
                });
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private SentenceChat sentenceChat;

    @PostMapping("/chat")
    public Map<String, Object> chat(@RequestParam(value = "chatId", defaultValue = "default") String chatId,
                                    @RequestBody Map<String, String> body) {
        TenantContext.Tenant tenant = TenantContext.current();
        String message = body.getOrDefault("message", "");
        // 前置注入护栏：block 档命中直接拒答，不进 RAG/LLM/记忆；sanitize 档剥离控制 token 后继续。
        ConversationGuardrail.InputDecision decision = guardrail.inspectInput(message);
        if (decision.blocked()) {
            return Map.of(
                    "reply", decision.blockReply(),
                    "blocked", true,
                    "reason", decision.reason(),
                    "chatId", chatId,
                    "tenantId", tenant.tenantId(),
                    "userId", tenant.userId());
        }
        String effective = decision.message();
        if (SentenceChat.requested(body,sentenceChat))
            return sentenceChat.answer(effective,body.get("category"),chatId);
        // per-request 类目（可空）：body 带 category 时把 RAG 检索限定到该 metadata.category 的文档
        // （对齐单体 /chat/category）；不带则回退配置默认 app.conversation.rag.category。
        String category = body.get("category");
        String memoryKey = ConversationMemoryKey.of(tenant.tenantId(), tenant.userId(), chatId);
        // History-aware：用会话历史把追问压缩为自包含检索 query（默认关时直通返回 effective）。
        // 仅用于检索；assistant.chat 仍传 effective，用户原始消息才进多轮记忆。
        RequestDeadlineContext.requireActive();
        String retrievalQuery = historyCompressor.compress(memoryKey, effective);
        // 对话始终依赖用户历史和当前授权。即使旧缓存开关仍开启，也不读写租户级答案。
        RequestDeadlineContext.requireActive();
        RagPromptAugmenter.RagContext rag = ragPromptAugmenter.contextWithHits(retrievalQuery, category);
        RequestDeadlineContext.requireActive();
        var history = historyReader.snapshot(tenant.tenantId(), tenant.userId(), chatId);
        RequestDeadlineContext.requireActive();
        String answer = assistant.chat(memoryKey, style.getLanguage(), style.getTone(),
                style.getCitationPolicy(), style.getExtra(), effective, rag.context());
        // 候选在所有主模型调用结束后才执行, 不能抢占本请求的grounding预算.
        RequestDeadlineContext.requireActive();
        GroundingResult grounded = groundingChecker.verify(answer, rag.hits());
        RequestDeadlineContext.requireActive();
        try {
            shadowObserver.observe(
                    new ConversationGenerationRequest(
                            "1",
                            effective,
                            rag.context(),
                            new ConversationGenerationRequest.Style(
                                    style.getLanguage(),
                                    style.getTone(),
                                    style.getCitationPolicy(),
                                    style.getExtra()),
                            history),
                    answer);
        } catch (RuntimeException ignored) {
            // 影子观察失败不改变已完成的主结果; 日志不带候选输入或凭据.
            log.warn("conversation shadow observation failed");
        }
        String reply = guardrail.redactOutput(grounded.answer());
        rag.verifyCitations(reply);
        return Map.of(
                "reply", reply,
                "chatId", chatId,
                "tenantId", tenant.tenantId(),
                "userId", tenant.userId());
    }

    /**
     * 保留旧租户答案桶的清理接口，兼容既有运维工具和知识库失效请求。
     * 租户取自内部 JWT（{@link TenantContext}），只能清自己的桶，无法影响别的租户。
     *
     * <p>不带 {@code question}：清空整租户桶（知识库整体更新用）。
     * 带 {@code question}：只失效该原始问题（定向失效）。语义缓存关闭时为 no-op（清 0 条）。
     */
    @DeleteMapping("/chat/cache")
    public Map<String, Object> invalidateCache(
            @RequestParam(value = "question", required = false) String question) {
        String tenantId = TenantContext.current().tenantId();
        if (question != null && !question.isBlank()) {
            boolean removed = semanticCache.invalidate(tenantId, question);
            return Map.of("tenantId", tenantId, "scope", "question", "removed", removed);
        }
        int cleared = semanticCache.invalidateTenant(tenantId);
        return Map.of("tenantId", tenantId, "scope", "tenant", "cleared", cleared);
    }
}
