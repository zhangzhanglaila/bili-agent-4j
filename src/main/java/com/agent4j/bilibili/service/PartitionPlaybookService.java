package com.agent4j.bilibili.service;

import com.agent4j.bilibili.model.VideoMetrics;
import com.agent4j.bilibili.util.TextTokenizer;
import com.agent4j.bilibili.util.TextUtils;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * 视频分析高级 payload 构建服务（数据驱动版）。
 * 不再使用任何写死的分区话术模板：标题公式、对标节奏、结构公式、标题备选、封面/标签/发布策略
 * 均从真实对标视频与同方向诊断结果（performance）推导生成。
 */
@Service
public class PartitionPlaybookService {

    private static final Pattern DIGIT_PATTERN = Pattern.compile("\\d");
    private static final List<String> CONFLICT_TOKENS = List.of(
            "竟然", "居然", "结果", "反而", "却", "没想到", "本来", "原来", "终于", "反转", "对比", "差距", "不是", "别再");
    private static final List<String> HOWTO_TOKENS = List.of(
            "教程", "攻略", "方法", "技巧", "怎么", "如何", "为什么", "保姆级", "避坑", "指南", "入门", "实测", "测评", "开箱", "盘点", "清单");
    private static final List<String> ANALYSIS_TOPIC_BAD_TAILS = List.of(
            "换成", "结果先出", "新版本", "连续更新", "三条", "系列版", "轻量更新", "切口测试", "起步版", "更清楚");

    private final VideoDiagnosisService diagnosisService;

    /**
     * 创建高级分析 payload 构建服务。
     *
     * @param diagnosisService 视频诊断服务
     */
    public PartitionPlaybookService(VideoDiagnosisService diagnosisService) {
        this.diagnosisService = diagnosisService;
    }

    /**
     * 从一组真实对标标题中归纳标题特征（长度/数字/反差/教程结构/高频词）。
     *
     * @param titles 标题列表
     * @return 标题统计结果
     */
    public Map<String, Object> analyzeBenchmarkTitles(List<String> titles) {
        List<String> cleanTitles = new ArrayList<>();
        for (String title : titles == null ? List.<String>of() : titles) {
            String value = TextUtils.normalizeTextValue(title);
            if (!value.isEmpty()) {
                cleanTitles.add(value);
            }
        }
        int total = cleanTitles.size();
        Map<String, Object> result = new LinkedHashMap<>();
        if (total == 0) {
            result.put("sample_count", 0);
            result.put("avg_length", 0.0);
            result.put("with_number", 0);
            result.put("with_conflict", 0);
            result.put("with_howto", 0);
            result.put("top_tokens", List.of());
            return result;
        }
        Map<String, Integer> tokenCounts = new LinkedHashMap<>();
        int withNumber = 0;
        int withConflict = 0;
        int withHowto = 0;
        long totalLength = 0;
        for (String title : cleanTitles) {
            totalLength += title.length();
            if (DIGIT_PATTERN.matcher(title).find()) {
                withNumber++;
            }
            if (CONFLICT_TOKENS.stream().anyMatch(title::contains)) {
                withConflict++;
            }
            if (HOWTO_TOKENS.stream().anyMatch(title::contains)) {
                withHowto++;
            }
            Set<String> tokens = new LinkedHashSet<>(TextTokenizer.contentTokens(title));
            tokens.addAll(TextTokenizer.extractTerms(title));
            for (String token : tokens) {
                if (token.length() >= 2 && !token.chars().allMatch(Character::isDigit)) {
                    tokenCounts.merge(token, 1, Integer::sum);
                }
            }
        }
        int threshold = Math.max(1, (total + 1) / 2);
        List<String> topTokens = new ArrayList<>();
        tokenCounts.entrySet().stream()
                .filter(entry -> entry.getValue() >= threshold)
                .sorted((left, right) -> {
                    int cmp = Integer.compare(right.getValue(), left.getValue());
                    return cmp != 0 ? cmp : left.getKey().compareTo(right.getKey());
                })
                .limit(6)
                .forEach(entry -> topTokens.add(entry.getKey()));

        result.put("sample_count", total);
        result.put("avg_length", Math.round(totalLength * 10.0 / total) / 10.0);
        result.put("with_number", withNumber);
        result.put("with_conflict", withConflict);
        result.put("with_howto", withHowto);
        result.put("top_tokens", topTokens);
        return result;
    }

    /**
     * 用真实对标标题的特征生成“标题公式”描述，而不是写死的模板句。
     *
     * @param titles 标题列表
     * @return 标题公式描述列表
     */
    public List<String> summarizeBenchmarkTitleFormulas(List<String> titles) {
        Map<String, Object> stats = analyzeBenchmarkTitles(titles);
        int total = TextUtils.safeInt(stats.get("sample_count"));
        if (total <= 0) {
            return List.of();
        }
        List<String> parts = new ArrayList<>();
        int withNumber = TextUtils.safeInt(stats.get("with_number"));
        int withConflict = TextUtils.safeInt(stats.get("with_conflict"));
        int withHowto = TextUtils.safeInt(stats.get("with_howto"));
        @SuppressWarnings("unchecked")
        List<String> topTokens = (List<String>) stats.getOrDefault("top_tokens", List.of());
        if (withNumber > 0) {
            parts.add(withNumber + "/" + total + " 条带具体数字");
        }
        if (withConflict > 0) {
            parts.add(withConflict + "/" + total + " 条使用反差/结果词");
        }
        if (withHowto > 0) {
            parts.add(withHowto + "/" + total + " 条带教程/清单/实测等收益词");
        }
        if (!topTokens.isEmpty()) {
            parts.add("高频词：" + String.join("、", topTokens.subList(0, Math.min(4, topTokens.size()))));
        }
        String summary = "同方向 " + total + " 条高表现标题平均 " + stats.get("avg_length") + " 字"
                + (parts.isEmpty() ? "" : "，其中" + String.join("；", parts));
        List<String> result = new ArrayList<>();
        result.add(summary);
        if (!topTokens.isEmpty()) {
            result.add("同方向高表现标题共同指向的核心词：" + String.join("、", topTokens.subList(0, Math.min(3, topTokens.size()))));
        }
        return result;
    }

    /**
     * 用真实对标数据 + 当前诊断生成分析默认 payload（不再依赖写死的分区话术模板）。
     *
     * @param resolved        已解析视频数据
     * @param performance     表现判断结果
     * @param topicResult     选题结果
     * @param optimizeResult  优化结果（Map 或 OptimizationSuggestion）
     * @param referenceVideos 参考视频
     * @return 完整分析 payload
     */
    public Map<String, Object> buildDefaultAnalysisPayload(
            Map<String, Object> resolved,
            Map<String, Object> performance,
            Map<String, Object> topicResult,
            Object optimizeResult,
            List<Map<String, Object>> referenceVideos
    ) {
        Map<String, Object> target = resolved == null ? Map.of() : resolved;
        Map<String, Object> perf = performance == null ? Map.of() : performance;
        Map<String, Object> optimize = toMap(optimizeResult);
        List<Map<String, Object>> refs = referenceVideos == null ? List.of() : referenceVideos;
        List<Map<String, Object>> benchmarkVideos = new ArrayList<>(refs.subList(0, Math.min(3, refs.size())));
        List<String> benchmarkTitles = new ArrayList<>();
        for (Map<String, Object> item : benchmarkVideos) {
            String title = TextUtils.safeString(item.get("title")).trim();
            if (!title.isEmpty()) {
                benchmarkTitles.add(title);
            }
        }
        List<String> titleFormulas = summarizeBenchmarkTitleFormulas(benchmarkTitles);
        Map<String, Object> insights = perf.get("benchmark_insights") instanceof Map<?, ?> rawInsights
                ? toMap(rawInsights) : Map.of();
        List<String> weaknesses = new ArrayList<>(TextUtils.normalizeTextList(perf.get("weaknesses"), 0));
        List<String> strengths = new ArrayList<>(TextUtils.normalizeTextList(perf.get("strengths"), 0));
        List<String> actions = new ArrayList<>(TextUtils.normalizeTextList(perf.get("improvement_actions"), 0));
        List<String> titleGap = new ArrayList<>(TextUtils.normalizeTextList(insights.get("title_gap"), 0));
        List<String> metricGaps = new ArrayList<>(TextUtils.normalizeTextList(insights.get("metric_gaps"), 0));
        List<String> topics = new ArrayList<>(TextUtils.normalizeTextList(insights.get("what_good_looks_like"), 0));

        // 对标节奏/结构：从对标样本的时长与互动数据推导
        List<Double> durations = new ArrayList<>();
        for (Map<String, Object> item : benchmarkVideos) {
            int duration = TextUtils.safeInt(item.get("duration"));
            if (duration > 0) {
                durations.add((double) duration);
            }
        }
        List<String> rhythmFormulas = new ArrayList<>(titleFormulas.subList(0, Math.min(2, titleFormulas.size())));
        if (!durations.isEmpty()) {
            double avgDuration = durations.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            int opening = Math.max(3, (int) Math.round(avgDuration * 0.06));
            rhythmFormulas.add("同方向对标样本平均时长约 " + Math.round(avgDuration) + " 秒，开场钩子控制在约 " + opening + " 秒内。");
        }
        List<String> structureFormulas = new ArrayList<>(metricGaps.subList(0, Math.min(2, metricGaps.size())));
        if (!actions.isEmpty()) {
            structureFormulas.add("优先改进：" + actions.get(0));
        }
        if (structureFormulas.isEmpty() && !titleFormulas.isEmpty()) {
            structureFormulas.add("参考同方向高表现标题写法：" + titleFormulas.get(0));
        }

        List<String> openingHooks = new ArrayList<>(titleGap.subList(0, Math.min(2, titleGap.size())));
        if (!actions.isEmpty()) {
            openingHooks.add(0, actions.get(0));
        }
        if (openingHooks.isEmpty()) {
            String currentTitle = TextUtils.normalizeTextValue(target.get("title"));
            openingHooks.add("把当前标题「" + currentTitle + "」里最有结果感的片段放到前 10 个字。");
        }
        List<String> middleRhythm = new ArrayList<>();
        if (!strengths.isEmpty()) {
            middleRhythm.add(strengths.get(0));
        }
        for (int index = 1; index < Math.min(3, actions.size()); index++) {
            middleRhythm.add(actions.get(index));
        }
        if (!metricGaps.isEmpty()) {
            middleRhythm.add(metricGaps.get(0));
        }
        if (middleRhythm.isEmpty()) {
            middleRhythm.add("保持当前内容结构，优先测试标题措辞和封面文案。");
        }
        List<String> endingInteractions = new ArrayList<>();
        for (String action : actions) {
            if (action.contains("评论") || action.contains("转发") || action.contains("投币")
                    || action.contains("收藏") || action.contains("互动")) {
                endingInteractions.add(action);
            }
        }
        if (endingInteractions.isEmpty()) {
            endingInteractions.add("结尾留一个观众可以补充亲身经历或站队的问题。");
        }
        Map<String, Object> remakeScriptStructure = new LinkedHashMap<>();
        remakeScriptStructure.put("opening_hooks", TextUtils.normalizeTextList(openingHooks, 3));
        remakeScriptStructure.put("middle_rhythm", TextUtils.normalizeTextList(middleRhythm, 3));
        remakeScriptStructure.put("ending_interactions", TextUtils.normalizeTextList(endingInteractions, 3));

        Map<String, Object> benchmarkAnalysis = new LinkedHashMap<>();
        benchmarkAnalysis.put("benchmark_videos", benchmarkVideos);
        benchmarkAnalysis.put("common_title_formulas", TextUtils.normalizeTextList(titleFormulas, 3));
        benchmarkAnalysis.put("common_rhythm_formulas", TextUtils.normalizeTextList(rhythmFormulas, 3));
        benchmarkAnalysis.put("common_structure_formulas", TextUtils.normalizeTextList(structureFormulas, 3));

        // 标题备选：从当前标题结构 + 真实对标标题 + 诊断动作推导
        List<String> optimizedTitles = TextUtils.normalizeTextList(optimize.get("optimized_titles"), 0);
        String topicLabel = firstNonBlank(TextUtils.normalizeTextValue(target.get("topic")),
                TextUtils.normalizeTextValue(target.get("title")));
        List<String> longCandidates = new ArrayList<>();
        if (!topicLabel.isEmpty()) {
            for (String title : optimizedTitles.subList(0, Math.min(1, optimizedTitles.size()))) {
                longCandidates.add(title + "：" + topicLabel);
            }
        }
        for (String title : benchmarkTitles.subList(0, Math.min(1, benchmarkTitles.size()))) {
            longCandidates.add(title + "，同方向高表现标题的常见写法");
        }
        Map<String, Object> titleSets = new LinkedHashMap<>();
        titleSets.put("short_titles", TextUtils.normalizeTextList(
                TextUtils.mergeTextLists(0, optimizedTitles.subList(0, Math.min(1, optimizedTitles.size())),
                        benchmarkTitles.subList(0, Math.min(2, benchmarkTitles.size()))), 3));
        titleSets.put("long_titles", TextUtils.normalizeTextList(
                TextUtils.mergeTextLists(0, longCandidates, benchmarkTitles.subList(0, Math.min(2, benchmarkTitles.size()))), 3));
        titleSets.put("conflict_titles", TextUtils.normalizeTextList(benchmarkTitles.subList(0, Math.min(3, benchmarkTitles.size())), 3));
        @SuppressWarnings("unchecked")
        List<String> shortTitles = (List<String>) titleSets.get("short_titles");
        if (shortTitles.isEmpty()) {
            shortTitles = TextUtils.normalizeTextList(List.of(TextUtils.normalizeTextValue(target.get("title"))), 1);
            titleSets.put("short_titles", shortTitles);
        }
        if (((List<String>) titleSets.get("long_titles")).isEmpty()) {
            titleSets.put("long_titles", new ArrayList<>(shortTitles));
        }
        if (((List<String>) titleSets.get("conflict_titles")).isEmpty()) {
            titleSets.put("conflict_titles", new ArrayList<>(shortTitles));
        }

        List<String> keywords = TextUtils.extractVideoKeywords(target.get("keywords"));
        String hero = !keywords.isEmpty() ? keywords.get(0)
                : firstNonBlank(TextUtils.normalizeTextValue(target.get("topic")),
                firstNonBlank(TextUtils.normalizeTextValue(target.get("title")), "核心画面"));
        String secondary = keywords.size() > 1 ? keywords.get(1) : hero;
        Map<String, Object> coverPlan = new LinkedHashMap<>();
        coverPlan.put("copy_lines", TextUtils.mergeTextLists(3, List.of(hero, secondary), shortTitles));
        coverPlan.put("layout_advice", List.of(
                "主文案控制在 6-10 个字，放在画面留白处，不要挡住主体表情或动作。",
                "主体画面放到画面 2/3 区域，背景只保留能说明场景的关键信息。",
                "封面优先突出结果画面或反差画面，与标题里的核心词保持一致。"));
        coverPlan.put("color_scheme", "高对比主色 + 一个强调色，保证主体和文案可读性。");
        coverPlan.put("highlight_elements", TextUtils.mergeTextLists(4, List.of(hero, secondary),
                List.of(TextUtils.normalizeTextValue(target.get("partition_label")))));

        String partitionLabel = normalizePartitionLabel(target);
        List<String> hotTokens = new ArrayList<>();
        for (String title : benchmarkTitles.subList(0, Math.min(3, benchmarkTitles.size()))) {
            @SuppressWarnings("unchecked")
            List<String> tokens = (List<String>) analyzeBenchmarkTitles(List.of(title)).get("top_tokens");
            for (String token : tokens) {
                if (!hotTokens.contains(token)) {
                    hotTokens.add(token);
                }
            }
        }
        if (hotTokens.isEmpty()) {
            for (String title : benchmarkTitles.subList(0, Math.min(3, benchmarkTitles.size()))) {
                for (String token : TextTokenizer.contentTokens(title)) {
                    if (!hotTokens.contains(token) && !keywords.contains(token)) {
                        hotTokens.add(token);
                    }
                    if (hotTokens.size() >= 4) {
                        break;
                    }
                }
            }
        }
        List<String> coreTraffic = TextUtils.mergeTextLists(4, keywords.subList(0, Math.min(3, keywords.size())),
                List.of(partitionLabel, TextUtils.normalizeTextValue(target.get("topic"))));
        List<String> vertical = TextUtils.mergeTextLists(4, List.of(partitionLabel, TextUtils.safeString(target.get("style"))),
                keywords.subList(Math.min(3, keywords.size()), Math.min(6, keywords.size())));
        List<String> hotTags = TextUtils.mergeTextLists(4, hotTokens.subList(0, Math.min(4, hotTokens.size())), List.of("同方向高表现"));
        Map<String, Object> tagStrategy = new LinkedHashMap<>();
        tagStrategy.put("core_traffic_tags", coreTraffic);
        tagStrategy.put("vertical_tags", vertical);
        tagStrategy.put("hot_tags", hotTags);
        tagStrategy.put("recommended_tags", TextUtils.mergeTextLists(8, coreTraffic, vertical, hotTags));

        boolean isHot = Boolean.TRUE.equals(perf.get("is_hot"));
        boolean coinWeakness = weaknesses.stream().anyMatch(item -> item.contains("投币率"));
        boolean shouldAskForCoin = coinWeakness || !isHot;
        List<String> commentGuides = new ArrayList<>();
        for (String action : actions) {
            if (action.contains("评论")) {
                commentGuides.add(action);
            }
            if (commentGuides.size() >= 2) {
                break;
            }
        }
        commentGuides.add("评论区说说你在" + (partitionLabel.isEmpty() ? "这个方向" : partitionLabel) + "最想继续看什么。");
        Map<String, Object> publishStrategy = new LinkedHashMap<>();
        publishStrategy.put("best_publish_windows", List.of());
        publishStrategy.put("should_ask_for_coin", shouldAskForCoin);
        publishStrategy.put("coin_call_to_action", shouldAskForCoin
                ? "结尾结合内容自然引导一次投币支持，并说明下一条会继续补同类型内容。"
                : "当前投币率已达到同方向水平，结尾优先引导评论和收藏。");
        publishStrategy.put("suggested_comment_guides", TextUtils.normalizeTextList(commentGuides, 3));

        List<String> reusableHitPoints = TextUtils.normalizeTextList(
                TextUtils.mergeTextLists(0,
                        isHot ? strengths.subList(0, Math.min(2, strengths.size())) : List.of(),
                        titleGap.subList(0, Math.min(2, titleGap.size())),
                        actions.subList(0, Math.min(2, actions.size())),
                        topics.subList(0, Math.min(2, topics.size()))), 5);
        if (reusableHitPoints.isEmpty()) {
            reusableHitPoints = TextUtils.normalizeTextList(TextUtils.mergeTextLists(0,
                    titleFormulas.subList(0, Math.min(1, titleFormulas.size())),
                    List.of(TextUtils.normalizeTextValue(perf.get("summary")))), 5);
        }

        List<String> titleSuggestions = TextUtils.mergeTextLists(3, shortTitles,
                titleSets.get("long_titles"), optimize.get("optimized_titles"));
        String coverSuggestion = TextUtils.normalizeTextValue(optimize.get("cover_suggestion"));
        if (coverSuggestion.isEmpty()) {
            @SuppressWarnings("unchecked")
            List<String> copyLines = (List<String>) coverPlan.get("copy_lines");
            @SuppressWarnings("unchecked")
            List<String> layoutAdvice = (List<String>) coverPlan.get("layout_advice");
            List<String> coverParts = new ArrayList<>();
            if (!copyLines.isEmpty()) {
                coverParts.add(String.join(" / ", TextUtils.normalizeTextList(copyLines, 2)));
            }
            if (!layoutAdvice.isEmpty()) {
                coverParts.add(TextUtils.normalizeTextList(layoutAdvice, 1).get(0));
            }
            coverParts.add(TextUtils.normalizeTextValue(coverPlan.get("color_scheme")));
            coverSuggestion = String.join("；", coverParts.stream().filter(part -> !part.isEmpty()).toList());
        }
        @SuppressWarnings("unchecked")
        List<String> openingHookList = (List<String>) remakeScriptStructure.get("opening_hooks");
        @SuppressWarnings("unchecked")
        List<String> middleRhythmList = (List<String>) remakeScriptStructure.get("middle_rhythm");
        @SuppressWarnings("unchecked")
        List<String> endingList = (List<String>) remakeScriptStructure.get("ending_interactions");
        List<String> contentSuggestions = TextUtils.mergeTextLists(5, actions,
                openingHookList.isEmpty() ? List.of() : List.of("开头钩子：" + openingHookList.get(0)),
                middleRhythmList.isEmpty() ? List.of() : List.of("中段节奏：" + middleRhythmList.get(0)),
                endingList.isEmpty() ? List.of() : List.of("结尾互动：" + endingList.get(0)),
                optimize.get("content_suggestions"));
        List<String> analysisPoints = TextUtils.mergeTextLists(8,
                weaknesses.isEmpty() ? strengths : weaknesses,
                perf.get("reasons"),
                metricGaps.subList(0, Math.min(2, metricGaps.size())),
                titleGap.subList(0, Math.min(2, titleGap.size())),
                perf.get("improvement_actions"));

        Map<String, Object> analysisPayload = new LinkedHashMap<>();
        analysisPayload.put("analysis_points", analysisPoints);
        analysisPayload.put("benchmark_analysis", benchmarkAnalysis);
        analysisPayload.put("remake_script_structure", remakeScriptStructure);
        analysisPayload.put("advanced_title_sets", titleSets);
        analysisPayload.put("cover_plan", coverPlan);
        analysisPayload.put("tag_strategy", tagStrategy);
        analysisPayload.put("publish_strategy", publishStrategy);
        analysisPayload.put("reusable_hit_points", reusableHitPoints);
        analysisPayload.put("title_suggestions", titleSuggestions);
        analysisPayload.put("cover_suggestion", coverSuggestion);
        analysisPayload.put("content_suggestions", contentSuggestions);

        List<String> followupTopics = diagnosisService.normalizeAnalysisTopics(
                topicResult, TextUtils.safeString(target.get("title")), 3);
        if (isHot) {
            analysisPayload.put("followup_topics", followupTopics);
        } else {
            analysisPayload.put("next_topics", followupTopics);
        }
        return analysisPayload;
    }

    /**
     * 规范化模块分析链路返回的完整分析 payload：以真实对标数据生成的默认为底，
     * 合并 LLM 给出的有效内容，并挂载基于同方向对标样本的结构化诊断区块。
     *
     * @param result           Agent/LLM 返回的原始结果
     * @param resolved         已解析视频数据
     * @param performance      表现判断结果
     * @param topicResult      选题结果
     * @param optimizeResult   优化结果
     * @param referenceVideos  参考视频
     * @return 规范化后的分析 payload
     */
    public Map<String, Object> normalizeModuleAnalysisPayload(
            Map<String, Object> result,
            Map<String, Object> resolved,
            Map<String, Object> performance,
            Map<String, Object> topicResult,
            Object optimizeResult,
            List<Map<String, Object>> referenceVideos
    ) {
        Map<String, Object> rawResult = result == null ? Map.of() : result;
        Map<String, Object> analysis = toMap(rawResult.get("analysis"));
        Map<String, Object> optimize = toMap(optimizeResult);
        Map<String, Object> defaults = buildDefaultAnalysisPayload(resolved, performance, topicResult, optimizeResult, referenceVideos);
        Map<String, Object> benchmarkDefaults = toMap(defaults.get("benchmark_analysis"));
        Map<String, Object> scriptDefaults = toMap(defaults.get("remake_script_structure"));
        Map<String, Object> titleDefaults = toMap(defaults.get("advanced_title_sets"));
        Map<String, Object> coverDefaults = toMap(defaults.get("cover_plan"));
        Map<String, Object> tagDefaults = toMap(defaults.get("tag_strategy"));
        Map<String, Object> publishDefaults = toMap(defaults.get("publish_strategy"));
        List<Map<String, Object>> refs = referenceVideos == null ? List.of() : referenceVideos;

        Map<String, Object> benchmarkAnalysis = normalizeNamedListPayload(analysis.get("benchmark_analysis"), "common_structure_formulas", 3);
        benchmarkAnalysis.put("benchmark_videos", new ArrayList<>(refs.subList(0, Math.min(3, refs.size()))));
        benchmarkAnalysis.put("common_title_formulas", TextUtils.mergeTextLists(3,
                benchmarkAnalysis.get("common_title_formulas"), benchmarkDefaults.get("common_title_formulas")));
        benchmarkAnalysis.put("common_rhythm_formulas", TextUtils.mergeTextLists(3,
                benchmarkAnalysis.get("common_rhythm_formulas"), benchmarkDefaults.get("common_rhythm_formulas")));
        benchmarkAnalysis.put("common_structure_formulas", TextUtils.mergeTextLists(3,
                benchmarkAnalysis.get("common_structure_formulas"), benchmarkDefaults.get("common_structure_formulas")));

        Map<String, Object> remakeScriptStructure = normalizeNamedListPayload(analysis.get("remake_script_structure"), "middle_rhythm", 3);
        for (String key : List.of("opening_hooks", "middle_rhythm", "ending_interactions")) {
            remakeScriptStructure.put(key, TextUtils.mergeTextLists(3, remakeScriptStructure.get(key), scriptDefaults.get(key)));
        }

        Map<String, Object> advancedTitleSets = normalizeNamedListPayload(analysis.get("advanced_title_sets"), "short_titles", 3);
        for (String key : List.of("short_titles", "long_titles", "conflict_titles")) {
            advancedTitleSets.put(key, TextUtils.mergeTextLists(3, advancedTitleSets.get(key), titleDefaults.get(key)));
        }

        Map<String, Object> coverPlan = normalizeNamedListPayload(analysis.get("cover_plan"), "copy_lines", 3);
        coverPlan.put("copy_lines", TextUtils.mergeTextLists(3, coverPlan.get("copy_lines"), coverDefaults.get("copy_lines")));
        coverPlan.put("layout_advice", TextUtils.mergeTextLists(3, coverPlan.get("layout_advice"), coverDefaults.get("layout_advice")));
        String colorScheme = TextUtils.normalizeTextValue(coverPlan.get("color_scheme"));
        coverPlan.put("color_scheme", colorScheme.isEmpty() ? TextUtils.normalizeTextValue(coverDefaults.get("color_scheme")) : colorScheme);
        coverPlan.put("highlight_elements", TextUtils.mergeTextLists(4, coverPlan.get("highlight_elements"), coverDefaults.get("highlight_elements")));

        Map<String, Object> tagStrategy = normalizeNamedListPayload(analysis.get("tag_strategy"), "recommended_tags", 8);
        tagStrategy.put("core_traffic_tags", TextUtils.mergeTextLists(4, tagStrategy.get("core_traffic_tags"), tagDefaults.get("core_traffic_tags")));
        tagStrategy.put("vertical_tags", TextUtils.mergeTextLists(4, tagStrategy.get("vertical_tags"), tagDefaults.get("vertical_tags")));
        tagStrategy.put("hot_tags", TextUtils.mergeTextLists(4, tagStrategy.get("hot_tags"), tagDefaults.get("hot_tags")));
        tagStrategy.put("recommended_tags", TextUtils.mergeTextLists(8, tagStrategy.get("recommended_tags"),
                tagStrategy.get("core_traffic_tags"), tagStrategy.get("vertical_tags"), tagStrategy.get("hot_tags")));

        Map<String, Object> publishStrategy = normalizeNamedListPayload(analysis.get("publish_strategy"), "suggested_comment_guides", 3);
        publishStrategy.put("best_publish_windows", TextUtils.mergeTextLists(3,
                publishStrategy.get("best_publish_windows"), publishDefaults.get("best_publish_windows")));
        Object askRaw = publishStrategy.get("should_ask_for_coin");
        boolean askCoin = askRaw == null ? booleanValue(publishDefaults.get("should_ask_for_coin")) : booleanValue(askRaw);
        publishStrategy.put("should_ask_for_coin", askCoin);
        String coinCta = TextUtils.normalizeTextValue(publishStrategy.get("coin_call_to_action"));
        publishStrategy.put("coin_call_to_action", coinCta.isEmpty()
                ? TextUtils.normalizeTextValue(publishDefaults.get("coin_call_to_action")) : coinCta);
        publishStrategy.put("suggested_comment_guides", TextUtils.mergeTextLists(3,
                publishStrategy.get("suggested_comment_guides"), publishDefaults.get("suggested_comment_guides")));

        List<String> reusableHitPoints = TextUtils.mergeTextLists(5, analysis.get("reusable_hit_points"), defaults.get("reusable_hit_points"));
        List<String> titleSuggestions = TextUtils.mergeTextLists(3, analysis.get("title_suggestions"),
                advancedTitleSets.get("short_titles"), advancedTitleSets.get("conflict_titles"),
                optimize.get("optimized_titles"));
        String coverSuggestion = firstNonBlank(TextUtils.normalizeTextValue(analysis.get("cover_suggestion")),
                TextUtils.normalizeTextValue(defaults.get("cover_suggestion")));
        List<String> contentSuggestions = TextUtils.mergeTextLists(5, analysis.get("content_suggestions"), defaults.get("content_suggestions"));
        Object analysisRawValue = rawResult.get("analysis");
        List<String> analysisPoints = TextUtils.mergeTextLists(8, analysis.get("analysis_points"),
                analysis.isEmpty() ? analysisRawValue : List.of(), defaults.get("analysis_points"));

        Map<String, Object> normalized = new LinkedHashMap<>();
        normalized.put("analysis_points", analysisPoints);
        normalized.put("benchmark_analysis", benchmarkAnalysis);
        normalized.put("remake_script_structure", remakeScriptStructure);
        normalized.put("advanced_title_sets", advancedTitleSets);
        normalized.put("cover_plan", coverPlan);
        normalized.put("tag_strategy", tagStrategy);
        normalized.put("publish_strategy", publishStrategy);
        normalized.put("reusable_hit_points", reusableHitPoints);
        normalized.put("title_suggestions", titleSuggestions);
        normalized.put("cover_suggestion", coverSuggestion);
        normalized.put("content_suggestions", contentSuggestions);
        boolean isHot = Boolean.TRUE.equals(performance == null ? null : performance.get("is_hot"));
        if (isHot) {
            normalized.put("followup_topics", TextUtils.mergeTextLists(3, analysis.get("followup_topics"), defaults.get("followup_topics")));
        } else {
            normalized.put("next_topics", TextUtils.mergeTextLists(3, analysis.get("next_topics"), defaults.get("next_topics")));
        }
        normalized.put("diagnosis", diagnosisService.buildDiagnosisBlock(performance));
        return normalized;
    }

    /**
     * 根据参考视频列表和市场快照生成前端提示文本。
     *
     * @param referenceVideos 参考视频列表
     * @param marketSnapshot  市场快照
     * @return 提示文本
     */
    public String buildReferenceVideosNotice(List<Map<String, Object>> referenceVideos, Map<String, Object> marketSnapshot) {
        if (referenceVideos != null && !referenceVideos.isEmpty()) {
            return "";
        }
        Map<String, Object> snapshot = marketSnapshot == null ? Map.of() : marketSnapshot;
        Object peerSamples = snapshot.get("peer_samples");
        int sourceCount = TextUtils.safeInt(snapshot.get("source_count"));
        boolean hasPeers = peerSamples instanceof List<?> list && !list.isEmpty();
        if (hasPeers || sourceCount > 0) {
            return "当前题材公开可用的对标样本不足，暂未整理出可直接展示的参考视频。";
        }
        return "暂时无法获取对标样本，请稍后重试。";
    }

    /* ===== 私有方法 ===== */

    private Map<String, Object> normalizeNamedListPayload(Object value, String targetKey, int limit) {
        Map<String, Object> payload = toMap(value);
        if (!payload.isEmpty()) {
            return payload;
        }
        List<String> texts = TextUtils.normalizeTextList(value, limit);
        if (texts.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(targetKey, texts);
        return result;
    }

    private String normalizePartitionLabel(Map<String, Object> resolved) {
        String label = TextUtils.normalizeTextValue(resolved.get("partition_label"));
        if (!label.isEmpty()) {
            return label;
        }
        String partition = TextUtils.safeString(resolved.get("partition")).trim();
        return switch (partition) {
            case "knowledge" -> "知识";
            case "tech" -> "科技";
            case "life" -> "生活";
            case "game" -> "游戏";
            case "ent" -> "娱乐";
            default -> partition;
        };
    }

    private Map<String, Object> toMap(Object value) {
        if (value instanceof Map<?, ?> source) {
            Map<String, Object> result = new LinkedHashMap<>();
            source.forEach((key, item) -> result.put(String.valueOf(key), item));
            return result;
        }
        return new LinkedHashMap<>();
    }

    private boolean booleanValue(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        String text = value == null ? "" : String.valueOf(value).trim().toLowerCase(Locale.ROOT);
        return text.equals("true") || text.equals("1") || text.equals("yes") || text.equals("是");
    }

    private String firstNonBlank(String first, String second) {
        return first != null && !first.isEmpty() ? first : (second == null ? "" : second);
    }
}
