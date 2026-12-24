package com.agent4j.bilibili.service;

import com.agent4j.bilibili.util.TextUtils;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * 参考视频服务。
 * 从市场快照、当前视频相关推荐、同类 UP 视频与相关搜索结果中召回候选，
 * 使用 {@link ReferenceRankingService} 的数据驱动综合评分进行筛选与排序。
 */
@Service
public class ReferenceVideoService {

    private static final Pattern REAL_BVID = Pattern.compile("BV[0-9A-Za-z]{10}", Pattern.CASE_INSENSITIVE);
    private static final int VIEW_FLOOR = 100000;
    private static final int SOFT_VIEW_FLOOR = 50000;

    private final BilibiliHttpSupport httpSupport;
    private final ReferenceRankingService rankingService;

    /**
     * 创建参考视频服务。
     *
     * @param httpSupport    B 站请求支持组件
     * @param rankingService 参考视频排序服务
     */
    public ReferenceVideoService(BilibiliHttpSupport httpSupport, ReferenceRankingService rankingService) {
        this.httpSupport = httpSupport;
        this.rankingService = rankingService;
    }

    /**
     * 构建参考视频查询文本。
     *
     * @param resolved  当前视频解析结果
     * @param extraText 额外补充文本
     * @return 合并后的查询文本
     */
    public String buildReferenceQueryText(Map<String, Object> resolved, String extraText) {
        return rankingService.buildReferenceQueryText(resolved, extraText);
    }

    /**
     * 从市场快照中筛选参考视频。
     *
     * @param marketSnapshot 市场样本快照
     * @param excludeBvid    需要排除的 BV 号
     * @param queryText      查询文本
     * @param resolved       当前视频解析结果
     * @return 参考视频列表
     */
    public List<Map<String, Object>> buildReferenceVideosFromMarketSnapshot(
            Map<String, Object> marketSnapshot,
            String excludeBvid,
            String queryText,
            Map<String, Object> resolved
    ) {
        Map<String, Object> snapshot = marketSnapshot == null ? Map.of() : marketSnapshot;
        Map<String, Object> target = resolved == null ? Map.of() : resolved;
        boolean strictRelatedOnly = rankingService.hasStrictReferenceSignal(target, queryText);
        String targetPartition = !TextUtils.safeString(target.get("partition")).trim().isEmpty()
                ? TextUtils.safeString(target.get("partition")).trim()
                : TextUtils.safeString(snapshot.get("partition")).trim();
        String targetPartitionLabel = !TextUtils.safeString(target.get("partition_label")).trim().isEmpty()
                ? TextUtils.safeString(target.get("partition_label")).trim()
                : TextUtils.safeString(snapshot.get("partition_label")).trim();

        List<RankedEntry> entries = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        String[][] groups = {
                {"peer_samples", "1.0"}, {"hot_board", "0.5"}, {"partition_samples", "0.0"}
        };
        for (String[] group : groups) {
            List<Map<String, Object>> items = readItems(snapshot.get(group[0]));
            double sourceBonus = Double.parseDouble(group[1]);
            for (Map<String, Object> item : items) {
                String bvid = TextUtils.safeString(item.get("bvid")).trim();
                String url = TextUtils.safeString(item.get("url")).trim();
                if (excludeBvid != null && !excludeBvid.isBlank() && bvid.equalsIgnoreCase(excludeBvid.trim())) {
                    continue;
                }
                String title = TextUtils.safeString(item.get("title")).trim();
                if (title.isEmpty() && url.isEmpty()) {
                    continue;
                }
                if (!url.isEmpty() && seen.contains(url)) {
                    continue;
                }
                if (!bvid.isEmpty() && !REAL_BVID.matcher(bvid).matches()) {
                    continue;
                }
                Map<String, Object> candidate = new LinkedHashMap<>();
                candidate.put("title", title);
                candidate.put("url", url.isEmpty() ? "https://www.bilibili.com/video/" + bvid : url);
                candidate.put("author", item.getOrDefault("author", ""));
                candidate.put("cover", item.getOrDefault("cover", ""));
                candidate.put("view", TextUtils.safeInt(item.get("view")));
                candidate.put("like", item.containsKey("like") ? TextUtils.safeInt(item.get("like")) : null);
                candidate.put("like_rate", TextUtils.safeDouble(item.get("like_rate")));
                candidate.put("favorite", item.getOrDefault("favorite", 0));
                candidate.put("coin", item.getOrDefault("coin", 0));
                candidate.put("reply", item.getOrDefault("reply", 0));
                candidate.put("share", item.getOrDefault("share", 0));
                candidate.put("mid", item.getOrDefault("mid", 0));
                candidate.put("source", item.getOrDefault("source", ""));
                candidate.put("bvid", bvid);
                candidate.put("partition", !TextUtils.safeString(item.get("partition")).trim().isEmpty()
                        ? TextUtils.safeString(item.get("partition")).trim() : targetPartition);
                candidate.put("partition_label", !TextUtils.safeString(item.get("partition_label")).trim().isEmpty()
                        ? TextUtils.safeString(item.get("partition_label")).trim() : targetPartitionLabel);
                candidate.put("topic", buildTopic(title.isEmpty() ? url : title));
                candidate.put("keywords", TextUtils.extractVideoKeywords(List.of(title.isEmpty() ? url : title)));
                ReferenceRankingService.Evaluation evaluation = rankingService.evaluateCandidate(candidate, queryText, target);
                if (strictRelatedOnly && !evaluation.related()) {
                    continue;
                }
                entries.add(new RankedEntry(candidate, evaluation, sourceBonus));
                if (!url.isEmpty()) {
                    seen.add(url);
                }
            }
        }
        entries.sort(Comparator
                .comparingInt((RankedEntry entry) -> entry.evaluation.related() ? 1 : 0)
                .thenComparingDouble(entry -> entry.evaluation.composite())
                .thenComparingDouble(entry -> entry.evaluation.relevance())
                .thenComparingDouble(entry -> entry.evaluation.engagement())
                .thenComparingInt(entry -> entry.evaluation.samePartition() ? 1 : 0)
                .thenComparingInt(entry -> entry.evaluation.sameUp() ? 1 : 0)
                .thenComparingInt(entry -> entry.evaluation.sameAuthor() ? 1 : 0)
                .thenComparingLong(entry -> TextUtils.safeLong(entry.item.get("view")))
                .thenComparingDouble(entry -> TextUtils.safeDouble(entry.item.get("competition_score")) * -1.0)
                .thenComparing(entry -> TextUtils.safeString(entry.item.get("title")))
                .thenComparingDouble(entry -> entry.sourceBonus)
                .reversed());

        List<Map<String, Object>> result = new ArrayList<>();
        for (RankedEntry entry : entries) {
            Map<String, Object> card = toCard(entry.item);
            if (!TextUtils.safeString(card.get("url")).isBlank()) {
                result.add(card);
            }
            if (result.size() >= 6) {
                break;
            }
        }
        return result;
    }

    /**
     * 从工具观察结果中提取参考视频。
     *
     * @param observations 工具观察列表
     * @param excludeBvid  需要排除的 BV 号
     * @param queryText    查询文本
     * @param resolved     当前视频解析结果
     * @return 参考视频列表
     */
    public List<Map<String, Object>> extractReferenceLinksFromToolObservations(
            List<Map<String, Object>> observations,
            String excludeBvid,
            String queryText,
            Map<String, Object> resolved
    ) {
        List<Map<String, Object>> sources = new ArrayList<>();
        List<String> queryParts = new ArrayList<>();
        queryParts.add(queryText == null ? "" : queryText);
        for (Map<String, Object> item : observations == null ? List.<Map<String, Object>>of() : observations) {
            Map<String, Object> observation = map(item.get("observation"));
            queryParts.add(rankingService.extractReferenceQueryFromObservation(observation));
            Map<String, Object> marketSnapshot = map(observation.get("market_snapshot"));
            if (!marketSnapshot.isEmpty()) {
                sources.addAll(readItems(marketSnapshot.get("peer_samples")));
                sources.addAll(readItems(marketSnapshot.get("partition_samples")));
                sources.addAll(readItems(marketSnapshot.get("hot_board")));
            }
            for (String key : List.of("hot_board", "peer_samples", "partition_samples")) {
                sources.addAll(readItems(observation.get(key)));
            }
        }
        String combinedQuery = queryParts.stream().filter(part -> part != null && !part.isBlank())
                .reduce((left, right) -> left + " " + right).orElse("");
        return selectReferenceVideos(sources, excludeBvid, 6, combinedQuery, resolved);
    }

    /**
     * 从候选样本中筛选最值得参考的视频。
     *
     * @param sources     候选视频列表
     * @param excludeBvid 需要排除的 BV 号
     * @param limit       返回数量上限
     * @param queryText   查询文本
     * @param resolved    当前视频解析结果
     * @return 排序后的参考视频列表
     */
    public List<Map<String, Object>> selectReferenceVideos(
            List<Map<String, Object>> sources,
            String excludeBvid,
            int limit,
            String queryText,
            Map<String, Object> resolved
    ) {
        Map<String, Object> target = resolved == null ? Map.of() : resolved;
        List<Map<String, Object>> combined = enrichReferenceSourcesWithSearch(sources, queryText, target);
        boolean strictRelatedOnly = rankingService.hasStrictReferenceSignal(target, queryText);

        List<RankedEntry> entries = new ArrayList<>();
        Set<String> candidateSeen = new LinkedHashSet<>();
        for (Map<String, Object> item : combined) {
            if (!isRealReferenceVideo(item)) {
                continue;
            }
            List<String> identityKeys = identityKeys(item);
            if (!identityKeys.isEmpty() && identityKeys.stream().anyMatch(candidateSeen::contains)) {
                continue;
            }
            candidateSeen.addAll(identityKeys);
            Map<String, Object> candidate = enrichReferenceVideoForDisplay(item);
            ReferenceRankingService.Evaluation evaluation = rankingService.evaluateCandidate(candidate, queryText, target);
            entries.add(new RankedEntry(candidate, evaluation, 0.0));
        }
        entries.sort(Comparator
                .comparingInt((RankedEntry entry) -> entry.evaluation.related() ? 1 : 0)
                .thenComparingDouble(entry -> entry.evaluation.composite())
                .thenComparingDouble(entry -> entry.evaluation.relevance())
                .thenComparingDouble(entry -> entry.evaluation.engagement())
                .thenComparingInt(entry -> entry.evaluation.samePartition() ? 1 : 0)
                .thenComparingInt(entry -> entry.evaluation.sameUp() ? 1 : 0)
                .thenComparingInt(entry -> entry.evaluation.sameAuthor() ? 1 : 0)
                .thenComparingLong(entry -> TextUtils.safeLong(entry.item.get("view")))
                .reversed());

        List<Map<String, Object>> strongPool = new ArrayList<>();
        List<Map<String, Object>> mediumPool = new ArrayList<>();
        List<Map<String, Object>> relatedPool = new ArrayList<>();
        List<Map<String, Object>> fallbackHighPool = new ArrayList<>();
        List<Map<String, Object>> fallbackPool = new ArrayList<>();
        for (RankedEntry entry : entries) {
            int view = TextUtils.safeInt(entry.item.get("view"));
            if (entry.evaluation.related()) {
                if (view >= VIEW_FLOOR) {
                    strongPool.add(entry.item);
                } else if (view >= SOFT_VIEW_FLOOR) {
                    mediumPool.add(entry.item);
                } else {
                    relatedPool.add(entry.item);
                }
            } else if (view >= SOFT_VIEW_FLOOR) {
                fallbackHighPool.add(entry.item);
            } else {
                fallbackPool.add(entry.item);
            }
        }
        List<List<Map<String, Object>>> pools = strictRelatedOnly
                ? List.of(strongPool, mediumPool, relatedPool)
                : List.of(strongPool, mediumPool, fallbackHighPool, relatedPool, fallbackPool);

        List<Map<String, Object>> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (List<Map<String, Object>> pool : pools) {
            for (Map<String, Object> item : pool) {
                if (appendCard(item, excludeBvid, limit, seen, result)) {
                    return result;
                }
            }
        }
        return result;
    }

    /**
     * 拼接当前视频的相关推荐与搜索结果，补充参考候选集。
     *
     * @param sources   原始候选列表
     * @param queryText 查询文本
     * @param resolved  当前视频解析结果
     * @return 补充后的候选列表
     */
    private List<Map<String, Object>> enrichReferenceSourcesWithSearch(
            List<Map<String, Object>> sources,
            String queryText,
            Map<String, Object> resolved
    ) {
        List<Map<String, Object>> combined = new ArrayList<>();
        if (resolved != null && !resolved.isEmpty()) {
            try {
                combined.addAll(fetchDirectRelatedReferenceVideos(TextUtils.safeString(resolved.get("bv_id")), 10));
            } catch (Exception ignored) {
            }
        }
        combined.addAll(sources == null ? List.<Map<String, Object>>of() : sources);
        boolean strictRelatedOnly = rankingService.hasStrictReferenceSignal(resolved, queryText);
        for (String query : rankingService.buildReferenceSearchQueries(queryText, resolved)) {
            try {
                combined.addAll(fetchSearchReferenceVideos(query, strictRelatedOnly ? 6 : 8));
            } catch (Exception ignored) {
            }
        }
        return combined;
    }

    private boolean appendCard(
            Map<String, Object> item,
            String excludeBvid,
            int limit,
            Set<String> seen,
            List<Map<String, Object>> result
    ) {
        Map<String, Object> candidate = enrichReferenceVideoForDisplay(item);
        String bvid = TextUtils.safeString(candidate.get("bvid")).trim();
        String url = TextUtils.safeString(candidate.get("url")).trim();
        List<String> keys = identityKeys(candidate);
        if (url.isEmpty() || keys.stream().anyMatch(seen::contains)) {
            return false;
        }
        if (excludeBvid != null && !excludeBvid.isBlank() && bvid.equalsIgnoreCase(excludeBvid.trim())) {
            return false;
        }
        if (!hasCompleteDisplayMetrics(candidate)) {
            return false;
        }
        seen.addAll(keys);
        result.add(toCard(candidate));
        return result.size() >= limit;
    }

    private List<String> identityKeys(Map<String, Object> item) {
        List<String> keys = new ArrayList<>();
        String bvid = TextUtils.safeString(item.get("bvid")).trim().toLowerCase(Locale.ROOT);
        String url = TextUtils.safeString(item.get("url")).trim();
        String canonicalUrl = url.split("\\?", 2)[0].split("#", 2)[0].replaceAll("/+$", "");
        if (!bvid.isEmpty()) {
            keys.add("bvid:" + bvid);
        }
        if (!canonicalUrl.isEmpty()) {
            keys.add("url:" + canonicalUrl);
        }
        return keys;
    }

    private boolean isRealReferenceVideo(Map<String, Object> item) {
        String bvid = TextUtils.safeString(item.get("bvid")).trim();
        String url = TextUtils.safeString(item.get("url")).trim();
        return !Boolean.TRUE.equals(item.get("estimated"))
                && !url.isBlank()
                && REAL_BVID.matcher(bvid).matches();
    }

    private boolean hasCompleteDisplayMetrics(Map<String, Object> item) {
        int view = TextUtils.safeInt(item.get("view"));
        if (view <= 0) {
            return false;
        }
        Object likeRaw = item.get("like");
        int like = TextUtils.safeInt(likeRaw);
        double likeRate = TextUtils.safeDouble(item.get("like_rate"));
        return likeRaw != null && (like > 0 || likeRate > 0.0);
    }

    /**
     * 为最终展示前的参考视频补齐播放、点赞和基础信息；失效占位详情不覆盖真实候选。
     *
     * @param item 候选条目
     * @return 补齐后的候选
     */
    private Map<String, Object> enrichReferenceVideoForDisplay(Map<String, Object> item) {
        Map<String, Object> enriched = new LinkedHashMap<>(item);
        int view = TextUtils.safeInt(enriched.get("view"));
        Object likeRaw = enriched.get("like");
        int like = TextUtils.safeInt(likeRaw);
        double likeRate = TextUtils.safeDouble(enriched.get("like_rate"));
        boolean needsMetrics = view <= 0 || likeRaw == null || (like <= 0 && likeRate <= 0.0);
        boolean needsCover = TextUtils.safeString(enriched.get("cover")).trim().isEmpty();
        if (!needsMetrics && !needsCover) {
            return enriched;
        }
        String bvid = TextUtils.safeString(enriched.get("bvid")).trim();
        if (!REAL_BVID.matcher(bvid).matches()) {
            return enriched;
        }
        try {
            JsonNode detailPayload = httpSupport.fetchJson(
                    "https://api.bilibili.com/x/web-interface/view?bvid=" + httpSupport.encode(bvid));
            Map<String, Object> info = detailPayload.path("data").isObject()
                    ? map(httpSupport.mapOf(detailPayload.path("data")))
                    : Map.of();
            if (info.isEmpty()) {
                return enriched;
            }
            Map<String, Object> stat = info.get("stat") instanceof Map<?, ?> statMap ? map(statMap) : Map.of();
            Map<String, Object> owner = info.get("owner") instanceof Map<?, ?> ownerMap ? map(ownerMap) : Map.of();
            String detailTitle = TextUtils.safeString(info.get("title")).trim();
            if (detailTitle.contains("视频去哪了") || detailTitle.contains("稿件不可见") || detailTitle.contains("已失效")) {
                return enriched;
            }
            int detailView = TextUtils.safeInt(stat.get("view"));
            if (detailView > 0) {
                enriched.put("view", detailView);
                enriched.put("like", TextUtils.safeInt(stat.get("like")));
                enriched.put("coin", TextUtils.safeInt(stat.get("coin")));
                enriched.put("favorite", TextUtils.safeInt(stat.get("favorite")));
                enriched.put("reply", TextUtils.safeInt(stat.get("reply")));
                enriched.put("share", TextUtils.safeInt(stat.get("share")));
                enriched.put("like_rate", TextUtils.safeInt(stat.get("like")) / (double) Math.max(detailView, 1));
            }
            if (!detailTitle.isEmpty()) {
                enriched.put("title", detailTitle);
            }
            String author = TextUtils.safeString(owner.get("name")).trim();
            if (!author.isEmpty()) {
                enriched.put("author", author);
            }
            if (owner.get("mid") != null) {
                enriched.put("mid", TextUtils.safeInt(owner.get("mid")));
            }
            String cover = TextUtils.safeString(info.get("pic")).trim();
            if (!cover.isEmpty()) {
                enriched.put("cover", cover);
            }
        } catch (Exception ignored) {
        }
        return enriched;
    }

    private Map<String, Object> toCard(Map<String, Object> item) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("title", item.getOrDefault("title", ""));
        card.put("url", item.getOrDefault("url", ""));
        card.put("author", item.getOrDefault("author", ""));
        card.put("cover", item.getOrDefault("cover", ""));
        card.put("view", TextUtils.safeInt(item.get("view")));
        card.put("like", item.get("like") == null ? null : TextUtils.safeInt(item.get("like")));
        card.put("like_rate", TextUtils.safeDouble(item.get("like_rate")));
        card.put("source", item.getOrDefault("source", ""));
        card.put("bvid", item.getOrDefault("bvid", ""));
        return card;
    }

    private String buildTopic(String title) {
        String value = title == null ? "" : title;
        value = value.replaceAll("[【\\[].*?[】\\]]", "");
        value = value.replaceAll("\\s+", " ").trim();
        value = value.replaceAll("^[\\-_| ]+|[\\-_| ]+$", "");
        return value.isBlank() ? "B站内容选题拆解" : value;
    }

    /**
     * 获取当前视频的相关推荐。
     *
     * @param bvid  当前视频 BV 号
     * @param limit 返回数量上限
     * @return 相关推荐列表
     */
    private List<Map<String, Object>> fetchDirectRelatedReferenceVideos(String bvid, int limit) {
        if (!REAL_BVID.matcher(bvid == null ? "" : bvid).matches()) {
            return List.of();
        }
        JsonNode payload = httpSupport.fetchJson("https://api.bilibili.com/x/web-interface/archive/related?bvid=" + httpSupport.encode(bvid));
        List<Map<String, Object>> result = new ArrayList<>();
        for (JsonNode item : payload.path("data")) {
            String candidateBvid = item.path("bvid").asText("");
            if (!REAL_BVID.matcher(candidateBvid).matches()) {
                continue;
            }
            JsonNode stat = item.path("stat");
            JsonNode owner = item.path("owner");
            int view = TextUtils.safeInt(stat.path("view").asText("0"));
            int like = TextUtils.safeInt(stat.path("like").asText("0"));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("bvid", candidateBvid);
            entry.put("title", httpSupport.stripHtml(item.path("title").asText("")));
            entry.put("author", httpSupport.stripHtml(owner.path("name").asText(item.path("owner_name").asText(""))));
            entry.put("cover", item.path("pic").asText(item.path("cover").asText("")));
            entry.put("mid", TextUtils.safeInt(owner.path("mid").asText("0")));
            entry.put("view", view);
            entry.put("like", like);
            entry.put("coin", TextUtils.safeInt(stat.path("coin").asText("0")));
            entry.put("favorite", TextUtils.safeInt(stat.path("favorite").asText("0")));
            entry.put("reply", TextUtils.safeInt(stat.path("reply").asText("0")));
            entry.put("share", TextUtils.safeInt(stat.path("share").asText("0")));
            entry.put("duration", TextUtils.safeInt(item.path("duration").asText("0")));
            entry.put("avg_view_duration", 0.0);
            entry.put("like_rate", like / (double) Math.max(view, 1));
            entry.put("completion_rate", 0.0);
            entry.put("competition_score", 0.0);
            entry.put("source", "当前视频相关推荐");
            entry.put("url", "https://www.bilibili.com/video/" + candidateBvid);
            entry.put("estimated", false);
            result.add(entry);
            if (result.size() >= limit) {
                break;
            }
        }
        return result;
    }

    /**
     * 根据关键词搜索参考视频。
     *
     * @param query 搜索词
     * @param limit 返回数量上限
     * @return 搜索结果列表
     */
    private List<Map<String, Object>> fetchSearchReferenceVideos(String query, int limit) {
        JsonNode payload = httpSupport.fetchJson(
                "https://api.bilibili.com/x/web-interface/search/type?search_type=video&order=click&page=1&page_size="
                        + Math.max(1, Math.min(limit, 20))
                        + "&keyword="
                        + httpSupport.encode(query)
        );
        List<Map<String, Object>> result = new ArrayList<>();
        for (JsonNode item : payload.path("data").path("result")) {
            String bvid = item.path("bvid").asText("");
            if (!REAL_BVID.matcher(bvid).matches()) {
                continue;
            }
            int view = TextUtils.safeMetricInt(item.path("play").asText("0"));
            String likeRaw = item.path("like").asText("");
            String likeText = likeRaw.isBlank() ? item.path("likes").asText("") : likeRaw;
            Integer like = likeText.isBlank() ? null : TextUtils.safeMetricInt(likeText);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("bvid", bvid);
            entry.put("title", httpSupport.stripHtml(item.path("title").asText("")));
            entry.put("author", httpSupport.stripHtml(item.path("author").asText("")));
            entry.put("cover", item.path("pic").asText(item.path("cover").asText("")));
            entry.put("mid", TextUtils.safeInt(item.path("mid").asText("0")));
            entry.put("view", view);
            entry.put("like", like);
            entry.put("coin", 0);
            entry.put("favorite", TextUtils.safeMetricInt(item.path("favorites").asText("0")));
            entry.put("reply", TextUtils.safeMetricInt(item.path("review").asText("0")));
            entry.put("share", 0);
            entry.put("duration", TextUtils.safeInt(item.path("duration").asText("0")));
            entry.put("avg_view_duration", 0.0);
            entry.put("like_rate", (like == null ? 0 : like) / (double) Math.max(view, 1));
            entry.put("completion_rate", 0.0);
            entry.put("competition_score", 0.0);
            entry.put("source", "相关搜索:" + query);
            entry.put("url", item.path("arcurl").asText("https://www.bilibili.com/video/" + bvid));
            entry.put("estimated", false);
            result.add(entry);
            if (result.size() >= limit) {
                break;
            }
        }
        return result;
    }

    /**
     * 将原始对象读取为条目列表。
     *
     * @param raw 原始值
     * @return 条目列表
     */
    private List<Map<String, Object>> readItems(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : list) {
            Map<String, Object> mapped = map(item);
            if (!mapped.isEmpty()) {
                result.add(mapped);
            }
        }
        return result;
    }

    /**
     * 将对象安全转换为 Map。
     *
     * @param value 原始值
     * @return 映射结果
     */
    private Map<String, Object> map(Object value) {
        if (value instanceof Map<?, ?> source) {
            Map<String, Object> result = new LinkedHashMap<>();
            source.forEach((key, item) -> result.put(String.valueOf(key), item));
            return result;
        }
        return new LinkedHashMap<>();
    }

    private record RankedEntry(Map<String, Object> item, ReferenceRankingService.Evaluation evaluation, double sourceBonus) {
    }
}
