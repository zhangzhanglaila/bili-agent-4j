package com.agent4j.bilibili.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 检索结果重排序服务。
 * 使用嵌入向量余弦相似度对初检结果进行精排，并支持 MMR 多样性重排与近似去重；
 * 输出 score = 1 - cosine（越小越相关），与前端/下游约定保持一致。
 */
@Service
public class RerankerService {

    private final LocalEmbeddingService embeddingService;
    private final double mmrLambda;
    private final double similarityThreshold;

    /**
     * 创建重排序服务（默认纯相关性排序，关闭 MMR）。
     *
     * @param embeddingService 本地嵌入服务
     */
    public RerankerService(LocalEmbeddingService embeddingService) {
        this(embeddingService, 1.0, 1.0);
    }

    /**
     * 创建带 MMR 参数的重排序服务。
     *
     * @param embeddingService   本地嵌入服务
     * @param mmrLambda          相关性/多样性权衡系数，1.0 表示纯相关性排序
     * @param similarityThreshold 与已选结果余弦相似度超过该阈值时视为近似重复跳过，1.0 表示不去重
     */
    public RerankerService(LocalEmbeddingService embeddingService, double mmrLambda, double similarityThreshold) {
        this.embeddingService = embeddingService;
        this.mmrLambda = Math.max(0.0, Math.min(1.0, mmrLambda));
        this.similarityThreshold = Math.max(0.0, Math.min(1.0, similarityThreshold));
    }

    /**
     * 对文档列表进行重排序。
     * 计算 query 与每个 document 的嵌入余弦相似度，按相似度降序返回 top-k（可选 MMR）。
     *
     * @param query     查询文本
     * @param documents 候选文档列表，每项需含 "text" 键
     * @param topK      返回数量上限
     * @return 重排序后的文档列表（score = 1 - cosine）
     */
    public List<Map<String, Object>> rerank(String query, List<Map<String, Object>> documents, int topK) {
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        int size = Math.max(1, topK);
        if (query == null || query.isBlank() || documents.size() <= 1) {
            return documents.subList(0, Math.min(size, documents.size()));
        }
        try {
            List<Double> queryVector = embeddingService.embedQuery(query);
            List<Candidate> candidates = new ArrayList<>();
            for (Map<String, Object> doc : documents) {
                String text = String.valueOf(doc.getOrDefault("text", ""));
                List<Double> docVector = embeddingService.embedQuery(text);
                double similarity = embeddingService.cosineSimilarity(queryVector, docVector);
                candidates.add(new Candidate(new LinkedHashMap<>(doc), similarity, docVector));
            }
            List<Candidate> ordered;
            if (mmrLambda >= 0.999 || candidates.size() <= size) {
                ordered = new ArrayList<>(candidates);
                ordered.sort(Comparator.comparingDouble((Candidate item) -> -item.similarity));
                if (ordered.size() > size) {
                    ordered = new ArrayList<>(ordered.subList(0, size));
                }
            } else {
                ordered = mmrSelect(candidates, size);
            }
            List<Map<String, Object>> results = new ArrayList<>();
            for (Candidate candidate : ordered) {
                Map<String, Object> enriched = new LinkedHashMap<>(candidate.doc);
                enriched.put("rerank_score", candidate.similarity);
                double score = Math.max(0.0, Math.min(1.0, 1.0 - candidate.similarity));
                enriched.put("score", Math.round(score * 1_000_000.0) / 1_000_000.0);
                results.add(enriched);
            }
            return results;
        } catch (Exception exception) {
            return documents.subList(0, Math.min(size, documents.size()));
        }
    }

    /**
     * 最大边际相关性（MMR）选择：在相关性与多样性之间取平衡，并跳过近似重复项。
     *
     * @param candidates 候选集合
     * @param topK       返回数量上限
     * @return 选择后的候选列表
     */
    private List<Candidate> mmrSelect(List<Candidate> candidates, int topK) {
        List<Candidate> selected = new ArrayList<>();
        List<Candidate> remaining = new ArrayList<>(candidates);
        while (!remaining.isEmpty() && selected.size() < topK) {
            int bestIndex = -1;
            double bestValue = Double.NEGATIVE_INFINITY;
            for (int index = 0; index < remaining.size(); index++) {
                Candidate candidate = remaining.get(index);
                double maxSimToSelected = 0.0;
                for (Candidate chosen : selected) {
                    double similarity = embeddingService.cosineSimilarity(candidate.vector, chosen.vector);
                    if (similarity > maxSimToSelected) {
                        maxSimToSelected = similarity;
                    }
                }
                if (!selected.isEmpty() && maxSimToSelected >= similarityThreshold) {
                    continue;
                }
                double value = mmrLambda * candidate.similarity - (1.0 - mmrLambda) * maxSimToSelected;
                if (value > bestValue) {
                    bestValue = value;
                    bestIndex = index;
                }
            }
            if (bestIndex < 0) {
                break;
            }
            selected.add(remaining.remove(bestIndex));
        }
        if (selected.size() < topK) {
            remaining.sort(Comparator.comparingDouble((Candidate item) -> -item.similarity));
            int needed = topK - selected.size();
            selected.addAll(remaining.subList(0, Math.min(needed, remaining.size())));
        }
        return selected;
    }

    private record Candidate(Map<String, Object> doc, double similarity, List<Double> vector) {
    }
}
