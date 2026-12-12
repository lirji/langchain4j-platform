# Elasticsearch + 中文分析器（analysis-smartcn），供 es-hybrid-rerank 全文混排使用。
# 集群保持 8.15.3，knowledge-service 客户端版本见根 pom.xml。
FROM docker.elastic.co/elasticsearch/elasticsearch:8.15.3
RUN bin/elasticsearch-plugin install --batch analysis-smartcn
