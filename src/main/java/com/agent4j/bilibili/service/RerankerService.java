package com.agent4j.bilibili.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 检索结果重排序服务。
 * 使用嵌入向量余弦相似度对初检结果进行精排，提升检索精度。
 */
@Service
public class RerankerService {

    private final LocalEmbeddingService embeddingService;

    /**
     * 创建重排序服务。
     *
     * @param embeddingService 本地嵌入服务
     */
    public RerankerService(LocalEmbeddingService embeddingService) {
        this.embeddingService = embeddingService;
    }

    /**
     * 对文档列表进行重排序。
     * 计算 query 与每个 document 的嵌入余弦相似度，按相似度降序返回 top-k。
     *
     * @param query     查询文本
     * @param documents 候选文档列表，每项需含 "text" 键
     * @param topK      返回数量上限
     * @return 重排序后的文档列表
     */
    public List<Map<String, Object>> rerank(String query, List<Map<String, Object>> documents, int topK) {
        if (documents == null || documents.isEmpty() || query == null || query.isBlank()) {
            return documents == null ? List.of() : documents.subList(0, Math.min(topK, documents.size()));
        }
        try {
            List<Double> queryVector = embeddingService.embedQuery(query);
            List<Map<String, Object>> scored = new ArrayList<>();
            for (Map<String, Object> doc : documents) {
                String text = String.valueOf(doc.getOrDefault("text", ""));
                List<Double> docVector = embeddingService.embedQuery(text);
                double similarity = embeddingService.cosineSimilarity(queryVector, docVector);
                Map<String, Object> entry = new LinkedHashMap<>(doc);
                entry.put("rerank_score", similarity);
                scored.add(entry);
            }
            scored.sort(Comparator.comparingDouble(item -> -((Number) item.get("rerank_score")).doubleValue()));
            return scored.subList(0, Math.min(topK, scored.size()));
        } catch (Exception exception) {
            return documents.subList(0, Math.min(topK, documents.size()));
        }
    }
}
