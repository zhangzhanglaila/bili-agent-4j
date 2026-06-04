package com.agent4j.bilibili.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Logger;
import org.springframework.stereotype.Service;

/**
 * 性能指标监控服务。
 * 跟踪各模块各路径的延迟分布、成功率和错误类型，支持 P50/P95 百分位计算。
 */
@Service
public class MetricsService {

    private static final Logger logger = Logger.getLogger("agent4j.metrics");
    private static final int MAX_SAMPLES = 500;

    private final ReentrantLock lock = new ReentrantLock();
    private final ConcurrentHashMap<String, List<Double>> latencySamples = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> successCounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> failureCounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Map<String, Long>> errorTypes = new ConcurrentHashMap<>();

    /**
     * 记录一次调用的性能数据。
     *
     * @param module    模块名称（module_create / module_analyze / chat）
     * @param path      路径类型（direct / fast / agent / rules）
     * @param latencyMs 延迟毫秒
     * @param success   是否成功
     * @param errorType 错误类型（失败时）
     */
    public void record(String module, String path, double latencyMs, boolean success, String errorType) {
        String key = module + ":" + path;
        lock.lock();
        try {
            latencySamples.computeIfAbsent(key, k -> new ArrayList<>()).add(latencyMs);
            List<Double> samples = latencySamples.get(key);
            if (samples.size() > MAX_SAMPLES) {
                samples.subList(0, samples.size() - MAX_SAMPLES).clear();
            }
            if (success) {
                successCounts.merge(key, 1L, Long::sum);
            } else {
                failureCounts.merge(key, 1L, Long::sum);
                if (errorType != null && !errorType.isBlank()) {
                    errorTypes.computeIfAbsent(key, k -> new ConcurrentHashMap<>()).merge(errorType, 1L, Long::sum);
                }
            }
        } finally {
            lock.unlock();
        }
        logger.fine(String.format("[PERF] %s/%s latency=%.0fms success=%s", module, path, latencyMs, success));
    }

    /**
     * 计算 P50（中位数）。
     *
     * @param samples 延迟样本
     * @return P50 值
     */
    public double p50(List<Double> samples) {
        if (samples == null || samples.isEmpty()) return 0.0;
        List<Double> sorted = new ArrayList<>(samples);
        Collections.sort(sorted);
        return sorted.get(sorted.size() / 2);
    }

    /**
     * 计算 P95。
     *
     * @param samples 延迟样本
     * @return P95 值
     */
    public double p95(List<Double> samples) {
        if (samples == null || samples.isEmpty()) return 0.0;
        List<Double> sorted = new ArrayList<>(samples);
        Collections.sort(sorted);
        int index = Math.min((int) (sorted.size() * 0.95), sorted.size() - 1);
        return sorted.get(index);
    }

    /**
     * 获取指定模块和路径的统计数据。
     *
     * @param module 模块名称
     * @param path   路径类型
     * @return 统计结果
     */
    public Map<String, Object> statsFor(String module, String path) {
        String key = module + ":" + path;
        long success = successCounts.getOrDefault(key, 0L);
        long failure = failureCounts.getOrDefault(key, 0L);
        long total = success + failure;
        List<Double> samples = latencySamples.getOrDefault(key, List.of());

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("module", module);
        stats.put("path", path);
        stats.put("count", samples.size());
        stats.put("total_calls", total);
        stats.put("success_rate", total > 0 ? Math.round(success * 10000.0 / total) / 100.0 : 0.0);
        stats.put("p50_ms", Math.round(p50(samples)));
        stats.put("p95_ms", Math.round(p95(samples)));
        stats.put("error_types", errorTypes.getOrDefault(key, Map.of()));
        return stats;
    }

    /**
     * 获取所有模块和路径的汇总表。
     *
     * @return 统计列表
     */
    public List<Map<String, Object>> summaryTable() {
        Set<String> allKeys = new java.util.HashSet<>();
        allKeys.addAll(latencySamples.keySet());
        allKeys.addAll(successCounts.keySet());
        allKeys.addAll(failureCounts.keySet());

        List<Map<String, Object>> table = new ArrayList<>();
        for (String key : allKeys) {
            String[] parts = key.split(":", 2);
            String module = parts.length > 0 ? parts[0] : "unknown";
            String path = parts.length > 1 ? parts[1] : "unknown";
            table.add(statsFor(module, path));
        }
        table.sort(Comparator.comparing(item -> String.valueOf(item.get("module")) + ":" + item.get("path")));
        return table;
    }

    /**
     * 重置所有指标数据。
     */
    public void reset() {
        lock.lock();
        try {
            latencySamples.clear();
            successCounts.clear();
            failureCounts.clear();
            errorTypes.clear();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 自动记录延迟的可关闭计时块。
     * 支持 try-with-resources 语法。
     */
    public class TimedBlock implements AutoCloseable {
        private final String module;
        private final String path;
        private final long startTime;
        private boolean success = true;
        private String errorType = "";

        public TimedBlock(String module, String path) {
            this.module = module;
            this.path = path;
            this.startTime = System.currentTimeMillis();
        }

        public void setError(String errorType) {
            this.success = false;
            this.errorType = errorType;
        }

        @Override
        public void close() {
            double latencyMs = System.currentTimeMillis() - startTime;
            record(module, path, latencyMs, success, errorType);
        }
    }

    /**
     * 创建一个计时块。
     *
     * @param module 模块名称
     * @param path   路径类型
     * @return 计时块实例
     */
    public TimedBlock timed(String module, String path) {
        return new TimedBlock(module, path);
    }
}
