package com.agent4j.bilibili.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * 分区专属内容手册服务。
 * 为不同 B 站分区提供差异化的创作指导，包括节奏、结构、开头/结尾策略、发布时间和配色方案。
 */
@Service
public class PartitionPlaybookService {

    private static final Pattern DIGIT_PATTERN = Pattern.compile("\\d");
    private static final Pattern RELATION_PATTERN = Pattern.compile("(爸爸|妈妈|老公|老婆|男友|女友|闺蜜|兄弟|姐妹|老师|学生|老板|同事|朋友)");
    private static final Pattern EMOTION_PATTERN = Pattern.compile("(哭了|崩溃|破防|震惊|感动|开心|生气|害怕|惊喜|失望|无语|绝了|太|超|巨|爆|泪)");

    /**
     * 构建分区专属内容手册。
     *
     * @param resolved    已解析视频数据
     * @param performance 表现判断结果
     * @return 手册内容
     */
    public Map<String, Object> buildPartitionPlaybook(Map<String, Object> resolved, Map<String, Object> performance) {
        String partition = String.valueOf(resolved.getOrDefault("partition", "knowledge")).trim().toLowerCase();
        boolean isHot = Boolean.TRUE.equals(performance.get("is_hot"));
        return switch (partition) {
            case "knowledge" -> buildKnowledgePlaybook(isHot);
            case "life", "ent" -> buildLifeEntPlaybook(isHot);
            case "game" -> buildGamePlaybook(isHot);
            default -> buildDefaultPlaybook(isHot);
        };
    }

    /**
     * 推导标题公式类型。
     *
     * @param title 标题文本
     * @return 公式名称
     */
    public String inferTitleFormula(String title) {
        if (title == null || title.isBlank()) {
            return "具体场景 + 明确结果";
        }
        String t = title.trim();
        if (containsAny(t, "本来", "结果", "却", "居然", "反而", "不是", "别再", "翻车", "崩溃")) {
            return "反差冲突 + 结果落点";
        }
        if (containsAny(t, "第一次", "终于", "这次", "今天", "刚刚", "昨晚")) {
            return "时间场景 + 真实经历";
        }
        if (DIGIT_PATTERN.matcher(t).find()) {
            return "数字信息 + 具体对象 + 结果承诺";
        }
        if (RELATION_PATTERN.matcher(t).find() || EMOTION_PATTERN.matcher(t).find()) {
            return "人物关系 + 场景细节 + 情绪反应";
        }
        return "具体场景 + 核心看点 + 情绪结果";
    }

    /**
     * 生成默认标题组合（短/长/冲突型）。
     *
     * @param resolved    已解析视频数据
     * @param performance 表现判断结果
     * @return 三组标题
     */
    public Map<String, Object> buildDefaultTitleSets(Map<String, Object> resolved, Map<String, Object> performance) {
        String topic = String.valueOf(resolved.getOrDefault("topic", resolved.getOrDefault("title", ""))).trim();
        boolean isHot = Boolean.TRUE.equals(performance.get("is_hot"));

        List<String> shortTitles = new ArrayList<>();
        List<String> longTitles = new ArrayList<>();
        List<String> conflictTitles = new ArrayList<>();

        if (isHot) {
            shortTitles.add(topic.isBlank() ? "这条视频让我涨粉了" : topic + "，效果超出预期");
            shortTitles.add("一个方法让播放量翻倍");
            shortTitles.add("做了" + (topic.isBlank() ? "这件事" : topic) + "之后的变化");
        } else {
            shortTitles.add(topic.isBlank() ? "这样做效果会更好" : topic + "，换个方式试试");
            shortTitles.add("为什么你的视频没人看");
            shortTitles.add("新手最容易犯的错误");
        }

        longTitles.add("我花了很长时间研究" + (topic.isBlank() ? "这个方向" : topic) + "，终于找到了正确的方法");
        longTitles.add("从零开始做" + (topic.isBlank() ? "视频" : topic) + "，这些经验值得分享");
        longTitles.add("如果你也在做" + (topic.isBlank() ? "内容创作" : topic) + "，这条视频一定要看完");

        conflictTitles.add((topic.isBlank() ? "大家都说这样做" : "关于" + topic + "大家都说") + "，其实都错了");
        conflictTitles.add("本来想放弃" + (topic.isBlank() ? "" : topic) + "，结果意外火了");
        conflictTitles.add("别人告诉你的" + (topic.isBlank() ? "方法" : topic + "方法") + "，可能都是错的");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("short_titles", shortTitles);
        result.put("long_titles", longTitles);
        result.put("conflict_titles", conflictTitles);
        return result;
    }

    /**
     * 生成封面方案。
     *
     * @param resolved   已解析视频数据
     * @param titleSets  标题组合
     * @param playbook   分区手册
     * @return 封面方案
     */
    public Map<String, Object> buildDefaultCoverPlan(Map<String, Object> resolved, Map<String, Object> titleSets, Map<String, Object> playbook) {
        String topic = String.valueOf(resolved.getOrDefault("topic", resolved.getOrDefault("title", ""))).trim();
        String colorScheme = String.valueOf(playbook.getOrDefault("color_scheme", "高对比配色"));

        List<String> copyLines = new ArrayList<>();
        copyLines.add(topic.isBlank() ? "核心看点" : topic.length() > 10 ? topic.substring(0, 10) : topic);
        copyLines.add("点击看完整版");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("copy_lines", copyLines);
        result.put("layout_advice", "主体居中，文字大而清晰，背景简洁");
        result.put("color_scheme", colorScheme);
        result.put("highlight_elements", List.of("核心主体", "关键数据或结果"));
        return result;
    }

    /**
     * 生成标签策略。
     *
     * @param resolved        已解析视频数据
     * @param benchmarkVideos 参考视频列表
     * @return 标签策略
     */
    public Map<String, Object> buildDefaultTagStrategy(Map<String, Object> resolved, List<Map<String, Object>> benchmarkVideos) {
        String partitionLabel = String.valueOf(resolved.getOrDefault("partition_label", "")).trim();
        String tname = String.valueOf(resolved.getOrDefault("tname", "")).trim();
        String topic = String.valueOf(resolved.getOrDefault("topic", resolved.getOrDefault("title", ""))).trim();

        List<String> coreTags = new ArrayList<>();
        if (!partitionLabel.isBlank()) coreTags.add(partitionLabel);
        if (!tname.isBlank() && !tname.equals(partitionLabel)) coreTags.add(tname);
        if (!topic.isBlank()) coreTags.add(topic.length() > 15 ? topic.substring(0, 15) : topic);

        List<String> verticalTags = new ArrayList<>();
        for (String keyword : extractKeywords(resolved)) {
            if (verticalTags.size() >= 4) break;
            verticalTags.add(keyword);
        }

        List<String> hotTags = new ArrayList<>();
        hotTags.add("教程");
        hotTags.add("分享");
        hotTags.add("干货");

        List<String> recommended = new ArrayList<>(coreTags);
        for (String tag : verticalTags) {
            if (!recommended.contains(tag)) recommended.add(tag);
        }
        for (String tag : hotTags) {
            if (!recommended.contains(tag) && recommended.size() < 8) recommended.add(tag);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("core_traffic_tags", coreTags);
        result.put("vertical_tags", verticalTags);
        result.put("hot_tags", hotTags);
        result.put("recommended_tags", recommended);
        return result;
    }

    /**
     * 生成发布策略。
     *
     * @param resolved    已解析视频数据
     * @param performance 表现判断结果
     * @param playbook    分区手册
     * @return 发布策略
     */
    public Map<String, Object> buildDefaultPublishStrategy(Map<String, Object> resolved, Map<String, Object> performance, Map<String, Object> playbook) {
        @SuppressWarnings("unchecked")
        List<String> publishWindows = (List<String>) playbook.getOrDefault("publish_windows", List.of("工作日 19-22 点", "周末 10-12 点"));
        boolean shouldAskForCoin = Boolean.TRUE.equals(playbook.get("coin"));

        @SuppressWarnings("unchecked")
        List<String> commentGuides = (List<String>) playbook.getOrDefault("comment_guides", List.of("你们觉得呢？", "有没有更好的方法？"));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("best_publish_windows", publishWindows);
        result.put("should_ask_for_coin", shouldAskForCoin);
        result.put("coin_call_to_action", shouldAskForCoin ? "觉得有用的话，记得一键三连支持一下！" : "");
        result.put("suggested_comment_guides", commentGuides);
        return result;
    }

    /**
     * 提取可复用的爆款要素。
     *
     * @param resolved        已解析视频数据
     * @param benchmarkVideos 参考视频列表
     * @param playbook        分区手册
     * @param performance     表现判断结果
     * @return 爆款要素列表
     */
    public List<String> buildDefaultReusableHitPoints(Map<String, Object> resolved, List<Map<String, Object>> benchmarkVideos, Map<String, Object> playbook, Map<String, Object> performance) {
        boolean isHot = Boolean.TRUE.equals(performance.get("is_hot"));
        List<String> points = new ArrayList<>();

        if (!benchmarkVideos.isEmpty()) {
            String topTitle = String.valueOf(benchmarkVideos.get(0).getOrDefault("title", ""));
            String formula = inferTitleFormula(topTitle);
            points.add("标题公式参考：" + formula + "（参考对标视频标题结构）");
        } else {
            points.add("标题采用" + (isHot ? "放大成功经验" : "反差/结果落点") + "公式，突出核心看点");
        }

        @SuppressWarnings("unchecked")
        List<String> openings = (List<String>) playbook.getOrDefault("openings", List.of("结果/反差/情绪先行"));
        points.add("开头策略：" + (openings.isEmpty() ? "前 3 秒抛出核心看点" : openings.get(0)));
        points.add("中段节奏：每 8-12 秒切换一个核心要点，控制在 2-3 个要点");
        points.add("结尾策略：留下互动问题或预告下期内容，引导完播和关注");
        points.add("封面与标签对齐：封面文案与核心标签保持一致，提升搜索匹配度");

        return points;
    }

    /**
     * 构建完整分析 payload。
     *
     * @param resolved        已解析视频数据
     * @param performance     表现判断结果
     * @param topicResult     选题结果
     * @param optimizeResult  优化结果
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
        Map<String, Object> playbook = buildPartitionPlaybook(resolved, performance);
        Map<String, Object> titleSets = buildDefaultTitleSets(resolved, performance);
        Map<String, Object> coverPlan = buildDefaultCoverPlan(resolved, titleSets, playbook);
        Map<String, Object> tagStrategy = buildDefaultTagStrategy(resolved, referenceVideos);
        Map<String, Object> publishStrategy = buildDefaultPublishStrategy(resolved, performance, playbook);
        List<String> hitPoints = buildDefaultReusableHitPoints(resolved, referenceVideos, playbook, performance);

        boolean isHot = Boolean.TRUE.equals(performance.get("is_hot"));

        Map<String, Object> analysis = new LinkedHashMap<>();
        analysis.put("playbook", playbook);
        analysis.put("benchmark_analysis", buildBenchmarkAnalysis(referenceVideos));
        analysis.put("remake_script_structure", buildRemakeScriptStructure(resolved, isHot));
        analysis.put("advanced_title_sets", titleSets);
        analysis.put("cover_plan", coverPlan);
        analysis.put("tag_strategy", tagStrategy);
        analysis.put("publish_strategy", publishStrategy);
        analysis.put("reusable_hit_points", hitPoints);

        if (isHot) {
            analysis.put("followup_topics", buildFollowupTopics(resolved));
        } else {
            analysis.put("next_topics", buildNextTopics(resolved));
            analysis.put("title_suggestions", List.of(
                    String.valueOf(resolved.getOrDefault("topic", "")) + "，换一种方式讲",
                    "为什么" + String.valueOf(resolved.getOrDefault("topic", "这个方向")) + "值得做"
            ));
            analysis.put("cover_suggestion", "使用高对比配色，核心主体居中，添加结果性文字");
        }

        return analysis;
    }

    /* ===== 私有方法 ===== */

    private Map<String, Object> buildKnowledgePlaybook(boolean isHot) {
        Map<String, Object> playbook = new LinkedHashMap<>();
        playbook.put("rhythm", List.of("结论先行，前 3 秒抛出核心观点", "中段用数据/案例支撑", "结尾总结并引导关注"));
        playbook.put("structure", List.of("开场结论 → 核心论点 1 → 核心论点 2 → 核心论点 3 → 总结"));
        playbook.put("openings", List.of("直接说出结论或颠覆认知的观点", "用数据或案例引出话题"));
        playbook.put("middle", List.of("每个论点配一个具体案例或数据", "控制在 2-3 个核心要点"));
        playbook.put("ending", List.of("总结核心观点", "引导评论区讨论", "预告下期内容"));
        playbook.put("publish_windows", List.of("工作日 19-22 点", "周末 10-12 点"));
        playbook.put("color_scheme", "高对比黄黑配色或蓝白配色，突出专业感");
        playbook.put("coin", true);
        playbook.put("comment_guides", List.of("你们觉得这个方法有用吗？", "还有什么想了解的，评论区告诉我"));
        return playbook;
    }

    private Map<String, Object> buildLifeEntPlaybook(boolean isHot) {
        Map<String, Object> playbook = new LinkedHashMap<>();
        playbook.put("rhythm", List.of("情绪先行，前 3 秒制造代入感", "按时间线推进，每 8-12 秒一个节奏点", "结尾留情绪钩子"));
        playbook.put("structure", List.of("情绪开场 → 过程记录 → 高潮/转折 → 结果/感悟"));
        playbook.put("openings", List.of("用情绪化画面或台词开场", "直接展示最精彩的瞬间"));
        playbook.put("middle", List.of("按时间线自然推进", "每 8-12 秒切换场景或节奏"));
        playbook.put("ending", List.of("留下感悟或互动问题", "预告下一期内容"));
        playbook.put("publish_windows", List.of("工作日 18:30-22:30", "周末 14-18 点"));
        playbook.put("color_scheme", "暖色系（橙红/奶油色+高饱和度），营造温馨氛围");
        playbook.put("coin", false);
        playbook.put("comment_guides", List.of("你们有没有类似的经历？", "评论区聊聊你们的看法"));
        return playbook;
    }

    private Map<String, Object> buildGamePlaybook(boolean isHot) {
        Map<String, Object> playbook = new LinkedHashMap<>();
        playbook.put("rhythm", List.of("高光/回放先行，前 3 秒展示最精彩操作", "中段讲解过程和技巧", "结尾总结要点"));
        playbook.put("structure", List.of("高光回放 → 背景介绍 → 过程讲解 → 技巧总结"));
        playbook.put("openings", List.of("直接展示最精彩的操作回放", "用悬念引出后续内容"));
        playbook.put("middle", List.of("边玩边讲解思路和技巧", "配合字幕标注关键操作"));
        playbook.put("ending", List.of("总结核心技巧", "引导点赞投币", "预告下期挑战"));
        playbook.put("publish_windows", List.of("工作日 18-23 点", "周末 12-18 点"));
        playbook.put("color_scheme", "暗底荧光配色（黑/深蓝底 + 亮色文字），突出游戏感");
        playbook.put("coin", true);
        playbook.put("comment_guides", List.of("你们打到什么段位了？", "有没有更好的打法？评论区分享"));
        return playbook;
    }

    private Map<String, Object> buildDefaultPlaybook(boolean isHot) {
        Map<String, Object> playbook = new LinkedHashMap<>();
        playbook.put("rhythm", List.of("最强结果或反差先行，前 3 秒抓住注意力", "中段展开核心内容", "结尾引导互动"));
        playbook.put("structure", List.of("结果/反差开场 → 核心内容 → 总结/互动"));
        playbook.put("openings", List.of("展示最终结果或最大反差", "用问题引发好奇心"));
        playbook.put("middle", List.of("分步骤展开核心内容", "每 10-15 秒一个节奏点"));
        playbook.put("ending", List.of("总结核心要点", "引导点赞关注评论"));
        playbook.put("publish_windows", List.of("工作日 19-22 点", "周末 10-12 点"));
        playbook.put("color_scheme", "根据内容类型选择，保持高对比度和清晰可读性");
        playbook.put("coin", isHot);
        playbook.put("comment_guides", List.of("你们觉得怎么样？", "有什么想看的内容，评论区告诉我"));
        return playbook;
    }

    private Map<String, Object> buildBenchmarkAnalysis(List<Map<String, Object>> referenceVideos) {
        Map<String, Object> analysis = new LinkedHashMap<>();
        if (referenceVideos.isEmpty()) {
            analysis.put("summary", "暂无足够参考视频进行对标分析");
            analysis.put("top_references", List.of());
            return analysis;
        }
        List<Map<String, Object>> topRefs = referenceVideos.subList(0, Math.min(3, referenceVideos.size()));
        analysis.put("summary", "找到 " + referenceVideos.size() + " 个参考视频，前 " + topRefs.size() + " 个表现最佳");
        analysis.put("top_references", topRefs);
        return analysis;
    }

    private Map<String, Object> buildRemakeScriptStructure(Map<String, Object> resolved, boolean isHot) {
        String topic = String.valueOf(resolved.getOrDefault("topic", resolved.getOrDefault("title", ""))).trim();
        Map<String, Object> structure = new LinkedHashMap<>();
        structure.put("section_1", Map.of("name", "开场钩子", "duration", "0-15秒", "content", "抛出" + (isHot ? "核心看点" : "问题或反差")));
        structure.put("section_2", Map.of("name", "核心内容", "duration", "15-60秒", "content", "展开" + (topic.isBlank() ? "主要内容" : topic) + "的核心要点"));
        structure.put("section_3", Map.of("name", "深入讲解", "duration", "60-120秒", "content", "补充细节、案例或数据支撑"));
        structure.put("section_4", Map.of("name", "总结互动", "duration", "120秒-结尾", "content", "总结要点，引导" + (isHot ? "关注和三连" : "评论和讨论")));
        return structure;
    }

    private List<String> buildFollowupTopics(Map<String, Object> resolved) {
        String topic = String.valueOf(resolved.getOrDefault("topic", "")).trim();
        List<String> topics = new ArrayList<>();
        topics.add(topic.isBlank() ? "进阶版教程" : topic + "进阶版");
        topics.add(topic.isBlank() ? "常见误区盘点" : topic + "常见误区盘点");
        topics.add(topic.isBlank() ? "实战案例分享" : topic + "实战案例分享");
        return topics;
    }

    private List<String> buildNextTopics(Map<String, Object> resolved) {
        String topic = String.valueOf(resolved.getOrDefault("topic", "")).trim();
        List<String> topics = new ArrayList<>();
        topics.add(topic.isBlank() ? "换一个角度重新讲" : topic + "，换一个角度重新讲");
        topics.add(topic.isBlank() ? "结合热点重新包装" : "结合近期热点重新包装" + topic);
        topics.add(topic.isBlank() ? "拆分成系列短内容" : "把" + topic + "拆分成系列短内容");
        return topics;
    }

    private List<String> extractKeywords(Map<String, Object> resolved) {
        List<String> keywords = new ArrayList<>();
        for (String key : List.of("topic", "title", "tname")) {
            String value = String.valueOf(resolved.getOrDefault(key, "")).trim();
            if (!value.isBlank() && value.length() >= 2 && value.length() <= 20) {
                keywords.add(value);
            }
        }
        return keywords.stream().distinct().limit(6).toList();
    }

    private boolean containsAny(String text, String... keywords) {
        for (String keyword : keywords) {
            if (text.contains(keyword)) return true;
        }
        return false;
    }
}
