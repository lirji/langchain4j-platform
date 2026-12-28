package com.lrj.platform.knowledge.graph.mapper;

/** 代次专用边，只映射摘要，不在表中保存原文或实体明文。 */
public record GraphEdgeRow(String edgeId,String sourceKey,String subjectKey,String relationKey,String objectKey) {}
