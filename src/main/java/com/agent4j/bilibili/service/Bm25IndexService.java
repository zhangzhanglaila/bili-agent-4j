package com.agent4j.bilibili.service;

import com.agent4j.bilibili.util.TextTokenizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.stereotype.Service;

/**
 * BM25 稀疏检索索引。
 * 使用 jieba 中文分词 + 英文数字分词实现关键词级别的文档检索，与向量检索互补；
 * 过滤停用词/单字，零分文档不进入候选集，支持元数据条件过滤。
 * 参数沿用经典 BM25 设定：k1=1.5, b=0.75。
 */
@Service
public class Bm25IndexService {

    private static final double K1 = 1.5;
    private static final double B = 0.75;

    private final ReentrantLock lock = new ReentrantLock();
    private final List<String> docIds = new ArrayList<>();
    private final List<String> docTexts = new ArrayList<>();
    private final List<Map<String, Object>> docMetadatas = new ArrayList<>();
    private final List<List<String>> tokenizedDocs = new ArrayList<>();
    private final List<Map<String, Integer>> docFreqs = new ArrayList<>();
    private final Map<String, Integer> globalDf = new HashMap<>();
    private int n;
    private double avgdl;

    /**
     * 对文本进行中英文分词（jieba 分词，过滤单字与停用词）。
     *
     * @param text 原始文本
     * @return 分词列表
     */
    private List<String> tokenize(String text) {
        return TextTokenizer.tokenize(text);
    }

    /**
     * 搜索与查询最相关的文档（支持元数据条件过滤）。
     *
     * @param query          查询文本
     * @param limit          返回数量上限
     * @param metadataFilter 元数据过滤条件，可为 null
     * @return 匹配结果列表，含 id/text/metadata/score
     */
    public List<Map<String, Object>> search(String query, int limit, Map<String, Object> metadataFilter) {
        List<String> queryTokens = tokenize(query);
        if (queryTokens.isEmpty()) {
            return List.of();
        }
        lock.lock();
        try {
            List<Map<String, Object>> results = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (metadataFilter != null && !metadataFilter.isEmpty()
                        && !matchesMetadata(docMetadatas.get(i), metadataFilter)) {
                    continue;
                }
                double score = score(queryTokens, i);
                if (score > 0) {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("id", docIds.get(i));
                    entry.put("text", docTexts.get(i));
                    entry.put("metadata", docMetadatas.get(i));
                    entry.put("score", score);
                    results.add(entry);
                }
            }
            results.sort(Comparator.comparingDouble(item -> -((Number) item.get("score")).doubleValue()));
            return results.subList(0, Math.min(limit, results.size()));
        } finally {
            lock.unlock();
        }
    }

    /**
     * 判断文档元数据是否满足过滤条件。
     *
     * @param metadata 文档元数据
     * @param filter   过滤条件
     * @return 是否匹配
     */
    private boolean matchesMetadata(Map<String, Object> metadata, Map<String, Object> filter) {
        Map<String, Object> meta = metadata == null ? Map.of() : metadata;
        for (Map.Entry<String, Object> entry : filter.entrySet()) {
            String expected = entry.getValue() == null ? "" : String.valueOf(entry.getValue());
            String actual = meta.get(entry.getKey()) == null ? "" : String.valueOf(meta.get(entry.getKey()));
            if (!expected.equals(actual)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 批量添加文档到 BM25 索引。
     *
     * @param ids       文档 ID 列表
     * @param texts     文档文本列表
     * @param metadatas 文档元数据列表，可为 null
     */
    public void addDocuments(List<String> ids, List<String> texts, List<Map<String, Object>> metadatas) {
        lock.lock();
        try {
            for (int i = 0; i < ids.size(); i++) {
                String id = ids.get(i);
                String text = texts.get(i);
                Map<String, Object> meta = metadatas != null && i < metadatas.size() ? metadatas.get(i) : Map.of();
                List<String> tokens = tokenize(text);
                Map<String, Integer> freq = new HashMap<>();
                for (String token : tokens) {
                    freq.merge(token, 1, Integer::sum);
                }
                docIds.add(id);
                docTexts.add(text);
                docMetadatas.add(meta);
                tokenizedDocs.add(tokens);
                docFreqs.add(freq);
                for (String uniqueToken : freq.keySet()) {
                    globalDf.merge(uniqueToken, 1, Integer::sum);
                }
            }
            n = docIds.size();
            avgdl = tokenizedDocs.stream().mapToInt(List::size).average().orElse(0.0);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 搜索与查询最相关的文档。
     *
     * @param query 查询文本
     * @param limit 返回数量上限
     * @return 匹配结果列表，含 id/text/metadata/score
     */
    public List<Map<String, Object>> search(String query, int limit) {
        return search(query, limit, null);
    }

    /**
     * 计算查询与指定文档的 BM25 分数。
     *
     * @param queryTokens 查询分词
     * @param docIdx      文档索引
     * @return BM25 分数
     */
    private double score(List<String> queryTokens, int docIdx) {
        Map<String, Integer> freq = docFreqs.get(docIdx);
        int docLen = tokenizedDocs.get(docIdx).size();
        double total = 0.0;
        for (String term : queryTokens) {
            Integer tf = freq.get(term);
            if (tf == null || tf == 0) {
                continue;
            }
            int df = globalDf.getOrDefault(term, 0);
            double idf = Math.log((n - df + 0.5) / (df + 0.5) + 1.0);
            double tfNorm = (tf * (K1 + 1)) / (tf + K1 * (1 - B + B * docLen / Math.max(avgdl, 1.0)));
            total += idf * tfNorm;
        }
        return total;
    }

    /**
     * 移除指定文档 ID 的所有分块。
     * 支持 chunk id 精确匹配、chunk id 前缀 {document_id}: 以及元数据 document_id 字段匹配。
     *
     * @param documentId 文档 ID
     * @return 移除的分块数量
     */
    public int removeByDocId(String documentId) {
        lock.lock();
        try {
            if (documentId == null || documentId.isEmpty()) {
                return 0;
            }
            List<Integer> keep = new ArrayList<>();
            for (int i = 0; i < docIds.size(); i++) {
                String did = docIds.get(i);
                Map<String, Object> meta = docMetadatas.get(i) == null ? Map.of() : docMetadatas.get(i);
                String metaDocId = meta.get("document_id") == null ? "" : String.valueOf(meta.get("document_id"));
                boolean same = did != null && (did.equals(documentId) || did.startsWith(documentId + ":"))
                        || metaDocId.equals(documentId);
                if (!same) {
                    keep.add(i);
                }
            }
            int removed = docIds.size() - keep.size();
            if (removed > 0) {
                rebuild(keep);
            }
            return removed;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 清空索引。
     */
    public void clear() {
        lock.lock();
        try {
            docIds.clear();
            docTexts.clear();
            docMetadatas.clear();
            tokenizedDocs.clear();
            docFreqs.clear();
            globalDf.clear();
            n = 0;
            avgdl = 0.0;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 重建索引，只保留指定索引位置的文档。
     *
     * @param indices 保留的文档索引
     */
    private void rebuild(List<Integer> indices) {
        List<String> newIds = new ArrayList<>();
        List<String> newTexts = new ArrayList<>();
        List<Map<String, Object>> newMetas = new ArrayList<>();
        List<List<String>> newTokenized = new ArrayList<>();
        List<Map<String, Integer>> newFreqs = new ArrayList<>();
        for (int i : indices) {
            newIds.add(docIds.get(i));
            newTexts.add(docTexts.get(i));
            newMetas.add(docMetadatas.get(i));
            newTokenized.add(tokenizedDocs.get(i));
            newFreqs.add(docFreqs.get(i));
        }
        docIds.clear();
        docIds.addAll(newIds);
        docTexts.clear();
        docTexts.addAll(newTexts);
        docMetadatas.clear();
        docMetadatas.addAll(newMetas);
        tokenizedDocs.clear();
        tokenizedDocs.addAll(newTokenized);
        docFreqs.clear();
        docFreqs.addAll(newFreqs);
        globalDf.clear();
        for (Map<String, Integer> freq : docFreqs) {
            for (String term : freq.keySet()) {
                globalDf.merge(term, 1, Integer::sum);
            }
        }
        n = docIds.size();
        avgdl = tokenizedDocs.stream().mapToInt(List::size).average().orElse(0.0);
    }

    /**
     * 获取当前索引文档数量。
     *
     * @return 文档数
     */
    public int size() {
        return n;
    }
}
