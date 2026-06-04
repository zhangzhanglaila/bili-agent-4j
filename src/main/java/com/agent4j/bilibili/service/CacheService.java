package com.agent4j.bilibili.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Formatter;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * TTL 内存缓存服务。
 * 为 LLM 响应提供基于过期时间的缓存，减少重复调用。
 * 支持视频分析、创作者简报、聊天三类独立缓存实例。
 */
@Service
public class CacheService {

    private static final Pattern BV_PATTERN = Pattern.compile("BV[0-9A-Za-z]{10}");

    /** 视频分析缓存：128 条，10 分钟 TTL */
    private final TtlCache videoCache = new TtlCache(128, 600);
    /** 创作者简报缓存：128 条，5 分钟 TTL */
    private final TtlCache creatorCache = new TtlCache(128, 300);
    /** 聊天缓存：256 条，1 分钟 TTL */
    private final TtlCache chatCache = new TtlCache(256, 60);

    /**
     * 获取视频分析缓存。
     *
     * @return TTL 缓存实例
     */
    public TtlCache videoCache() {
        return videoCache;
    }

    /**
     * 获取创作者简报缓存。
     *
     * @return TTL 缓存实例
     */
    public TtlCache creatorCache() {
        return creatorCache;
    }

    /**
     * 获取聊天缓存。
     *
     * @return TTL 缓存实例
     */
    public TtlCache chatCache() {
        return chatCache;
    }

    /**
     * 构建视频分析缓存键。
     * 优先从 URL 中提取 BV 号作为键，否则使用 URL 哈希。
     *
     * @param url 视频 URL
     * @return 缓存键
     */
    public String videoCacheKey(String url) {
        java.util.regex.Matcher matcher = BV_PATTERN.matcher(url == null ? "" : url);
        if (matcher.find()) {
            return "video:" + matcher.group();
        }
        return "video:" + shortHash(url == null ? "" : url);
    }

    /**
     * 构建创作者简报缓存键。
     *
     * @param field     领域
     * @param direction 方向
     * @param idea      创意
     * @param partition 分区
     * @return 缓存键
     */
    public String creatorCacheKey(String field, String direction, String idea, String partition) {
        return "creator:" + shortHash(field + "|" + direction + "|" + idea + "|" + partition);
    }

    /**
     * 构建聊天缓存键。
     *
     * @param message 用户消息
     * @param context 创作上下文（direction, partition 等）
     * @return 缓存键
     */
    public String chatCacheKey(String message, Map<String, Object> context) {
        String direction = context == null ? "" : String.valueOf(context.getOrDefault("direction", ""));
        String partition = context == null ? "" : String.valueOf(context.getOrDefault("partition", ""));
        return "chat:" + shortHash(message) + ":" + shortHash(direction + "|" + partition);
    }

    /**
     * 获取所有缓存的汇总统计。
     *
     * @return 统计信息
     */
    public Map<String, Object> stats() {
        return Map.of(
                "video_cache", videoCache.stats(),
                "creator_cache", creatorCache.stats(),
                "chat_cache", chatCache.stats()
        );
    }

    /**
     * 清空所有缓存。
     */
    public void clearAll() {
        videoCache.clear();
        creatorCache.clear();
        chatCache.clear();
    }

    /**
     * 计算短哈希（前 16 位十六进制 SHA-256）。
     *
     * @param parts 待哈希的字符串
     * @return 短哈希字符串
     */
    private String shortHash(String parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(parts.toLowerCase().trim().getBytes(StandardCharsets.UTF_8));
            Formatter formatter = new Formatter();
            for (int i = 0; i < 8; i++) {
                formatter.format("%02x", digest[i]);
            }
            String result = formatter.toString();
            formatter.close();
            return result;
        } catch (Exception exception) {
            return String.valueOf(parts.hashCode());
        }
    }

    /**
     * TTL 内存缓存实现。
     * 线程安全，支持自动过期和容量淘汰。
     */
    public static class TtlCache {

        private final ConcurrentHashMap<String, CacheEntry> store = new ConcurrentHashMap<>();
        private final int maxSize;
        private final long defaultTtlMillis;
        private final ReentrantLock evictionLock = new ReentrantLock();

        /**
         * 创建 TTL 缓存。
         *
         * @param maxSize         最大条目数
         * @param defaultTtlSecs  默认 TTL 秒数
         */
        public TtlCache(int maxSize, long defaultTtlSecs) {
            this.maxSize = maxSize;
            this.defaultTtlMillis = defaultTtlSecs * 1000;
        }

        /**
         * 获取缓存值，过期则删除并返回空。
         *
         * @param key 缓存键
         * @return 缓存值
         */
        public Optional<Object> get(String key) {
            CacheEntry entry = store.get(key);
            if (entry == null) {
                return Optional.empty();
            }
            if (System.currentTimeMillis() > entry.expiresAt) {
                store.remove(key);
                return Optional.empty();
            }
            return Optional.of(entry.value);
        }

        /**
         * 设置缓存值。
         *
         * @param key        缓存键
         * @param value      缓存值
         * @param ttlSeconds TTL 秒数，0 则使用默认值
         */
        public void set(String key, Object value, long ttlSeconds) {
            long ttl = ttlSeconds > 0 ? ttlSeconds * 1000 : defaultTtlMillis;
            CacheEntry entry = new CacheEntry(value, System.currentTimeMillis() + ttl);
            store.put(key, entry);
            evictIfNeeded();
        }

        /**
         * 使用默认 TTL 设置缓存值。
         *
         * @param key   缓存键
         * @param value 缓存值
         */
        public void set(String key, Object value) {
            set(key, value, 0);
        }

        /**
         * 清空缓存。
         */
        public void clear() {
            store.clear();
        }

        /**
         * 返回缓存统计信息。
         *
         * @return 统计 map
         */
        public Map<String, Object> stats() {
            long now = System.currentTimeMillis();
            long active = store.values().stream().filter(e -> now <= e.expiresAt).count();
            long expired = store.size() - active;
            return Map.of(
                    "total_entries", store.size(),
                    "active", active,
                    "expired", expired,
                    "max_size", maxSize
            );
        }

        /**
         * 淘汰过期和超容条目。
         */
        private void evictIfNeeded() {
            if (store.size() <= maxSize) {
                return;
            }
            evictionLock.lock();
            try {
                long now = System.currentTimeMillis();
                store.entrySet().removeIf(entry -> now > entry.getValue().expiresAt);
                if (store.size() > maxSize) {
                    String oldestKey = store.entrySet().stream()
                            .min(Map.Entry.comparingByValue())
                            .map(Map.Entry::getKey)
                            .orElse(null);
                    if (oldestKey != null) {
                        store.remove(oldestKey);
                    }
                }
            } finally {
                evictionLock.unlock();
            }
        }

        /**
         * 缓存条目。
         */
        private record CacheEntry(Object value, long expiresAt) implements Comparable<CacheEntry> {
            @Override
            public int compareTo(CacheEntry other) {
                return Long.compare(this.expiresAt, other.expiresAt);
            }
        }
    }
}
