package com.agent4j.bilibili.service;

import com.agent4j.bilibili.config.AppProperties;
import com.agent4j.bilibili.model.TopicIdea;
import com.agent4j.bilibili.model.VideoMetrics;
import com.agent4j.bilibili.util.TextUtils;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * 选题服务：汇总热榜、分区与对标样本，围绕种子选题生成数据驱动的候选方向。
 * 不再使用任何写死的赛道模板分支，候选方向从主题自身关键词与同方向真实高表现样本标题推导。
 */
@Service
public class TopicService {

    private static final Pattern BRACKET_PATTERN = Pattern.compile("[【\\[].*?[】\\]]");
    private static final Set<String> GENERIC_SEED_KEYWORDS = Set.of(
            "视频", "内容", "展示", "记录", "分享", "日常", "生活", "话题", "系列", "合集",
            "教程", "方法", "第1条", "第2条", "第3条", "第一条", "视频内容", "短视频",
            "随着", "一样", "正在", "发现", "看到", "就是", "还是", "一个", "这个",
            "那个", "可以", "没有", "自己", "我们", "你们", "什么", "怎么", "如何"
    );
    private static final List<String> TITLE_SUBJECT_PATTERNS = List.of(
            "第一条(?:视频)?", "第[1一二三123]+条", "做成系列内容时", "做系列内容时",
            "别一上来就", "先做哪种切口", "哪种切口", "先做", "先(?:做|拍|跳)什么",
            "更容易(?:起量|进推荐)", "更容易被点进来", "下一条最适合拍什么", "同样是",
            "怎么(?:排|拍|做)?", "如何", "为什么", "哪(?:种|类|一条)", "切口", "表达",
            "镜头顺序", "开场动作", "前三秒", "教程", "攻略"
    );
    private static final List<String> TOPIC_SUBJECT_MARKERS = List.of(
            "第一条视频", "第一条", "做系列内容时", "做成系列内容时", "别一上来就",
            "先做什么", "先拍什么", "先跳什么", "更容易起量", "更容易进推荐"
    );
    private static final Pattern CLAUSE_SPLIT = Pattern.compile("[，,。！？!？；;]");

    private final TopicDataService topicDataService;
    private final AppProperties properties;

    /**
     * 创建选题服务并注入依赖
     * @param topicDataService 选题数据服务
     * @param properties 应用配置
     */
    public TopicService(TopicDataService topicDataService, AppProperties properties) {
        this.topicDataService = topicDataService;
        this.properties = properties;
    }

    /**
     * 汇总热榜、分区和对标样本生成选题结果
     * @param partitionName 目标分区名称
     * @param upIds 对标 UP 主 ID 列表
     * @param seedTopic 种子选题
     * @return 选题结果
     */
    public TopicResult run(String partitionName, List<Integer> upIds, String seedTopic) {
        List<VideoMetrics> hotVideos = topicDataService.fetchHotVideos();
        List<VideoMetrics> partitionVideos = topicDataService.fetchPartitionVideos(partitionName);
        List<VideoMetrics> peerVideos = topicDataService.fetchPeerUpVideos(upIds);
        List<VideoMetrics> allVideos = new ArrayList<>();
        allVideos.addAll(hotVideos);
        allVideos.addAll(partitionVideos);
        allVideos.addAll(peerVideos);

        List<TopicIdea> preferred = generateSeedTopics(seedTopic, allVideos, partitionName, upIds);
        List<TopicIdea> trending = generateTrendingTopics(allVideos);
        List<TopicIdea> ideas = mergeIdeas(preferred, trending, 3);

        return new TopicResult(ideas, allVideos.size(), allVideos, seedTopic == null ? "" : seedTopic);
    }

    /**
     * 从高分视频样本中提炼趋势选题
     * @param videos 视频样本列表
     * @return 趋势型选题列表
     */
    private List<TopicIdea> generateTrendingTopics(List<VideoMetrics> videos) {
        topicDataService.fillCompetitionScores(videos);
        return videos.stream()
                .sorted(Comparator.comparingDouble(topicDataService::scoreVideo).reversed())
                .map(video -> {
                    List<String> keywords = topicDataService.extractKeywords(video.getTitle());
                    if (keywords.isEmpty()) {
                        return null;
                    }
                    String core = String.join(" / ", keywords.subList(0, Math.min(2, keywords.size())));
                    String reason = "播放 "
                            + video.getView()
                            + "、点赞率 "
                            + String.format(Locale.ROOT, "%.2f%%", video.getLikeRate() * 100)
                            + "、估算完播率 "
                            + String.format(Locale.ROOT, "%.2f%%", video.getCompletionRate() * 100)
                            + "、竞争度 "
                            + String.format(Locale.ROOT, "%.6f", video.getCompetitionScore())
                            + "，说明该题材有流量且竞争相对可控。";
                    return new TopicIdea(
                            core + " 的高效做法",
                            reason,
                            topicDataService.pickVideoType(video.getTitle()),
                            keywords,
                            topicDataService.scoreVideo(video)
                    );
                })
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.collectingAndThen(Collectors.toList(), this::dedupeTopIdeas));
    }

    /**
     * 围绕种子选题生成优先候选方向
     * @param seedTopic 种子选题
     * @param videos 视频样本列表
     * @param partitionName 目标分区名称
     * @param upIds 对标 UP 主 ID 列表
     * @return 种子选题候选列表
     */
    private List<TopicIdea> generateSeedTopics(String seedTopic, List<VideoMetrics> videos, String partitionName, List<Integer> upIds) {
        if (seedTopic == null || seedTopic.isBlank()) {
            return List.of();
        }
        String cleaned = cleanSeedTopic(seedTopic);
        if (cleaned.isBlank()) {
            return List.of();
        }
        List<VideoMetrics> relatedVideos = findRelatedVideos(cleaned, videos);
        List<String> keywords = meaningfulSeedKeywords(cleaned);
        if (keywords.isEmpty()) {
            keywords = new ArrayList<>(topicDataService.extractKeywords(cleaned));
        }
        if (keywords.isEmpty()) {
            keywords = List.of(cleaned.substring(0, Math.min(cleaned.length(), 12)));
        }
        String baseStyle = topicDataService.pickVideoType(cleaned);
        if (!relatedVideos.isEmpty()) {
            baseStyle = topicDataService.pickVideoType(relatedVideos.get(0).getTitle());
        }

        List<TopicIdea> ideas = new ArrayList<>();
        List<String[]> candidates = buildSeedCandidates(cleaned, relatedVideos);
        for (int index = 0; index < candidates.size(); index++) {
            String variant = candidates.get(index)[0];
            String topic = candidates.get(index)[1];
            List<String> ideaKeywords = new ArrayList<>(keywords);
            if (!ideaKeywords.contains(variant)) {
                ideaKeywords.add(variant);
            }
            ideas.add(new TopicIdea(
                    topic,
                    buildSeedReason(cleaned, variant, relatedVideos, partitionName, upIds),
                    baseStyle,
                    ideaKeywords.subList(0, Math.min(6, ideaKeywords.size())),
                    100 - index * 3
            ));
        }
        return ideas;
    }

    /**
     * 合并优先选题和兜底选题
     * @param preferred 优先选题列表
     * @param fallback 兜底选题列表
     * @param limit 保留数量上限
     * @return 合并后的选题列表
     */
    private List<TopicIdea> mergeIdeas(List<TopicIdea> preferred, List<TopicIdea> fallback, int limit) {
        List<TopicIdea> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (TopicIdea idea : preferred) {
            String key = idea.getTopic().trim().toLowerCase(Locale.ROOT);
            if (!key.isBlank() && seen.add(key)) {
                result.add(idea);
            }
            if (result.size() >= limit) {
                return result;
            }
        }
        for (TopicIdea idea : fallback) {
            String key = idea.getTopic().trim().toLowerCase(Locale.ROOT);
            if (!key.isBlank() && seen.add(key)) {
                result.add(idea);
            }
            if (result.size() >= limit) {
                return result;
            }
        }
        return result;
    }

    /**
     * 按主题去重并保留靠前创意
     * @param ideas 创意列表
     * @return 去重后的创意列表
     */
    private List<TopicIdea> dedupeTopIdeas(List<TopicIdea> ideas) {
        List<TopicIdea> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (TopicIdea idea : ideas) {
            String key = idea.getTopic().toLowerCase(Locale.ROOT);
            if (seen.add(key)) {
                result.add(idea);
            }
            if (result.size() >= 6) {
                break;
            }
        }
        return result;
    }

    /**
     * 清理种子选题中的噪音文本
     * @param seedTopic 种子选题
     * @return 清理后的选题文本
     */
    private String cleanSeedTopic(String seedTopic) {
        String cleaned = BRACKET_PATTERN.matcher(seedTopic == null ? "" : seedTopic).replaceAll("");
        cleaned = cleaned.replaceAll("\\s+", " ").trim();
        cleaned = cleaned.replaceAll("^[\\-_| ]+|[\\-_| ]+$", "");
        return cleaned.length() > 60 ? cleaned.substring(0, 60) : cleaned;
    }

    /**
     * 根据关键词匹配相关视频样本，按命中关键词数量与长度加权排序
     * @param seedTopic 种子选题
     * @param videos 视频样本列表
     * @return 相关视频列表
     */
    private List<VideoMetrics> findRelatedVideos(String seedTopic, List<VideoMetrics> videos) {
        List<String> keywords = topicDataService.extractKeywords(seedTopic);
        if (keywords.isEmpty()) {
            return List.of();
        }
        List<ScoredVideo> scored = new ArrayList<>();
        for (VideoMetrics video : videos) {
            String title = video.getTitle() == null ? "" : video.getTitle().toLowerCase(Locale.ROOT);
            int relevance = 0;
            for (String keyword : keywords.subList(0, Math.min(6, keywords.size()))) {
                if (title.contains(keyword.toLowerCase(Locale.ROOT))) {
                    relevance += keyword.length();
                }
            }
            if (relevance > 0) {
                scored.add(new ScoredVideo(relevance, topicDataService.scoreVideo(video), video));
            }
        }
        scored.sort(Comparator.comparingInt((ScoredVideo entry) -> entry.relevance)
                .thenComparingDouble(entry -> entry.score)
                .reversed());
        return scored.stream().map(entry -> entry.video).collect(Collectors.toList());
    }

    /**
     * 为种子选题候选生成理由说明
     * @param seedTopic 种子选题
     * @param variant 扩展方向
     * @param relatedVideos 相关视频样本
     * @param partitionName 目标分区名称
     * @param upIds 对标 UP 主 ID 列表
     * @return 选题理由文本
     */
    private String buildSeedReason(String seedTopic, String variant, List<VideoMetrics> relatedVideos, String partitionName, List<Integer> upIds) {
        if (!relatedVideos.isEmpty()) {
            double avgViews = relatedVideos.stream().mapToDouble(VideoMetrics::getView).average().orElse(0);
            double avgLikeRate = relatedVideos.stream().mapToDouble(VideoMetrics::getLikeRate).average().orElse(0);
            double avgCompletionRate = relatedVideos.stream().mapToDouble(VideoMetrics::getCompletionRate).average().orElse(0);
            return "围绕当前链接主题《"
                    + seedTopic
                    + "》做 "
                    + variant
                    + "，命中 "
                    + relatedVideos.size()
                    + " 条相关样本；样本平均播放 "
                    + String.format(Locale.ROOT, "%,d", (long) avgViews)
                    + "、平均点赞率 "
                    + String.format(Locale.ROOT, "%.2f%%", avgLikeRate * 100)
                    + "、估算完播率 "
                    + String.format(Locale.ROOT, "%.2f%%", avgCompletionRate * 100)
                    + "，适合继续做延展内容。";
        }
        String partitionText = partitionName == null || partitionName.isBlank()
                ? properties.getDefaultPartition()
                : properties.normalizePartition(partitionName);
        int peerCount = upIds == null || upIds.isEmpty() ? properties.defaultPeerUpIds().size() : upIds.size();
        return "围绕当前链接主题《"
                + seedTopic
                + "》做 "
                + variant
                + "，优先结合分区 "
                + partitionText
                + " 和 "
                + peerCount
                + " 个同类 UP 样本做延展，避免直接跟全站热榜撞题。";
    }

    /**
     * 从主题自身关键词 + 同方向真实高表现样本标题推导 3 个延展方向。
     * 不再使用写死的赛道模板，同样输入在不同时间、不同样本下会得到与真实市场数据一致的建议。
     *
     * @param cleaned        清理后的种子选题
     * @param relatedVideos  同方向相关视频样本
     * @return 候选方向与选题文本列表
     */
    private List<String[]> buildSeedCandidates(String cleaned, List<VideoMetrics> relatedVideos) {
        List<String[]> candidates = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        List<String> seedKeywords = meaningfulSeedKeywords(cleaned);
        String cleanedLower = cleaned.toLowerCase(Locale.ROOT);

        // 1) 优先采用同方向真实高表现样本的标题写法（与当前主题共享至少一个核心词）
        for (VideoMetrics video : relatedVideos == null ? List.<VideoMetrics>of() : relatedVideos) {
            String title = cleanSeedTopic(video.getTitle() == null ? "" : video.getTitle());
            if (title.length() < 6) {
                continue;
            }
            String titleLower = title.toLowerCase(Locale.ROOT);
            if (titleLower.equals(cleanedLower)) {
                continue;
            }
            boolean shares = seedKeywords.isEmpty()
                    || seedKeywords.stream().anyMatch(keyword -> titleLower.contains(keyword.toLowerCase(Locale.ROOT)));
            if (!shares) {
                continue;
            }
            pushCandidate(candidates, seen, "同方向验证", title);
            if (candidates.size() >= 2) {
                break;
            }
        }

        // 2) 从主题自身核心词组合出结构不同的延展方向
        String subject = compactSeedSubject(seedTitleSubject(cleaned));
        if (subject.isEmpty()) {
            subject = compactSeedSubject(seedTopicSubject(cleaned));
        }
        if (subject.isEmpty()) {
            subject = cleanSeedTopic(cleaned);
        }
        String subjectLower = subject.toLowerCase(Locale.ROOT);
        List<String> extraKeywords = new ArrayList<>();
        for (String keyword : seedKeywords) {
            if (!subjectLower.contains(keyword.toLowerCase(Locale.ROOT))) {
                extraKeywords.add(keyword);
            }
        }

        if (!extraKeywords.isEmpty()) {
            String first = extraKeywords.get(0);
            String second = extraKeywords.size() > 1 ? extraKeywords.get(1) : "";
            String third = extraKeywords.size() > 2 ? extraKeywords.get(2) : "";
            pushCandidate(candidates, seen, "核心切口", subject + "里，" + first + "这一段最值得单独拍清楚");
            if (!second.isEmpty()) {
                pushCandidate(candidates, seen, "对比延伸", "同样是" + subject + "，重点放在" + first + "还是" + second + "，结果会差很多");
            } else {
                pushCandidate(candidates, seen, "对比延伸", "同样是" + subject + "，把" + first + "提前之后整条内容的变化");
            }
            if (!third.isEmpty()) {
                pushCandidate(candidates, seen, "场景深化", subject + "里的" + (second.isEmpty() ? first : second) + "和" + third + "，放在同一条里怎么取舍");
            } else if (!second.isEmpty()) {
                pushCandidate(candidates, seen, "场景深化", subject + "里的" + second + "容易被忽略，但往往决定观感");
            } else {
                pushCandidate(candidates, seen, "场景深化", subject + "里容易被忽略的细节，" + first + "其实还可以再展开");
            }
        } else {
            List<String> pieces = new ArrayList<>(seedKeywords.subList(0, Math.min(3, seedKeywords.size())));
            if (pieces.isEmpty()) {
                pieces.add(subject);
            }
            String anchor = pieces.get(0);
            String second = pieces.size() > 1 ? pieces.get(1) : "";
            if (!second.isEmpty()) {
                pushCandidate(candidates, seen, "节奏变化", subject + "：" + anchor + "和" + second + "的节奏拆成几段来呈现");
                pushCandidate(candidates, seen, "对比呈现", subject + "：" + anchor + "和" + second + "放在同一条里做前后对比");
                pushCandidate(candidates, seen, "场景延伸", subject + "：换一个场景继续拍" + anchor + "，看" + second + "的变化是否依然成立");
            } else {
                pushCandidate(candidates, seen, "节奏变化", subject + "：把" + anchor + "的节奏拆成几段来呈现");
                pushCandidate(candidates, seen, "对比呈现", subject + "：" + anchor + "的前后状态放在同一条里做对比");
                pushCandidate(candidates, seen, "场景延伸", subject + "：换一个场景继续拍" + anchor + "，看效果是否依然成立");
            }
        }
        return candidates.size() > 3 ? candidates.subList(0, 3) : candidates;
    }

    private void pushCandidate(List<String[]> candidates, Set<String> seen, String variant, String topic) {
        String value = cleanSeedTopic(topic);
        String marker = value.toLowerCase(Locale.ROOT);
        if (value.length() < 4 || seen.contains(marker)) {
            return;
        }
        seen.add(marker);
        candidates.add(new String[]{variant, value});
    }

    /**
     * 从种子主题中提取更稳定的主体描述。
     * @param cleaned 清理后的种子选题
     * @return 主题主体文本
     */
    private String seedTopicSubject(String cleaned) {
        for (String marker : TOPIC_SUBJECT_MARKERS) {
            int index = cleaned.indexOf(marker);
            if (index > 0) {
                return cleaned.substring(0, index).replaceAll("^[ ：:，,。]+|[ ：:，,。]+$", "").trim();
            }
        }
        int splitIndex = cleaned.indexOf("：");
        if (splitIndex > 0) {
            return cleaned.substring(0, splitIndex).replace("别直接硬拍", "").replaceAll("^[ ：:，,。]+|[ ：:，,。]+$", "").trim();
        }
        return cleaned;
    }

    /**
     * 把策略型种子主题整理成更适合扩写新方向的主体表达。
     * @param cleaned 清理后的种子选题
     * @return 标题主体文本
     */
    private String seedTitleSubject(String cleaned) {
        String base = seedTopicSubject(cleaned);
        for (String pattern : TITLE_SUBJECT_PATTERNS) {
            base = base.replaceAll(pattern, " ");
        }
        base = base.replaceAll("(视频|内容|账号)$", "");
        base = base.replaceAll("\\s+", " ").replaceAll("^[ ：:，,。]+|[ ：:，,。]+$", "").trim();
        if (base.equals("先做") || base.equals("切口") || base.equals("表达") || base.equals("先做 切口")) {
            return "";
        }
        return base;
    }

    /**
     * 把长句型标题压成更适合继续扩写的主体，避免把整句原题机械拼进后续题材。
     * @param text 主体文本
     * @return 压缩后的主体
     */
    private String compactSeedSubject(String text) {
        String clean = cleanSeedTopic(text);
        if (clean.isEmpty()) {
            return "";
        }
        for (String part : CLAUSE_SPLIT.split(clean)) {
            String value = cleanSeedTopic(part);
            if (value.length() >= 2) {
                return value;
            }
        }
        return clean;
    }

    /**
     * 从主题中提取有区分度的核心关键词（过滤通用词与纯数字）。
     * @param text 原始主题
     * @return 关键词列表
     */
    private List<String> meaningfulSeedKeywords(String text) {
        List<String> keywords = new ArrayList<>();
        for (String keyword : topicDataService.extractKeywords(text)) {
            if (keyword.length() < 2 || keyword.chars().allMatch(Character::isDigit)
                    || GENERIC_SEED_KEYWORDS.contains(keyword)) {
                continue;
            }
            if (!keywords.contains(keyword)) {
                keywords.add(keyword);
            }
        }
        return keywords;
    }

    public record TopicResult(List<TopicIdea> ideas, int sourceCount, List<VideoMetrics> videos, String seedTopic) {
    }

    private record ScoredVideo(int relevance, double score, VideoMetrics video) {
    }
}
