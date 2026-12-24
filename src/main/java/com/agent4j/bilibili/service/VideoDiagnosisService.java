package com.agent4j.bilibili.service;

import com.agent4j.bilibili.model.TopicIdea;
import com.agent4j.bilibili.model.VideoMetrics;
import com.agent4j.bilibili.util.TextTokenizer;
import com.agent4j.bilibili.util.TextUtils;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 数据驱动的视频诊断服务。
 * 将当前视频与同方向对标样本逐项分位对比（播放/点赞率/收藏率/评论率/转发率/投币率），
 * 输出优势、短板、同方向标杆为什么更好、标题特征差距与可执行改进动作；
 * 无足够对标样本时退回绝对指标阈值并明确标记为 absolute_fallback。
 * 同时提供热点/低表现分析结果的组装与默认性能归一化能力。
 */
@Service
public class VideoDiagnosisService {

    private static final List<String> CONFLICT_STYLE_TOKENS = List.of(
            "竟然", "居然", "结果", "反而", "却", "没想到", "本来", "原来", "终于",
            "第一次", "不是", "别再", "翻车", "崩溃", "反转", "对比", "差距", "原来如此"
    );
    private static final List<String> HOWTO_STYLE_TOKENS = List.of(
            "教程", "攻略", "方法", "技巧", "怎么", "如何", "为什么", "保姆级", "避坑",
            "指南", "入门", "实测", "测评", "开箱", "盘点", "清单"
    );
    private static final List<String> ANALYSIS_TOPIC_BAD_TAILS = List.of(
            "换成", "结果先出", "新版本", "连续更新", "三条", "系列版", "轻量更新", "切口测试", "起步版", "更清楚"
    );

    /** (key, label, weight, kind) */
    private record MetricSpec(String key, String label, double weight, String kind) {
    }

    private static final List<MetricSpec> METRIC_SPECS = List.of(
            new MetricSpec("view", "播放量", 0.30, "int"),
            new MetricSpec("like_rate", "点赞率", 0.20, "rate"),
            new MetricSpec("favorite_rate", "收藏率", 0.15, "rate"),
            new MetricSpec("reply_rate", "评论率", 0.15, "rate"),
            new MetricSpec("share_rate", "转发率", 0.10, "rate"),
            new MetricSpec("coin_rate", "投币率", 0.10, "rate")
    );

    private static final Map<String, String> ACTION_TEMPLATES = Map.of(
            "view", "点击率优先：把最有结果感的词或核心对象前置到标题前 10 个字，封面只保留一个主体 + 6-10 字文案；当前播放 {value}，同方向中位数 {median}，可先对标《{top_title}》的标题写法。",
            "like_rate", "提升共鸣：在核心结论处给出明确态度句，结尾用一句话收束观点；当前点赞率 {value}，目标先追到同方向中位数 {median}。",
            "favorite_rate", "提升收藏率：把内容做成可反复查看的清单/步骤/对比结论，并在开头说明值得先收藏；当前收藏率 {value}，同方向中位数 {median}。",
            "reply_rate", "提升评论率：结尾抛一个低门槛的二选一、站队题或可补充的观点缺口；当前评论率 {value}，同方向中位数 {median}。",
            "share_rate", "提升转发率：强化「转给朋友看」的场景（避坑、反差结论、共识表达）；当前转发率 {value}，同方向中位数 {median}。",
            "coin_rate", "提升深度认可：增加只有看完才拿得到的总结/资料/结论，结尾自然引导投币支持；当前投币率 {value}，同方向中位数 {median}。"
    );

    private record MetricValue(boolean available, double value) {
        static final MetricValue MISSING = new MetricValue(false, 0.0);
    }

    /**
     * 构建视频诊断结果：优先与同方向对标样本做分位对比，样本不足时退回绝对指标阈值。
     *
     * @param resolved 当前视频解析数据
     * @param peers    候选对标样本（可为市场快照 Map、样本列表或视频指标对象列表）
     * @return 诊断结果 Map
     */
    public Map<String, Object> diagnoseVideo(Map<String, Object> resolved, Object peers) {
        Map<String, Object> target = resolved == null ? new LinkedHashMap<>() : resolved;
        List<Map<String, Object>> peerDicts = selectDiagnosisPeers(target, collectDiagnosisPeers(peers), 12);
        if (peerDicts.size() < 2) {
            Map<String, Object> absolute = buildAbsolutePerformance(target);
            absolute.put("peer_count", peerDicts.size());
            @SuppressWarnings("unchecked")
            Map<String, Object> insights = (Map<String, Object>) absolute.get("benchmark_insights");
            insights.put("peer_count", peerDicts.size());
            if (!peerDicts.isEmpty()) {
                insights.put("note", "仅获取到 " + peerDicts.size() + " 条同方向对标样本，不足以做分位对比，结论以绝对指标为准。");
            }
            return absolute;
        }
        return buildPeerRelativePerformance(target, peerDicts);
    }

    /**
     * 判断视频表现：调用诊断并按统一区间归一化客观字段。
     *
     * @param resolved 当前视频解析数据
     * @param peers    对标样本
     * @return 表现判断结果
     */
    public Map<String, Object> classifyVideoPerformance(Map<String, Object> resolved, Object peers) {
        List<Map<String, Object>> peerSource = collectDiagnosisPeers(peers);
        Map<String, Object> diagnosis = diagnoseVideo(resolved, peerSource);
        return normalizePerformancePayload(diagnosis);
    }

    /**
     * 收集所有候选对标样本：支持市场快照 Map、列表与视频指标对象列表。
     *
     * @param source 市场快照或样本列表
     * @return 扁平化的样本 Map 列表
     */
    public List<Map<String, Object>> collectDiagnosisPeers(Object source) {
        List<Map<String, Object>> peers = new ArrayList<>();
        if (source instanceof Map<?, ?> map) {
            for (String key : List.of("peer_samples", "partition_samples", "hot_board", "videos")) {
                Object value = map.get(key);
                if (value instanceof List<?> list) {
                    for (Object item : list) {
                        Map<String, Object> converted = toPeerMap(item);
                        if (!converted.isEmpty()) {
                            peers.add(converted);
                        }
                    }
                }
            }
        } else if (source instanceof List<?> list) {
            for (Object item : list) {
                Map<String, Object> converted = toPeerMap(item);
                if (!converted.isEmpty()) {
                    peers.add(converted);
                }
            }
        }
        return peers;
    }

    /**
     * 挑选同方向对标样本：按与目标标题/主题/关键词的词重叠排序，排除目标自身与分区热词伪样本。
     *
     * @param resolved 目标视频
     * @param peers    候选样本
     * @param limit    返回数量上限
     * @return 排序后的同方向样本
     */
    public List<Map<String, Object>> selectDiagnosisPeers(Map<String, Object> resolved, List<Map<String, Object>> peers, int limit) {
        String targetBvid = text(resolved.get("bv_id")).trim().toLowerCase(Locale.ROOT);
        Set<String> targetTerms = new LinkedHashSet<>(peerTargetTerms(resolved));
        List<PeerScore> scored = new ArrayList<>();
        int index = 0;
        for (Map<String, Object> item : peers == null ? List.<Map<String, Object>>of() : peers) {
            if (item == null || item.isEmpty()) {
                continue;
            }
            int currentIndex = index++;
            String bvid = text(item.get("bvid")).trim().toLowerCase(Locale.ROOT);
            if (!targetBvid.isEmpty() && !bvid.isEmpty() && bvid.equals(targetBvid)) {
                continue;
            }
            if (bvid.startsWith("tag-")) {
                continue;
            }
            if (!extractMetrics(item).get("view").available()) {
                continue;
            }
            Set<String> peerTerms = new LinkedHashSet<>(TextTokenizer.tokenize(text(item.get("title"))));
            for (Object keyword : asList(item.get("keywords"))) {
                peerTerms.addAll(TextTokenizer.tokenize(text(keyword)));
            }
            int overlap = 0;
            for (String term : targetTerms) {
                if (peerTerms.contains(term)) {
                    overlap++;
                }
            }
            scored.add(new PeerScore(overlap, currentIndex, item));
        }
        if (scored.isEmpty()) {
            return List.of();
        }
        boolean hasOverlap = scored.stream().anyMatch(entry -> entry.overlap > 0);
        if (hasOverlap) {
            List<PeerScore> relevant = new ArrayList<>();
            for (PeerScore entry : scored) {
                if (entry.overlap > 0) {
                    relevant.add(entry);
                }
            }
            if (relevant.size() >= 2) {
                scored = relevant;
            }
        }
        scored.sort(Comparator.comparingInt((PeerScore entry) -> entry.overlap)
                .thenComparingInt(entry -> entry.index)
                .reversed());
        List<Map<String, Object>> result = new ArrayList<>();
        for (PeerScore entry : scored) {
            result.add(entry.item);
            if (result.size() >= limit) {
                break;
            }
        }
        return result;
    }

    /**
     * 将不同链路产出的分数统一映射到前端展示使用的分数区间。
     *
     * @param rawScore 原始分数
     * @param isHot    是否热门
     * @return 归一化后的分数
     */
    public int upliftPerformanceScore(Object rawScore, boolean isHot) {
        double value;
        try {
            value = rawScore == null ? 0.0 : Double.parseDouble(String.valueOf(rawScore));
        } catch (Exception exception) {
            value = 0.0;
        }
        value = Math.max(0.0, value);
        int floor = isHot ? 82 : 50;
        if (value <= 5) {
            int step = isHot ? 3 : 4;
            return Math.min(96, floor + (int) Math.round(value * step));
        }
        if (value <= 10) {
            double step = isHot ? 1.4 : 2.0;
            return Math.min(96, floor + (int) Math.round(value * step));
        }
        return Math.min(96, Math.max(floor, (int) Math.round(value)));
    }

    /**
     * 统一整理视频表现判断结果，补齐默认字段。
     *
     * @param performance 原始表现数据
     * @return 规范化后的表现数据
     */
    public Map<String, Object> normalizePerformancePayload(Map<String, Object> performance) {
        if (performance == null) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("label", "待判断");
            empty.put("is_hot", false);
            empty.put("score", 50);
            empty.put("reasons", new ArrayList<>());
            empty.put("summary", "");
            return empty;
        }
        boolean isHot = boolValue(performance.get("is_hot"));
        Map<String, Object> normalized = new LinkedHashMap<>(performance);
        normalized.put("score", upliftPerformanceScore(performance.get("score"), isHot));
        normalized.putIfAbsent("label", isHot ? "热门爆款" : "播放偏低");
        if (normalized.get("label") == null) {
            normalized.put("label", isHot ? "热门爆款" : "播放偏低");
        }
        normalized.putIfAbsent("reasons", new ArrayList<>());
        if (normalized.get("reasons") == null) {
            normalized.put("reasons", new ArrayList<>());
        }
        normalized.putIfAbsent("summary", "");
        if (normalized.get("summary") == null) {
            normalized.put("summary", "");
        }
        return normalized;
    }

    /**
     * 规范化模块分析链路返回的性能判断：有同方向对标数据时以相对分位诊断为准，LLM 只补充文字建议。
     *
     * @param performance 原始性能判断
     * @param resolved    当前视频
     * @param peers       对标样本
     * @return 规范化后的性能判断
     */
    public Map<String, Object> normalizeModulePerformancePayload(Object performance, Map<String, Object> resolved, Object peers) {
        List<Map<String, Object>> peerSource = peers == null ? List.of() : collectDiagnosisPeers(peers);
        Map<String, Object> baseline = classifyVideoPerformance(resolved, peerSource);
        if (!(performance instanceof Map<?, ?> raw)) {
            return baseline;
        }
        Map<String, Object> incoming = new LinkedHashMap<>();
        raw.forEach((key, value) -> incoming.put(String.valueOf(key), value));

        String diagnosisType = text(baseline.get("diagnosis_type"));
        if (diagnosisType.isBlank()) {
            diagnosisType = "absolute_fallback";
        }
        Map<String, Object> normalized = normalizePerformancePayload(incoming);
        List<String> normalizedReasons = TextUtils.mergeTextLists(8, normalized.get("reasons"), baseline.get("reasons"));
        String normalizedSummary = firstNonBlank(normalized.get("summary"), baseline.get("summary"));
        String normalizedLabel = firstNonBlank(normalized.get("label"), baseline.get("label"));

        boolean isDefaultPending = TextUtils.safeInt(normalized.get("score")) <= 50
                && TextUtils.normalizeTextList(normalized.get("reasons"), 0).isEmpty()
                && TextUtils.normalizeTextValue(normalized.get("summary")).isEmpty();
        boolean verdictFlips = boolValue(normalized.get("is_hot")) != boolValue(baseline.get("is_hot"));

        if ("peer_relative".equals(diagnosisType)) {
            Map<String, Object> result = new LinkedHashMap<>(baseline);
            boolean isHot = boolValue(baseline.get("is_hot"));
            result.put("is_hot", isHot);
            result.put("label", isHot ? "热门爆款" : "播放偏低");
            result.put("score", upliftPerformanceScore(baseline.get("score"), isHot));
            result.put("reasons", TextUtils.mergeTextLists(8, incoming.get("reasons"), baseline.get("reasons")));
            result.put("summary", firstNonBlank(incoming.get("summary"), baseline.get("summary")));
            return result;
        }

        if (isDefaultPending || verdictFlips) {
            Map<String, Object> trusted = new LinkedHashMap<>(baseline);
            trusted.put("reasons", normalizedReasons);
            trusted.put("summary", normalizedSummary.isEmpty() ? baseline.get("summary") : normalizedSummary);
            trusted.put("label", normalizedLabel.isEmpty() ? baseline.get("label") : normalizedLabel);
            return trusted;
        }

        normalized.put("reasons", normalizedReasons);
        normalized.put("summary", normalizedSummary);
        normalized.put("label", normalizedLabel);
        for (String key : List.of("diagnosis_type", "peer_count", "metrics", "strengths", "weaknesses",
                "benchmark_insights", "improvement_actions", "key_findings")) {
            if (!normalized.containsKey(key) && baseline.containsKey(key)) {
                normalized.put(key, baseline.get(key));
            }
        }
        return normalized;
    }

    /**
     * 组装给前端的结构化诊断区块。
     *
     * @param performance 表现判断结果
     * @return 诊断区块
     */
    public Map<String, Object> buildDiagnosisBlock(Map<String, Object> performance) {
        Map<String, Object> perf = performance == null ? Map.of() : performance;
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("diagnosis_type", firstNonBlank(perf.get("diagnosis_type"), "absolute_fallback"));
        block.put("peer_count", TextUtils.safeInt(perf.get("peer_count")));
        block.put("weighted_percentile", TextUtils.safeDouble(perf.get("weighted_percentile")));
        block.put("metrics", perf.get("metrics") instanceof List<?> list ? list : List.of());
        block.put("strengths", perf.get("strengths") instanceof List<?> list ? list : List.of());
        block.put("weaknesses", perf.get("weaknesses") instanceof List<?> list ? list : List.of());
        block.put("benchmark_insights", benchmarkInsights(perf));
        block.put("improvement_actions", perf.get("improvement_actions") instanceof List<?> list ? list : List.of());
        return block;
    }

    /**
     * 组装“同方向好视频好在哪”的要点，供热视频与低流量视频分析共用。
     *
     * @param performance 表现判断结果
     * @return 对标要点列表
     */
    public List<String> buildBenchmarkComparisonPoints(Map<String, Object> performance) {
        Map<String, Object> insights = benchmarkInsights(performance);
        List<String> points = new ArrayList<>();
        for (Object item : asList(insights.get("what_good_looks_like"))) {
            String value = text(item).trim();
            if (!value.isEmpty()) {
                points.add("同方向标杆：" + value);
            }
        }
        for (Object item : asList(insights.get("metric_gaps"))) {
            String value = text(item).trim();
            if (!value.isEmpty() && !points.contains(value)) {
                points.add(value);
            }
        }
        return points;
    }

    /**
     * 为热门视频生成“为什么会火”和“还能怎么延展”的分析结果。
     *
     * @param resolved    当前视频
     * @param performance 表现判断
     * @param topicResult 选题结果
     * @return 分析结果
     */
    public Map<String, Object> buildHotAnalysis(Map<String, Object> resolved, Map<String, Object> performance, Map<String, Object> topicResult) {
        String title = text(resolved == null ? null : resolved.get("title"));
        List<String> followupTopics = normalizeAnalysisTopics(topicResult, title, 3);
        Map<String, Object> insights = benchmarkInsights(performance);
        List<String> analysisPoints = new ArrayList<>();
        List<Object> findings = asList(performance == null ? null : performance.get("key_findings"));
        if (findings.isEmpty()) {
            findings = asList(performance == null ? null : performance.get("strengths"));
        }
        for (Object item : findings) {
            String value = text(item).trim();
            if (!value.isEmpty() && !analysisPoints.contains(value)) {
                analysisPoints.add(value);
            }
        }
        for (Object item : asList(performance == null ? null : performance.get("reasons"))) {
            String value = text(item).trim();
            if (!value.isEmpty() && !analysisPoints.contains(value)) {
                analysisPoints.add(value);
            }
        }
        for (String item : buildBenchmarkComparisonPoints(performance)) {
            if (!analysisPoints.contains(item)) {
                analysisPoints.add(item);
            }
        }
        List<String> titleGap = new ArrayList<>();
        for (Object item : asList(insights.get("title_gap"))) {
            String value = text(item).trim();
            if (!value.isEmpty()) {
                titleGap.add(value);
            }
        }
        for (String item : titleGap) {
            String point = "标题层面：" + item;
            if (!analysisPoints.contains(point)) {
                analysisPoints.add(point);
            }
        }
        if (!titleGap.isEmpty()) {
            for (String point : inspectTitleStrength(title)) {
                if (!analysisPoints.contains(point)) {
                    analysisPoints.add(point);
                }
            }
        } else if (analysisPoints.isEmpty()) {
            analysisPoints.addAll(inspectTitleStrength(title));
        }
        if (!followupTopics.isEmpty()) {
            analysisPoints.add("围绕当前视频继续延展，仍然有可继续放大的选题空间。");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("analysis_points", analysisPoints);
        result.put("followup_topics", followupTopics);
        result.put("strengths", listOrEmpty(performance == null ? null : performance.get("strengths")));
        result.put("weaknesses", listOrEmpty(performance == null ? null : performance.get("weaknesses")));
        result.put("benchmark_insights", insights);
        result.put("improvement_actions", listOrEmpty(performance == null ? null : performance.get("improvement_actions")));
        result.put("diagnosis", buildDiagnosisBlock(performance));
        return result;
    }

    /**
     * 为低表现视频生成“哪里弱”和“下一步怎么改”的分析结果。
     *
     * @param resolved       当前视频
     * @param performance    表现判断
     * @param optimizeResult 优化结果（Map 或 OptimizationSuggestion）
     * @param topicResult    选题结果
     * @return 分析结果
     */
    public Map<String, Object> buildLowPerformanceAnalysis(
            Map<String, Object> resolved,
            Map<String, Object> performance,
            Object optimizeResult,
            Map<String, Object> topicResult
    ) {
        String title = text(resolved == null ? null : resolved.get("title"));
        List<String> nextTopics = normalizeAnalysisTopics(topicResult, title, 3);
        Map<String, Object> insights = benchmarkInsights(performance);
        Map<String, Object> optimize = toMap(optimizeResult);
        List<String> analysisPoints = new ArrayList<>();
        List<Object> weakSource = asList(performance == null ? null : performance.get("weaknesses"));
        if (weakSource.isEmpty()) {
            weakSource = asList(performance == null ? null : performance.get("key_findings"));
        }
        if (weakSource.isEmpty()) {
            weakSource = asList(performance == null ? null : performance.get("reasons"));
        }
        for (Object item : weakSource) {
            String value = text(item).trim();
            if (!value.isEmpty() && !analysisPoints.contains(value)) {
                analysisPoints.add(value);
            }
        }
        for (Object item : asList(insights.get("title_gap"))) {
            String value = text(item).trim();
            String point = "标题层面：" + value;
            if (!value.isEmpty() && !analysisPoints.contains(point)) {
                analysisPoints.add(point);
            }
        }
        for (Object item : asList(insights.get("what_good_looks_like"))) {
            String value = text(item).trim();
            String point = "同方向标杆：" + value;
            if (!value.isEmpty() && !analysisPoints.contains(point)) {
                analysisPoints.add(point);
            }
        }
        String diagnosis = text(optimize.get("diagnosis")).trim();
        if (!diagnosis.isEmpty() && !analysisPoints.contains(diagnosis)) {
            analysisPoints.add(diagnosis);
        }
        List<String> improvementActions = new ArrayList<>();
        for (Object item : asList(performance == null ? null : performance.get("improvement_actions"))) {
            String value = text(item).trim();
            if (!value.isEmpty()) {
                improvementActions.add(value);
            }
        }
        List<String> contentSuggestions = new ArrayList<>(TextUtils.mergeTextLists(5,
                improvementActions, optimize.get("content_suggestions")));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("analysis_points", analysisPoints);
        result.put("next_topics", nextTopics);
        result.put("title_suggestions", new ArrayList<>(TextUtils.normalizeTextList(optimize.get("optimized_titles"), 2)));
        result.put("cover_suggestion", text(optimize.get("cover_suggestion")));
        result.put("content_suggestions", contentSuggestions);
        result.put("strengths", listOrEmpty(performance == null ? null : performance.get("strengths")));
        result.put("weaknesses", listOrEmpty(performance == null ? null : performance.get("weaknesses")));
        result.put("benchmark_insights", insights);
        result.put("improvement_actions", improvementActions);
        result.put("diagnosis", buildDiagnosisBlock(performance));
        return result;
    }

    /**
     * 从标题文本本身提炼强弱点分析结论。
     *
     * @param title 视频标题
     * @return 标题分析要点
     */
    public List<String> inspectTitleStrength(String title) {
        String value = title == null ? "" : title;
        List<String> points = new ArrayList<>();
        if (value.matches(".*\\d.*")) {
            points.add("标题里有数字或年份，信息密度更高。");
        }
        for (String token : List.of("为什么", "如何", "别再", "终于", "实测", "教程", "攻略")) {
            if (value.contains(token)) {
                points.add("标题具有明确的问题导向或结果导向。");
                break;
            }
        }
        if (value.contains("！") || value.contains("?") || value.contains("？")) {
            points.add("标题带有情绪张力或悬念。");
        }
        if (value.length() >= 8 && value.length() <= 28) {
            points.add("标题长度适中，表达相对集中。");
        }
        if (points.isEmpty()) {
            points.add("标题主题明确，但还可以继续强化结果感和反差感。");
        }
        return points;
    }

    /**
     * 对分析页展示的后续题材做去重和基础清洗，避免重复或机械套用原题。
     *
     * @param topicResult  选题结果
     * @param currentTitle 当前视频标题
     * @param limit        返回数量上限
     * @return 清洗后的后续题材
     */
    public List<String> normalizeAnalysisTopics(Map<String, Object> topicResult, String currentTitle, int limit) {
        List<Map<String, Object>> ideas = new ArrayList<>();
        if (topicResult != null && topicResult.get("ideas") instanceof List<?> rawIdeas) {
            for (Object item : rawIdeas) {
                if (item instanceof TopicIdea idea) {
                    Map<String, Object> map = new LinkedHashMap<>();
                    map.put("topic", idea.getTopic());
                    ideas.add(map);
                } else if (item instanceof Map<?, ?> map) {
                    Map<String, Object> converted = new LinkedHashMap<>();
                    map.forEach((key, value) -> converted.put(String.valueOf(key), value));
                    ideas.add(converted);
                }
            }
        }
        String currentNorm = TextUtils.normalizeCreatorText(currentTitle).toLowerCase(Locale.ROOT);
        List<String> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Map<String, Object> item : ideas) {
            String topic = TextUtils.normalizeCreatorText(text(item.get("topic")));
            if (topic.isEmpty()) {
                continue;
            }
            String topicNorm = topic.toLowerCase(Locale.ROOT);
            if (seen.contains(topicNorm)) {
                continue;
            }
            if (!currentNorm.isEmpty() && topicNorm.equals(currentNorm)) {
                continue;
            }
            if (!currentNorm.isEmpty() && topicNorm.contains(currentNorm)
                    && ANALYSIS_TOPIC_BAD_TAILS.stream().anyMatch(topicNorm::contains)) {
                continue;
            }
            seen.add(topicNorm);
            result.add(topic);
            if (result.size() >= limit) {
                break;
            }
        }
        return result;
    }

    /* ==================== 诊断核心实现 ==================== */

    private Map<String, Object> buildAbsolutePerformance(Map<String, Object> resolved) {
        Map<String, Object> stats = toMap(resolved.get("stats"));
        int view = TextUtils.safeInt(stats.get("view"));
        int favorite = TextUtils.safeInt(stats.get("favorite"));
        double likeRate = TextUtils.safeDouble(stats.get("like_rate"));
        double coinRate = TextUtils.safeDouble(stats.get("coin_rate"));
        double favoriteRate = TextUtils.safeDouble(stats.get("favorite_rate"));
        if (likeRate <= 0 && view > 0) {
            likeRate = TextUtils.safeInt(stats.get("like")) / (double) Math.max(view, 1);
        }
        if (coinRate <= 0 && view > 0) {
            coinRate = TextUtils.safeInt(stats.get("coin")) / (double) Math.max(view, 1);
        }
        if (favoriteRate <= 0 && view > 0) {
            favoriteRate = TextUtils.safeInt(stats.get("favorite")) / (double) Math.max(view, 1);
        }

        int score = 50;
        List<String> reasons = new ArrayList<>();
        List<String> strengths = new ArrayList<>();
        List<String> weaknesses = new ArrayList<>();

        String viewText = String.format(Locale.ROOT, "%,d", view);
        if (view >= 500000) {
            score += 18;
            String text = "当前播放 " + viewText + "，已经是明显爆款量级。";
            reasons.add(text);
            strengths.add(text);
        } else if (view >= 200000) {
            score += 16;
            String text = "当前播放 " + viewText + "，已经具备很强的自然放大能力。";
            reasons.add(text);
            strengths.add(text);
        } else if (view >= 100000) {
            score += 14;
            String text = "当前播放 " + viewText + "，已经达到明显起量水平。";
            reasons.add(text);
            strengths.add(text);
        } else if (view >= 50000) {
            score += 11;
            String text = "当前播放 " + viewText + "，处于比较健康的流量区间。";
            reasons.add(text);
            strengths.add(text);
        } else if (view >= 20000) {
            score += 8;
            reasons.add("当前播放 " + viewText + "，有一定自然流量基础。");
        } else if (view >= 10000) {
            score += 5;
            String text = "当前播放 " + viewText + "，已经有基础曝光，但离更大放量还有距离。";
            reasons.add(text);
            weaknesses.add(text);
        } else if (view >= 3000) {
            score += 2;
            String text = "当前播放 " + viewText + "，还处于早期验证阶段。";
            reasons.add(text);
            weaknesses.add(text);
        } else {
            String text = "当前播放 " + viewText + "，整体曝光偏弱，仍有明显提升空间。";
            reasons.add(text);
            weaknesses.add(text);
        }

        String favText = String.format(Locale.ROOT, "%,d", favorite);
        String favRateText = formatPercent(favoriteRate);
        if (favoriteRate >= 0.03 || favorite >= 5000) {
            score += 16;
            strengths.add("收藏 " + favText + "、收藏率 " + favRateText + "，内容留存价值很强。");
        } else if (favoriteRate >= 0.02 || favorite >= 2000) {
            score += 13;
            strengths.add("收藏 " + favText + "、收藏率 " + favRateText + "，内容具备较强复用价值。");
        } else if (favoriteRate >= 0.012 || favorite >= 800) {
            score += 10;
            strengths.add("收藏 " + favText + "、收藏率 " + favRateText + "，收藏表现已经不错。");
        } else if (favoriteRate >= 0.008 || favorite >= 300) {
            score += 7;
            reasons.add("收藏 " + favText + "、收藏率 " + favRateText + "，内容开始体现留存价值。");
        } else if (favoriteRate >= 0.004 || favorite >= 100) {
            score += 4;
            weaknesses.add("收藏 " + favText + "、收藏率 " + favRateText + "，有一定收藏价值，但还不够强。");
        } else if (favoriteRate >= 0.002 || favorite >= 30) {
            score += 2;
            weaknesses.add("收藏 " + favText + "、收藏率 " + favRateText + "，留存价值偏弱。");
        } else {
            weaknesses.add("收藏 " + favText + "、收藏率 " + favRateText + "，内容的留存价值还不够突出。");
        }

        String likeRateText = formatPercent(likeRate);
        if (likeRate >= 0.08) {
            score += 8;
            strengths.add("点赞率 " + likeRateText + "，互动质量很高。");
        } else if (likeRate >= 0.05) {
            score += 6;
            strengths.add("点赞率 " + likeRateText + "，互动质量较高。");
        } else if (likeRate >= 0.03) {
            score += 4;
            reasons.add("点赞率 " + likeRateText + "，基本达到可继续放大的水平。");
        } else if (likeRate >= 0.015) {
            score += 2;
            reasons.add("点赞率 " + likeRateText + "，基础互动尚可。");
        } else {
            weaknesses.add("点赞率 " + likeRateText + "，说明内容共鸣还不够强。");
        }

        String coinRateText = formatPercent(coinRate);
        if (coinRate >= 0.008) {
            score += 4;
            strengths.add("投币率 " + coinRateText + "，用户认可度较高。");
        } else if (coinRate >= 0.005) {
            score += 3;
            reasons.add("投币率 " + coinRateText + "，有一定深度认可。");
        } else if (coinRate >= 0.002) {
            score += 1;
            reasons.add("投币率 " + coinRateText + "，有少量高意愿互动。");
        } else {
            weaknesses.add("投币率 " + coinRateText + "，深度认可仍然偏弱。");
        }

        score = Math.min(96, Math.max(50, score));
        boolean isHot = score >= 82;
        List<String> finalReasons = !strengths.isEmpty() || !weaknesses.isEmpty()
                ? concat(strengths, weaknesses)
                : reasons;

        Map<String, Object> insights = new LinkedHashMap<>();
        insights.put("peer_count", 0);
        insights.put("top_peers", List.of());
        insights.put("metric_gaps", List.of());
        insights.put("title_gap", List.of());
        insights.put("what_good_looks_like", List.of());
        insights.put("note", "未获取到同方向对标样本，以下结论仅基于当前视频绝对指标。");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("label", isHot ? "热门爆款" : "播放偏低");
        result.put("is_hot", isHot);
        result.put("score", score);
        result.put("reasons", finalReasons);
        result.put("summary", isHot
                ? "这条视频更接近热门爆款，可重点拆解它为什么能火。"
                : "这条视频当前更像播放偏低的视频，优先做针对性优化。");
        result.put("diagnosis_type", "absolute_fallback");
        result.put("peer_count", 0);
        result.put("metrics", List.of());
        result.put("strengths", strengths);
        result.put("weaknesses", weaknesses);
        result.put("benchmark_insights", insights);
        result.put("improvement_actions", fallbackActions(weaknesses, strengths));
        result.put("key_findings", (isHot ? strengths : weaknesses).isEmpty() ? finalReasons : (isHot ? strengths : weaknesses));
        return result;
    }

    private List<String> fallbackActions(List<String> weaknesses, List<String> strengths) {
        List<String> actions = new ArrayList<>();
        String joined = String.join(" ", weaknesses);
        if (joined.contains("播放")) {
            actions.add("标题与封面优先：把结果词/核心对象放到标题最前面，封面只保留一个主体和 6-10 字文案。");
        }
        if (joined.contains("点赞率")) {
            actions.add("提升共鸣：在核心结论处给出明确态度句，结尾用一句话收束观点。");
        }
        if (joined.contains("收藏")) {
            actions.add("提升收藏率：把内容整理成可反复查看的清单/步骤/对比结论。");
        }
        if (joined.contains("投币率")) {
            actions.add("提升深度认可：增加只有看完才拿得到的总结/资料/结论。");
        }
        if (actions.isEmpty()) {
            actions.add("当前指标已达到常规健康水平，优先保持结构，并做标题与封面的 A/B 测试。");
        }
        return actions.size() > 4 ? actions.subList(0, 4) : actions;
    }

    private Map<String, Object> buildPeerRelativePerformance(Map<String, Object> resolved, List<Map<String, Object>> peerDicts) {
        Map<String, MetricValue> target = extractMetrics(resolved);
        List<Map<String, MetricValue>> peerMetrics = new ArrayList<>();
        for (Map<String, Object> peer : peerDicts) {
            peerMetrics.add(extractMetrics(peer));
        }

        List<Map<String, Object>> dimensions = new ArrayList<>();
        double weightedSum = 0.0;
        double weightTotal = 0.0;
        for (MetricSpec spec : METRIC_SPECS) {
            MetricValue targetValue = target.get(spec.key);
            if (targetValue == null || !targetValue.available()) {
                continue;
            }
            List<Double> peerValues = new ArrayList<>();
            for (Map<String, MetricValue> metrics : peerMetrics) {
                MetricValue value = metrics.get(spec.key);
                if (value != null && value.available()) {
                    peerValues.add(value.value());
                }
            }
            if (peerValues.isEmpty()) {
                continue;
            }
            double value = targetValue.value();
            double median = median(peerValues);
            double top = quantile(peerValues, 0.9);
            double percentile = percentile(value, peerValues);
            String status = percentile >= 0.7 ? "strength" : percentile <= 0.35 ? "weakness" : "normal";
            double ratio = median > 0 ? value / median : 0.0;
            String gapText;
            if ("strength".equals(status)) {
                if ("view".equals(spec.key)) {
                    gapText = "播放量 " + formatMetric(spec.key, value) + "，是同方向对标中位数（" + formatMetric(spec.key, median)
                            + "）的 " + String.format(Locale.ROOT, "%.1f", ratio) + " 倍，处于同方向前 "
                            + Math.max(1, (int) Math.round((1 - percentile) * 100)) + "%。";
                } else {
                    gapText = spec.label + " " + formatMetric(spec.key, value) + "，高于同方向对标中位数（" + formatMetric(spec.key, median)
                            + "），处于同方向前 " + Math.max(1, (int) Math.round((1 - percentile) * 100)) + "%。";
                }
            } else if ("weakness".equals(status)) {
                if ("view".equals(spec.key)) {
                    gapText = "播放量 " + formatMetric(spec.key, value) + "，仅为同方向对标中位数（" + formatMetric(spec.key, median)
                            + "）的 " + formatPercent(ratio) + "，位于同方向后 "
                            + Math.max(1, (int) Math.round(percentile * 100)) + "%。";
                } else {
                    gapText = spec.label + " " + formatMetric(spec.key, value) + "，仅为同方向对标中位数（" + formatMetric(spec.key, median)
                            + "）的 " + formatPercent(ratio) + "，位于同方向后 "
                            + Math.max(1, (int) Math.round(percentile * 100)) + "%。";
                }
            } else {
                gapText = spec.label + " " + formatMetric(spec.key, value) + "，接近同方向对标中位数（" + formatMetric(spec.key, median) + "）。";
            }
            Map<String, Object> dim = new LinkedHashMap<>();
            dim.put("key", spec.key);
            dim.put("label", spec.label);
            dim.put("kind", spec.kind);
            dim.put("weight", spec.weight);
            dim.put("value", value);
            dim.put("display", formatMetric(spec.key, value));
            dim.put("peer_median", median);
            dim.put("peer_median_display", formatMetric(spec.key, median));
            dim.put("peer_top", top);
            dim.put("peer_top_display", formatMetric(spec.key, top));
            dim.put("percentile", round4(percentile));
            dim.put("percentile_rank", Math.max(1, (int) Math.round((1 - percentile) * 100)));
            dim.put("status", status);
            dim.put("gap_text", gapText);
            dimensions.add(dim);
            weightedSum += spec.weight * percentile;
            weightTotal += spec.weight;
        }

        double weightedPercentile = weightTotal > 0 ? weightedSum / weightTotal : 0.5;
        double viewPercentile = 0.5;
        Map<String, Object> viewDim = null;
        for (Map<String, Object> dim : dimensions) {
            if ("view".equals(dim.get("key"))) {
                viewDim = dim;
                break;
            }
        }
        if (viewDim != null) {
            viewPercentile = (double) viewDim.get("percentile");
        }
        boolean isHot = weightedPercentile >= 0.75 && viewPercentile >= 0.45;
        int score = (int) Math.round(40 + weightedPercentile * 56);
        score = Math.min(96, Math.max(40, score));

        List<Map<String, Object>> strengthDims = new ArrayList<>();
        List<Map<String, Object>> weaknessDims = new ArrayList<>();
        for (Map<String, Object> dim : dimensions) {
            if ("strength".equals(dim.get("status"))) {
                strengthDims.add(dim);
            } else if ("weakness".equals(dim.get("status"))) {
                weaknessDims.add(dim);
            }
        }
        strengthDims.sort(Comparator.comparingDouble((Map<String, Object> dim) ->
                -((double) dim.get("weight")) * ((double) dim.get("percentile"))));
        weaknessDims.sort(Comparator.comparingDouble((Map<String, Object> dim) ->
                -((double) dim.get("weight")) * (1 - (double) dim.get("percentile"))));

        List<String> strengths = new ArrayList<>();
        for (Map<String, Object> dim : strengthDims) {
            strengths.add(String.valueOf(dim.get("gap_text")));
        }
        List<String> weaknesses = new ArrayList<>();
        for (Map<String, Object> dim : weaknessDims) {
            weaknesses.add(String.valueOf(dim.get("gap_text")));
        }
        if (strengths.isEmpty() && !dimensions.isEmpty()) {
            Map<String, Object> best = dimensions.get(0);
            for (Map<String, Object> dim : dimensions) {
                if ((double) dim.get("percentile") > (double) best.get("percentile")) {
                    best = dim;
                }
            }
            if (!"weakness".equals(best.get("status"))) {
                strengths.add(String.valueOf(best.get("gap_text")));
            }
        }
        if (weaknesses.isEmpty() && !dimensions.isEmpty() && !isHot) {
            Map<String, Object> worst = dimensions.get(0);
            for (Map<String, Object> dim : dimensions) {
                if ((double) dim.get("percentile") < (double) worst.get("percentile")) {
                    worst = dim;
                }
            }
            if (!"strength".equals(worst.get("status"))) {
                weaknesses.add(String.valueOf(worst.get("gap_text")));
            }
        }

        // 同方向高表现样本：按播放分位 + 互动率分位排序取前 3
        List<Double> viewValues = new ArrayList<>();
        for (Map<String, MetricValue> metrics : peerMetrics) {
            if (metrics.get("view").available()) {
                viewValues.add(metrics.get("view").value());
            }
        }
        List<PeerRank> rankedPeers = new ArrayList<>();
        for (int index = 0; index < peerDicts.size(); index++) {
            Map<String, Object> item = peerDicts.get(index);
            Map<String, MetricValue> metrics = peerMetrics.get(index);
            double viewPct = metrics.get("view").available() ? percentile(metrics.get("view").value(), viewValues) : 0.5;
            List<Double> engageParts = new ArrayList<>();
            for (String rateKey : List.of("like_rate", "favorite_rate", "reply_rate")) {
                if (metrics.get(rateKey).available()) {
                    List<Double> values = new ArrayList<>();
                    for (Map<String, MetricValue> other : peerMetrics) {
                        if (other.get(rateKey).available()) {
                            values.add(other.get(rateKey).value());
                        }
                    }
                    engageParts.add(percentile(metrics.get(rateKey).value(), values));
                }
            }
            double engagePct = engageParts.isEmpty()
                    ? 0.5
                    : engageParts.stream().mapToDouble(Double::doubleValue).average().orElse(0.5);
            rankedPeers.add(new PeerRank(viewPct * 0.6 + engagePct * 0.4, item, metrics));
        }
        rankedPeers.sort(Comparator.comparingDouble((PeerRank entry) -> -entry.composite));
        List<PeerRank> topEntries = rankedPeers.subList(0, Math.min(3, rankedPeers.size()));
        List<Map<String, Object>> topPeers = new ArrayList<>();
        for (PeerRank entry : topEntries) {
            Map<String, Object> item = entry.item;
            Map<String, MetricValue> metrics = entry.metrics;
            List<String> whyParts = new ArrayList<>();
            if (metrics.get("view").available() && !viewValues.isEmpty()) {
                double vPct = percentile(metrics.get("view").value(), viewValues);
                whyParts.add("播放 " + String.format(Locale.ROOT, "%,d", (long) metrics.get("view").value())
                        + "（同方向前 " + Math.max(1, (int) Math.round((1 - vPct) * 100)) + "%）");
            }
            List<Double> likeValues = new ArrayList<>();
            for (Map<String, MetricValue> other : peerMetrics) {
                if (other.get("like_rate").available()) {
                    likeValues.add(other.get("like_rate").value());
                }
            }
            if (metrics.get("like_rate").available() && !likeValues.isEmpty()) {
                double lPct = percentile(metrics.get("like_rate").value(), likeValues);
                whyParts.add("点赞率 " + formatPercent(metrics.get("like_rate").value())
                        + "（同方向前 " + Math.max(1, (int) Math.round((1 - lPct) * 100)) + "%）");
            }
            List<String[]> rateLabels = List.of(
                    new String[]{"favorite_rate", "收藏率"}, new String[]{"coin_rate", "投币率"},
                    new String[]{"reply_rate", "评论率"}, new String[]{"share_rate", "转发率"}
            );
            for (String[] pair : rateLabels) {
                if (metrics.get(pair[0]).available()) {
                    List<Double> values = new ArrayList<>();
                    for (Map<String, MetricValue> other : peerMetrics) {
                        if (other.get(pair[0]).available()) {
                            values.add(other.get(pair[0]).value());
                        }
                    }
                    if (!values.isEmpty()) {
                        double p = percentile(metrics.get(pair[0]).value(), values);
                        if (p >= 0.6) {
                            whyParts.add(pair[1] + " " + formatPercent(metrics.get(pair[0]).value())
                                    + "（同方向前 " + Math.max(1, (int) Math.round((1 - p) * 100)) + "%）");
                        }
                    }
                }
            }
            Map<String, Object> peer = new LinkedHashMap<>();
            peer.put("title", cleanTitle(text(item.get("title"))));
            peer.put("author", text(item.get("author")).trim());
            peer.put("bvid", text(item.get("bvid")).trim());
            peer.put("url", text(item.get("url")).trim());
            peer.put("view", metrics.get("view").available() ? (int) metrics.get("view").value() : 0);
            peer.put("like", TextUtils.safeInt(item.get("like")));
            peer.put("like_rate", metrics.get("like_rate").available()
                    ? round4(metrics.get("like_rate").value())
                    : TextUtils.safeDouble(item.get("like_rate")));
            peer.put("composite_percentile", round4(entry.composite));
            peer.put("why_better", whyParts.isEmpty() ? "综合表现位于同方向前列" : String.join("、", whyParts));
            topPeers.add(peer);
        }

        // 标题特征差距
        TitleFeatures targetTitle = titleFeatures(text(resolved.get("title")));
        List<TitleFeatures> topTitleFeatures = new ArrayList<>();
        for (Map<String, Object> peer : topPeers) {
            String peerTitle = text(peer.get("title"));
            if (!peerTitle.isEmpty()) {
                topTitleFeatures.add(titleFeatures(peerTitle));
            }
        }
        List<String> titleGap = new ArrayList<>();
        List<String> titleActions = new ArrayList<>();
        int peerTotal = topTitleFeatures.size();
        if (peerTotal > 0) {
            double avgLen = topTitleFeatures.stream().mapToInt(feat -> feat.length).average().orElse(0.0);
            if (targetTitle.length > avgLen * 1.3 && targetTitle.length >= 18) {
                titleGap.add("同方向高表现标题平均 " + Math.round(avgLen) + " 字，当前标题 " + targetTitle.length + " 字，偏长。");
                titleActions.add("把标题压缩到 " + Math.max(8, (int) Math.round(avgLen)) + " 字左右，删掉铺垫词，把结果/对象前置。");
            }
            long numberCount = topTitleFeatures.stream().filter(feat -> feat.hasNumber).count();
            if (numberCount >= Math.max(1, (peerTotal + 1) / 2) && !targetTitle.hasNumber) {
                titleGap.add("同方向高表现样本 " + numberCount + "/" + peerTotal + " 条标题包含数字或年份，当前标题没有具体数字。");
                titleActions.add("在标题里补一个具体数字/数量/时间点，增强信息密度和确定性。");
            }
            long conflictCount = topTitleFeatures.stream().filter(feat -> feat.hasConflict).count();
            if (conflictCount >= Math.max(1, (peerTotal + 1) / 2) && !targetTitle.hasConflict) {
                titleGap.add("同方向高表现样本 " + conflictCount + "/" + peerTotal + " 条标题使用反差/结果类词，当前标题偏平铺。");
                titleActions.add("把标题改成「本来…结果…」「不是…而是…」「终于…」这类带反差或结果落点的结构。");
            }
            long howtoCount = topTitleFeatures.stream().filter(feat -> feat.hasHowto).count();
            if (howtoCount >= Math.max(1, (peerTotal + 1) / 2) && !targetTitle.hasHowto) {
                titleGap.add("同方向高表现样本 " + howtoCount + "/" + peerTotal + " 条标题带教程/清单/实测等收益词，当前标题收益指向不明确。");
                titleActions.add("在标题中点明观众能拿到的具体收益（实测结果/避坑清单/步骤）。");
            }
            Map<String, Integer> tokenCounts = new LinkedHashMap<>();
            for (TitleFeatures feat : topTitleFeatures) {
                for (String token : new LinkedHashSet<>(feat.tokens)) {
                    if (token.length() >= 2) {
                        tokenCounts.merge(token, 1, Integer::sum);
                    }
                }
            }
            int threshold = Math.max(2, (peerTotal + 1) / 2);
            List<String> commonTokens = new ArrayList<>();
            tokenCounts.entrySet().stream()
                    .filter(entry -> entry.getValue() >= threshold && !targetTitle.tokens.contains(entry.getKey()))
                    .sorted((left, right) -> {
                        int cmp = Integer.compare(right.getValue(), left.getValue());
                        return cmp != 0 ? cmp : left.getKey().compareTo(right.getKey());
                    })
                    .limit(4)
                    .forEach(entry -> commonTokens.add(entry.getKey()));
            if (!commonTokens.isEmpty()) {
                titleGap.add("同方向高表现标题高频词：" + String.join("、", commonTokens) + "（当前标题未出现）。");
                int limit = Math.min(2, commonTokens.size());
                titleActions.add("把同方向高频词「" + String.join("、", commonTokens.subList(0, limit)) + "」自然融入标题或标签。");
            }
        }

        List<String> metricGaps = new ArrayList<>();
        for (Map<String, Object> dim : weaknessDims) {
            metricGaps.add("同方向高表现视频的" + dim.get("label") + "中位数为 " + dim.get("peer_median_display")
                    + "（前 10% 达到 " + dim.get("peer_top_display") + "），你当前为 " + dim.get("display") + "。");
        }
        for (int index = 0; index < Math.min(2, strengthDims.size()); index++) {
            Map<String, Object> dim = strengthDims.get(index);
            metricGaps.add("优势维度：" + dim.get("label") + " " + dim.get("display") + "，高于同方向中位数 "
                    + dim.get("peer_median_display") + "（前 10% 为 " + dim.get("peer_top_display") + "）。");
        }

        List<String> whatGood = new ArrayList<>();
        for (int index = 0; index < Math.min(3, topPeers.size()); index++) {
            Map<String, Object> peer = topPeers.get(index);
            String peerTitle = text(peer.get("title"));
            if (!peerTitle.isEmpty()) {
                whatGood.add("《" + peerTitle + "》——" + peer.get("why_better") + "。");
            }
        }
        whatGood.addAll(titleGap.subList(0, Math.min(2, titleGap.size())));

        // 改进动作：短板维度 + 标题特征差距
        String topTitle = !topPeers.isEmpty() && !text(topPeers.get(0).get("title")).isEmpty()
                ? text(topPeers.get(0).get("title"))
                : (!text(resolved.get("title")).isEmpty()
                ? text(resolved.get("title")).substring(0, Math.min(24, text(resolved.get("title")).length()))
                : "同方向高表现视频");
        List<String> actions = new ArrayList<>();
        for (int index = 0; index < Math.min(3, weaknessDims.size()); index++) {
            Map<String, Object> dim = weaknessDims.get(index);
            String template = ACTION_TEMPLATES.getOrDefault(String.valueOf(dim.get("key")), "");
            if (!template.isEmpty()) {
                actions.add(template
                        .replace("{value}", String.valueOf(dim.get("display")))
                        .replace("{median}", String.valueOf(dim.get("peer_median_display")))
                        .replace("{top_title}", topTitle));
            }
        }
        actions.addAll(titleActions.subList(0, Math.min(2, titleActions.size())));
        if (actions.isEmpty()) {
            actions.add("各维度已达到或超过同方向中位数，优先保持当前结构并做标题/封面 A/B 测试；可直接对标《" + topTitle + "》。");
        }
        actions = new ArrayList<>(new LinkedHashSet<>(actions));
        if (actions.size() > 5) {
            actions = new ArrayList<>(actions.subList(0, 5));
        }

        List<String> reasons = concat(strengths, weaknesses);
        String summary;
        if (isHot) {
            String lead = strengths.isEmpty() ? "各维度表现均衡" : stripEnd(strengths.get(0));
            summary = "对比 " + peerDicts.size() + " 条同方向对标样本，综合处于同方向前 "
                    + Math.max(1, (int) Math.round((1 - weightedPercentile) * 100)) + "%，优势主要来自：" + lead + "。";
        } else {
            String lead = !weaknesses.isEmpty() ? weaknesses.get(0)
                    : (!dimensions.isEmpty() ? String.valueOf(dimensions.get(0).get("gap_text")) : "对比样本不足");
            summary = "对比 " + peerDicts.size() + " 条同方向对标样本，综合处于同方向后 "
                    + Math.max(1, (int) Math.round(weightedPercentile * 100)) + "%，主要短板：" + stripEnd(lead) + "。";
        }

        List<String> keyFindings = new ArrayList<>();
        if (isHot) {
            keyFindings.addAll(strengths.subList(0, Math.min(3, strengths.size())));
            keyFindings.addAll(weaknesses.subList(0, Math.min(3, weaknesses.size())));
            keyFindings.addAll(metricGaps.subList(0, Math.min(2, metricGaps.size())));
            keyFindings.addAll(titleGap.subList(0, Math.min(2, titleGap.size())));
        } else {
            keyFindings.addAll(weaknesses.subList(0, Math.min(3, weaknesses.size())));
            keyFindings.addAll(titleGap.subList(0, Math.min(2, titleGap.size())));
            keyFindings.addAll(strengths.subList(0, Math.min(1, strengths.size())));
        }
        keyFindings = new ArrayList<>(new LinkedHashSet<>(keyFindings));

        Map<String, Object> insights = new LinkedHashMap<>();
        insights.put("peer_count", peerDicts.size());
        insights.put("top_peers", topPeers);
        insights.put("metric_gaps", metricGaps);
        insights.put("title_gap", titleGap);
        insights.put("what_good_looks_like", whatGood);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("label", isHot ? "热门爆款" : "播放偏低");
        result.put("is_hot", isHot);
        result.put("score", score);
        result.put("reasons", reasons);
        result.put("summary", summary);
        result.put("diagnosis_type", "peer_relative");
        result.put("peer_count", peerDicts.size());
        result.put("weighted_percentile", round4(weightedPercentile));
        result.put("metrics", dimensions);
        result.put("strengths", strengths);
        result.put("weaknesses", weaknesses);
        result.put("benchmark_insights", insights);
        result.put("improvement_actions", actions);
        result.put("key_findings", keyFindings);
        return result;
    }

    private Map<String, MetricValue> extractMetrics(Map<String, Object> item) {
        Map<String, Object> payload = item == null ? Map.of() : item;
        Map<String, Object> stats = toMap(payload.get("stats"));
        boolean viewAvailable;
        double view;
        Object rawView = findRaw(stats, payload, "view");
        if (rawView != null) {
            view = TextUtils.safeInt(rawView);
            viewAvailable = view > 0;
        } else {
            view = 0.0;
            viewAvailable = false;
        }
        Map<String, MetricValue> metrics = new LinkedHashMap<>();
        metrics.put("view", new MetricValue(viewAvailable, viewAvailable ? view : 0.0));

        String[][] rateSources = {
                {"like_rate", "like"}, {"coin_rate", "coin"}, {"favorite_rate", "favorite"},
                {"reply_rate", "reply"}, {"share_rate", "share"}
        };
        for (String[] pair : rateSources) {
            String rateKey = pair[0];
            String countKey = pair[1];
            Object rawCount = findRaw(stats, payload, countKey);
            double precomputed = TextUtils.safeDouble(stats.containsKey(rateKey) ? stats.get(rateKey) : payload.get(rateKey));
            if (!viewAvailable) {
                metrics.put(rateKey, MetricValue.MISSING);
                continue;
            }
            if (rawCount != null) {
                double count = TextUtils.safeInt(rawCount);
                metrics.put(rateKey, new MetricValue(true, count / Math.max(view, 1.0)));
            } else if (precomputed > 0) {
                metrics.put(rateKey, new MetricValue(true, precomputed));
            } else if (stats.containsKey(rateKey) || payload.containsKey(rateKey)) {
                metrics.put(rateKey, new MetricValue(true, 0.0));
            } else {
                metrics.put(rateKey, MetricValue.MISSING);
            }
        }
        return metrics;
    }

    private Object findRaw(Map<String, Object> stats, Map<String, Object> payload, String key) {
        for (Map<String, Object> source : List.of(stats, payload)) {
            if (source.containsKey(key)) {
                Object value = source.get(key);
                if (value != null && !String.valueOf(value).isBlank()) {
                    return value;
                }
            }
        }
        return null;
    }

    private List<String> peerTargetTerms(Map<String, Object> resolved) {
        List<String> terms = new ArrayList<>();
        for (String token : TextTokenizer.tokenize(text(resolved.get("title")))) {
            if (!terms.contains(token)) {
                terms.add(token);
            }
        }
        for (String token : TextTokenizer.tokenize(text(resolved.get("topic")))) {
            if (!terms.contains(token)) {
                terms.add(token);
            }
        }
        for (Object keyword : asList(resolved.get("keywords"))) {
            for (String token : TextTokenizer.tokenize(text(keyword))) {
                if (!terms.contains(token)) {
                    terms.add(token);
                }
            }
        }
        return terms;
    }

    private TitleFeatures titleFeatures(String title) {
        String clean = cleanTitle(title);
        List<String> tokens = TextTokenizer.tokenize(clean);
        boolean hasNumber = clean.matches(".*\\d.*");
        boolean hasConflict = CONFLICT_STYLE_TOKENS.stream().anyMatch(clean::contains);
        boolean hasHowto = HOWTO_STYLE_TOKENS.stream().anyMatch(clean::contains);
        return new TitleFeatures(clean, clean.length(), tokens, hasNumber, hasConflict, hasHowto);
    }

    private Map<String, Object> benchmarkInsights(Map<String, Object> performance) {
        if (performance == null) {
            return new LinkedHashMap<>();
        }
        Object insights = performance.get("benchmark_insights");
        if (insights instanceof Map<?, ?> map) {
            Map<String, Object> converted = new LinkedHashMap<>();
            map.forEach((key, value) -> converted.put(String.valueOf(key), value));
            return converted;
        }
        return new LinkedHashMap<>();
    }

    private Map<String, Object> toPeerMap(Object raw) {
        if (raw instanceof VideoMetrics metrics) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("bvid", metrics.getBvid());
            payload.put("title", metrics.getTitle());
            payload.put("author", metrics.getAuthor());
            payload.put("cover", metrics.getCover());
            payload.put("mid", metrics.getMid());
            payload.put("view", metrics.getView());
            payload.put("like", metrics.getLike());
            payload.put("coin", metrics.getCoin());
            payload.put("favorite", metrics.getFavorite());
            payload.put("reply", metrics.getReply());
            payload.put("share", metrics.getShare());
            payload.put("duration", metrics.getDuration());
            payload.put("like_rate", metrics.getLikeRate());
            payload.put("completion_rate", metrics.getCompletionRate());
            payload.put("source", metrics.getSource());
            payload.put("url", metrics.getUrl());
            payload.put("estimated", Boolean.TRUE.equals(metrics.getExtra().get("estimated")));
            payload.put("keywords", List.of());
            return payload;
        }
        return toMap(raw);
    }

    private Map<String, Object> toMap(Object raw) {
        if (raw instanceof Map<?, ?> source) {
            Map<String, Object> result = new LinkedHashMap<>();
            source.forEach((key, value) -> result.put(String.valueOf(key), value));
            return result;
        }
        return new LinkedHashMap<>();
    }

    private List<Object> asList(Object raw) {
        if (raw instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        return new ArrayList<>();
    }

    private List<Object> listOrEmpty(Object raw) {
        return asList(raw);
    }

    private List<String> concat(List<String> left, List<String> right) {
        List<String> result = new ArrayList<>(left);
        result.addAll(right);
        return result;
    }

    private String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private String firstNonBlank(Object first, Object second) {
        String left = text(first).trim();
        if (!left.isEmpty()) {
            return left;
        }
        return text(second).trim();
    }

    private boolean boolValue(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        String text = text(value).trim().toLowerCase(Locale.ROOT);
        return text.equals("true") || text.equals("1") || text.equals("yes") || text.equals("是");
    }

    private double percentile(double value, List<Double> values) {
        if (values.isEmpty()) {
            return 0.5;
        }
        int less = 0;
        int equal = 0;
        for (double item : values) {
            if (item < value) {
                less++;
            } else if (item == value) {
                equal++;
            }
        }
        return (less + 0.5 * equal) / values.size();
    }

    private double median(List<Double> values) {
        if (values.isEmpty()) {
            return 0.0;
        }
        List<Double> ordered = new ArrayList<>(values);
        ordered.sort(Double::compare);
        int size = ordered.size();
        int mid = size / 2;
        if (size % 2 == 1) {
            return ordered.get(mid);
        }
        return (ordered.get(mid - 1) + ordered.get(mid)) / 2.0;
    }

    private double quantile(List<Double> values, double q) {
        if (values.isEmpty()) {
            return 0.0;
        }
        List<Double> ordered = new ArrayList<>(values);
        ordered.sort(Double::compare);
        int index = (int) Math.rint((ordered.size() - 1) * q);
        index = Math.max(0, Math.min(ordered.size() - 1, index));
        return ordered.get(index);
    }

    private String formatMetric(String key, double value) {
        if ("view".equals(key)) {
            return String.format(Locale.ROOT, "%,d", Math.round(value));
        }
        return formatPercent(value);
    }

    private String formatPercent(double value) {
        return String.format(Locale.ROOT, "%.2f%%", value * 100);
    }

    private double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    private String cleanTitle(String title) {
        return title == null ? "" : title.replaceAll("\\s+", " ").trim();
    }

    private String stripEnd(String text) {
        String value = text == null ? "" : text.trim();
        return value.replaceAll("[。；;，,]+$", "");
    }

    private record PeerScore(int overlap, int index, Map<String, Object> item) {
    }

    private record PeerRank(double composite, Map<String, Object> item, Map<String, MetricValue> metrics) {
    }

    private record TitleFeatures(String title, int length, List<String> tokens, boolean hasNumber, boolean hasConflict, boolean hasHowto) {
    }
}
