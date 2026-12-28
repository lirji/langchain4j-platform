package com.lrj.platform.protocol.knowledge;

/**
 * knowledge-service RAG 检索的查询请求（跨服务 DTO）。
 * 承载 {@code query} 查询词、{@code topK} 返回条数、{@code minScore} 相关度阈值与 {@code category} 类目过滤，
 * 其应答见 {@link KnowledgeQueryReply}。
 */
public record KnowledgeQueryRequest(String query, Integer topK, Double minScore, String category,
                                    java.util.List<String> documentIds,
                                    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                    String entryDocumentId,
                                    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                    Boolean includeContext) {
    /** 默认不请求父文，兼容既有检索及链接调用。 */
    public KnowledgeQueryRequest(String query, Integer topK, Double minScore, String category,
                                 java.util.List<String> documentIds, String entryDocumentId) {
        this(query,topK,minScore,category,documentIds,entryDocumentId,null);
    }
    /** 指定入口时只允许在显式文档集合内沿引用多检索一跳。 */
    public KnowledgeQueryRequest(String query, Integer topK, Double minScore, String category,
                                 java.util.List<String> documentIds) {
        this(query, topK, minScore, category, documentIds, null);
    }
    /** 未传集合时保持全库检索。 */
    public KnowledgeQueryRequest(String query, Integer topK, Double minScore, String category) {
        this(query, topK, minScore, category, null);
    }
}
