package com.lrj.platform.knowledge.rerank;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.jina.JinaScoringModel;
import dev.langchain4j.model.scoring.ScoringModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * 重排器装配。默认 {@link NoopReranker}（不 rerank）。开启后按 {@code app.rag.rerank.type} 三选一：
 * {@code llm}（复用共享 temp=0 ChatModel 打分）| {@code jina}（Jina reranker 云 API）|
 * {@code bailian}（阿里云百炼 qwen3-rerank）。
 *
 * <pre>
 * app.rag.rerank.enabled=true
 * app.rag.rerank.type=llm|jina|bailian
 * app.rag.rerank.candidate-multiplier=3   # 召回放大倍数（rerank 候选池）
 * app.rag.rerank.min-score=0.0            # 相关性阈值(0..1)：rerank 分低于此值的候选丢弃；0=不设阈值
 * </pre>
 */
@Configuration
public class RerankConfig {

    private static final Logger log = LoggerFactory.getLogger(RerankConfig.class);

    @Bean
    @ConditionalOnProperty(name = "app.rag.rerank.enabled", havingValue = "false", matchIfMissing = true)
    Reranker noopReranker() {
        return new NoopReranker();
    }

    @Bean
    @ConditionalOnExpression("${app.rag.rerank.enabled:false} and '${app.rag.rerank.type:llm}'.equals('llm')")
    Reranker llmReranker(ChatModel knowledgeChatModel,
                         @Value("${app.rag.rerank.candidate-multiplier:3}") int multiplier,
                         @Value("${app.rag.rerank.min-score:0.0}") double minScore) {
        log.info("RAG rerank: llm-as-judge enabled (candidate x{}, min-score={})", multiplier, minScore);
        RelevanceScorer scorer = (query, text) -> parseScore(
                knowledgeChatModel.chat(scorePrompt(query, text)));
        return new LlmReranker(scorer, multiplier, minScore);
    }

    @Bean
    @ConditionalOnExpression("${app.rag.rerank.enabled:false} and '${app.rag.rerank.type:llm}'.equals('jina')")
    Reranker jinaReranker(
            @Value("${app.rag.rerank.jina.api-key:${JINA_API_KEY:}}") String apiKey,
            @Value("${app.rag.rerank.jina.model-name:jina-reranker-v2-base-multilingual}") String modelName,
            @Value("${app.rag.rerank.candidate-multiplier:3}") int multiplier,
            @Value("${app.rag.rerank.min-score:0.0}") double minScore) {
        log.info("RAG rerank: jina enabled model={} (candidate x{}, min-score={})", modelName, multiplier, minScore);
        ScoringModel scoringModel = JinaScoringModel.builder()
                .apiKey(apiKey)
                .modelName(modelName)
                .build();
        return new JinaReranker(scoringModel, multiplier, minScore);
    }

    @Bean
    @ConditionalOnExpression("${app.rag.rerank.enabled:false} and '${app.rag.rerank.type:llm}'.equals('bailian')")
    Reranker bailianReranker(
            RestTemplateBuilder restTemplateBuilder,
            @Value("${app.rag.rerank.nexus-bindings:}") String bindings,
            @Value("${app.rag.rerank.nexus-base-url:}") String nexusUrl,
            @Value("${app.rag.rerank.bailian.base-url:}") String baseUrl,
            @Value("${app.rag.rerank.bailian.api-key:}") String apiKey,
            @Value("${app.rag.rerank.bailian.model-name:qwen3-rerank}") String modelName,
            @Value("${app.rag.rerank.bailian.instruct:Given a user question, retrieve passages that directly answer it.}") String instruct,
            @Value("${app.rag.rerank.bailian.timeout:30s}") String timeout,
            @Value("${app.rag.rerank.bailian.max-documents:500}") int maxDocuments,
            @Value("${app.rag.rerank.candidate-multiplier:3}") int multiplier,
            @Value("${app.rag.rerank.min-score:0.0}") double minScore) {
        log.info("RAG rerank: bailian enabled model={} (candidate x{}, min-score={}, max-documents={})",
                modelName, multiplier, minScore, maxDocuments);
        BailianRerankClient client = new HttpBailianRerankClient(
                restTemplateBuilder, bindings.isBlank() ? baseUrl : com.lrj.platform.security.NexusProjects.endpoint(nexusUrl),
                apiKey, modelName, instruct, parseDuration(timeout),
                bindings.isBlank() ? null : new com.lrj.platform.security.NexusProjects(bindings));
        return new BailianReranker(client, multiplier, minScore, maxDocuments);
    }

    /** LLM 打分提示：只输出 0..1 的一个小数表示相关性。 */
    static String scorePrompt(String query, String text) {
        return """
                你是相关性判官。给定[问题]与[文档片段]，只输出一个 0 到 1 之间的小数，表示该片段回答该问题的相关性，
                1 表示高度相关、0 表示完全无关。除这个小数外不要输出任何其它字符。

                [问题]
                %s

                [文档片段]
                %s
                """.formatted(query, text);
    }

    /** 从模型输出里解析首个 0..1 小数；解析失败返回 0。 */
    static double parseScore(String modelOutput) {
        if (modelOutput == null) {
            return 0.0;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?<!\\d)(0(?:\\.\\d+)?|1(?:\\.0+)?)").matcher(modelOutput.trim());
        if (m.find()) {
            try {
                double v = Double.parseDouble(m.group(1));
                return Math.max(0.0, Math.min(1.0, v));
            } catch (NumberFormatException ignored) {
                return 0.0;
            }
        }
        return 0.0;
    }

    private static Duration parseDuration(String value) {
        return DurationStyle.detectAndParse(value);
    }
}
