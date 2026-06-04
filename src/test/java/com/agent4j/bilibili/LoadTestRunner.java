package com.agent4j.bilibili;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 压测脚本。
 * 对 chat、analyze、create 三个端点发起并发请求，输出延迟和成功率统计。
 * 运行方式：java -cp target/classes:target/test-classes com.agent4j.bilibili.LoadTestRunner [--chat 50] [--analyze 10] [--create 10] [--concurrent 4]
 */
public class LoadTestRunner {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Random RNG = new Random(42);

    private static final List<String> SIMPLE_CHAT_MESSAGES = List.of(
            "帮我写一个视频标题", "怎么提高播放量", "B站什么时间段发视频好",
            "帮我分析一下这个方向", "给我3个选题", "视频标签怎么选",
            "封面怎么做吸引人", "新号怎么做起来", "怎么蹭热点",
            "视频时长多少合适", "要不要求三连", "怎么写视频简介",
            "什么内容容易火", "怎么提高完播率", "如何增加粉丝粘性",
            "视频节奏怎么把控", "开头怎么抓人", "结尾怎么引导关注",
            "投币有什么技巧", "怎么提高互动率"
    );

    private static final List<String> ANALYZE_URLS = List.of(
            "https://www.bilibili.com/video/BV1Demo411111"
    );

    private static final List<Map<String, String>> CREATE_INPUTS = List.of(
            Map.of("field", "AI", "direction", "AI工具教程", "idea", "用AI自动剪辑视频", "partition", "knowledge", "style", "干货"),
            Map.of("field", "生活", "direction", "日常vlog", "idea", "一个人做饭的一天", "partition", "life", "style", "治愈"),
            Map.of("field", "游戏", "direction", "游戏攻略", "idea", "原神新角色测评", "partition", "game", "style", "干货")
    );

    public static void main(String[] args) throws Exception {
        int chatCount = 20;
        int analyzeCount = 5;
        int createCount = 5;
        int concurrent = 4;
        String baseUrl = "http://localhost:8000";

        for (int i = 0; i < args.length - 1; i++) {
            switch (args[i]) {
                case "--chat" -> chatCount = Integer.parseInt(args[i + 1]);
                case "--analyze" -> analyzeCount = Integer.parseInt(args[i + 1]);
                case "--create" -> createCount = Integer.parseInt(args[i + 1]);
                case "--concurrent" -> concurrent = Integer.parseInt(args[i + 1]);
                case "--base-url" -> baseUrl = args[i + 1];
            }
        }

        System.out.println("=== BiliAgent Load Test ===");
        System.out.printf("Chat: %d, Analyze: %d, Create: %d, Concurrent: %d%n", chatCount, analyzeCount, createCount, concurrent);
        System.out.printf("Base URL: %s%n%n", baseUrl);

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
        ExecutorService executor = Executors.newFixedThreadPool(concurrent);
        List<CompletableFuture<Map<String, Object>>> futures = new ArrayList<>();

        /* Chat requests */
        for (int i = 0; i < chatCount; i++) {
            String msg = SIMPLE_CHAT_MESSAGES.get(i % SIMPLE_CHAT_MESSAGES.size());
            Map<String, Object> payload = Map.of("message", msg, "context", Map.of());
            futures.add(submitAsync(client, executor, baseUrl + "/api/chat", payload, "chat", i, chatCount));
        }

        /* Analyze requests */
        for (int i = 0; i < analyzeCount; i++) {
            String url = ANALYZE_URLS.get(i % ANALYZE_URLS.size());
            Map<String, Object> payload = Map.of("url", url);
            futures.add(submitAsync(client, executor, baseUrl + "/api/module-analyze", payload, "analyze", i, analyzeCount));
        }

        /* Create requests */
        for (int i = 0; i < createCount; i++) {
            Map<String, String> input = CREATE_INPUTS.get(i % CREATE_INPUTS.size());
            Map<String, Object> payload = new LinkedHashMap<>(input);
            futures.add(submitAsync(client, executor, baseUrl + "/api/module-create", payload, "create", i, createCount));
        }

        /* Collect results */
        List<Map<String, Object>> results = new ArrayList<>();
        for (CompletableFuture<Map<String, Object>> f : futures) {
            results.add(f.get(120, TimeUnit.SECONDS));
        }

        executor.shutdown();

        /* Print summary */
        System.out.println("\n=== Summary ===");
        long totalSuccess = results.stream().filter(r -> Boolean.TRUE.equals(r.get("success"))).count();
        double avgLatency = results.stream().mapToDouble(r -> ((Number) r.get("elapsed")).doubleValue()).average().orElse(0);
        System.out.printf("Total: %d, Success: %d (%.1f%%), Avg Latency: %.1fs%n",
                results.size(), totalSuccess, totalSuccess * 100.0 / results.size(), avgLatency);

        /* Per-endpoint stats */
        for (String endpoint : List.of("chat", "analyze", "create")) {
            List<Map<String, Object>> epResults = results.stream().filter(r -> endpoint.equals(r.get("endpoint"))).toList();
            if (epResults.isEmpty()) continue;
            long epSuccess = epResults.stream().filter(r -> Boolean.TRUE.equals(r.get("success"))).count();
            double epAvg = epResults.stream().mapToDouble(r -> ((Number) r.get("elapsed")).doubleValue()).average().orElse(0);
            System.out.printf("  %s: %d requests, %d success (%.1f%%), avg %.1fs%n",
                    endpoint, epResults.size(), epSuccess, epSuccess * 100.0 / epResults.size(), epAvg);
        }
    }

    private static CompletableFuture<Map<String, Object>> submitAsync(
            HttpClient client, ExecutorService executor, String url, Map<String, Object> payload, String endpoint, int idx, int total
    ) {
        return CompletableFuture.supplyAsync(() -> {
            long start = System.currentTimeMillis();
            boolean success = false;
            try {
                String json = MAPPER.writeValueAsString(payload);
                HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(90))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                success = response.statusCode() >= 200 && response.statusCode() < 300;
                double elapsed = (System.currentTimeMillis() - start) / 1000.0;
                System.out.printf("[%d/%d] %s %.1fs %s%n", idx + 1, total, endpoint, elapsed, success ? "OK" : "HTTP " + response.statusCode());
                return Map.<String, Object>of("endpoint", endpoint, "elapsed", elapsed, "success", success);
            } catch (Exception e) {
                double elapsed = (System.currentTimeMillis() - start) / 1000.0;
                System.out.printf("[%d/%d] %s %.1fs FAIL: %s%n", idx + 1, total, endpoint, elapsed, e.getMessage());
                return Map.<String, Object>of("endpoint", endpoint, "elapsed", elapsed, "success", false);
            }
        }, executor);
    }
}
