package com.agent4j.bilibili.service;

import com.agent4j.bilibili.config.AppProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class SearchToolService {

    private final AppProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    /**
     * 创建搜索工具服务。
     *
     * @param properties 系统配置
     * @param objectMapper JSON 映射器
     */
    public SearchToolService(AppProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(12))
                .build();
    }

    /**
     * 搜索网页，Tavily 优先，SerpAPI 备选，自动降级。
     *
     * @param query 搜索关键词
     * @param limit 返回结果数量上限
     * @return 搜索结果
     */
    public Map<String, Object> search(String query, int limit) {
        String cleanQuery = stringValue(query);
        if (cleanQuery.isBlank()) {
            return Map.of("query", cleanQuery, "results", List.of(), "warning", "empty_query");
        }
        int size = Math.max(1, Math.min(limit <= 0 ? 5 : limit, 10));

        /* 尝试 Tavily（优先） */
        String tavilyKey = stringValue(properties.getTavilyApiKey());
        if (!tavilyKey.isBlank()) {
            Map<String, Object> tavilyResult = searchWithTavily(cleanQuery, size, tavilyKey);
            if (!isError(tavilyResult)) {
                return tavilyResult;
            }
        }

        /* 尝试 SerpAPI（备选） */
        String serpApiKey = stringValue(properties.getSerpapiApiKey());
        if (!serpApiKey.isBlank()) {
            return searchWithSerpApi(cleanQuery, size, serpApiKey);
        }

        return Map.of("query", cleanQuery, "results", List.of(), "warning", "missing_web_search_api_key");
    }

    /**
     * 使用 Tavily 搜索。
     */
    private Map<String, Object> searchWithTavily(String query, int limit, String apiKey) {
        try {
            String jsonBody = objectMapper.writeValueAsString(Map.of(
                    "query", query,
                    "topic", "general",
                    "search_depth", "advanced",
                    "max_results", limit,
                    "include_answer", false,
                    "include_raw_content", false
            ));
            HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.tavily.com/search"))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .build();
            String body = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).body();
            JsonNode payload = objectMapper.readTree(body);
            List<Map<String, String>> results = new ArrayList<>();
            for (JsonNode item : payload.path("results")) {
                if (results.size() >= limit) break;
                Map<String, String> result = new LinkedHashMap<>();
                result.put("title", item.path("title").asText(""));
                result.put("link", item.path("url").asText(""));
                result.put("snippet", item.path("content").asText(""));
                results.add(result);
            }
            return Map.of("query", query, "results", results, "provider", "tavily");
        } catch (Exception exception) {
            return Map.of("query", query, "results", List.of(), "error", "tavily: " + exception.getMessage());
        }
    }

    /**
     * 使用 SerpAPI 搜索 Google。
     */
    private Map<String, Object> searchWithSerpApi(String query, int limit, String apiKey) {
        String url = "https://serpapi.com/search.json?engine=google"
                + "&q=" + encode(query)
                + "&api_key=" + encode(apiKey)
                + "&num=" + limit
                + "&hl=zh-cn&gl=cn";
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .GET()
                    .build();
            String body = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).body();
            JsonNode payload = objectMapper.readTree(body);
            List<Map<String, String>> results = new ArrayList<>();
            for (JsonNode item : payload.path("organic_results")) {
                if (results.size() >= limit) break;
                Map<String, String> result = new LinkedHashMap<>();
                result.put("title", item.path("title").asText(""));
                result.put("link", item.path("link").asText(""));
                result.put("snippet", item.path("snippet").asText(""));
                results.add(result);
            }
            return Map.of("query", query, "results", results, "provider", "serpapi");
        } catch (Exception exception) {
            return Map.of("query", query, "results", List.of(), "error", "serpapi: " + exception.getMessage());
        }
    }

    private boolean isError(Map<String, Object> result) {
        return result.containsKey("error") || result.containsKey("warning");
    }

    /**
     * 对字符串进行 URL 编码。
     *
     * @param value 原始字符串
     * @return 编码后的字符串
     */
    private String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    /**
     * 安全转换为字符串并去除首尾空白。
     *
     * @param value 原始值
     * @return 字符串结果
     */
    private String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}
