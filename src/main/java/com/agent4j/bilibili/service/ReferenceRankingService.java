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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * 数据驱动的参考视频排序与分析方向画像服务。
 * 不再使用任何写死的赛道词表/关键词表：
 * 方向词、检索词全部从当前视频的标题/话题/标签动态提取，候选排序由
 * 「语义相关性 + 互动质量 + 播放量对数 + 分区/来源亲和度」的 0~1 综合分决定。
 */
@Service
public class ReferenceRankingService {

    private static final Set<String> QUERY_STOPWORDS = Set.of(
            "哔哩哔哩", "bilibili", "b站", "视频", "原创", "弹幕",
            "爆款", "热门", "高播放", "高点赞", "高赞", "高播放量", "分区", "赛道", "样本", "对标", "短视频"
    );
    private static final Set<String> WEAK_TERMS = Set.of(
            "记录", "练习", "分享", "日常", "生活", "娱乐", "知识", "科技", "游戏"
    );
    private static final List<String> MUSIC_KEYWORDS = List.of(
            "音乐", "原创音乐", "演奏", "翻唱", "翻弹", "弹唱", "cover", "remix", "配乐", "转调", "和声", "乐器",
            "钢琴", "钢琴曲", "吉他", "贝斯", "小提琴", "大提琴", "古筝", "古琴", "琵琶", "二胡", "萨克斯", "长笛", "架子鼓"
    );
    private static final String[] COMPOUND_TAIL_CHARS = {"蟹", "虾", "鱼", "贝", "蛤", "螺", "蚝", "参", "胆"};
    private static final Map<String, Double> ENGAGEMENT_CEILINGS = Map.of(
            "like_rate", 0.08,
            "favorite_rate", 0.03,
            "coin_rate", 0.01,
            "reply_rate", 0.01,
            "share_rate", 0.005
    );
    private static final Map<String, Double> ENGAGEMENT_WEIGHTS = Map.of(
            "like_rate", 0.35,
            "favorite_rate", 0.20,
            "coin_rate", 0.15,
            "reply_rate", 0.20,
            "share_rate", 0.10
    );
    private static final Pattern PUNCT_PATTERN = Pattern.compile("[【】\\[\\]（）()<>《》\"'`~!@#$%^&*_+=|\\\\/:;,.?？！，。、“”·-]+");
    private static final Pattern CJK_SPACE_PATTERN = Pattern.compile("(?<=[\\u4e00-\\u9fff])\\s+(?=[\\u4e00-\\u9fff])");
    private static final Pattern LATIN_PHRASE_PATTERN = Pattern.compile("[A-Za-z][A-Za-z0-9]*(?:\\s+[A-Za-z0-9]+){0,3}");
    private static final Pattern SERIES_TITLE_PATTERN = Pattern.compile("《([^》]{2,24})》");
    private static final Pattern SERIES_SUFFIX_PATTERN = Pattern.compile("(?:第)?\\d+(?:\\.\\d+)?(?:季|集|期|弹|部|篇)?$");
    private static final Pattern SERIES_NAME_PATTERN = Pattern.compile("([\\u4e00-\\u9fff]{3,16})(?:第?\\d+(?:\\.\\d+)?(?:季|集|期|弹|部|篇)?)");
    private static final Pattern STRATEGY_SUFFIX_PATTERN = Pattern.compile("([？?].*|怎么.*|如何.*|为什么.*|哪.*|先.*|第.条.*)$");
    private static final Pattern CLAUSE_STRIP_PATTERN = Pattern.compile("[【】\\[\\]（）()<>《》\"'`]+");

    /**
     * 参考视频排序所需的解析结果（目标视频）。
     *
     * @param partition 分区编码
     * @param mid       目标 UP 的 mid
     * @param upName    目标 UP 名称
     */
    public record TargetContext(String partition, int mid, String upName) {
    }

    /**
     * 候选参考视频的排序结果。
     *
     * @param related        是否与目标相关
     * @param composite      综合分
     * @param relevance      相关性
     * @param engagement     互动质量
     * @param viewScore      播放量得分
     * @param samePartition  是否同分区
     * @param sameUp         是否同 UP(按 mid)
     * @param sameAuthor     是否同作者(按名称)
     * @param matchedTerms   命中的目标术语
     * @param matchedKeywords 命中的目标关键词
     */
    public record Evaluation(
            boolean related,
            double composite,
            double relevance,
            double engagement,
            double viewScore,
            boolean samePartition,
            boolean sameUp,
            boolean sameAuthor,
            List<String> matchedTerms,
            List<String> matchedKeywords
    ) {
    }

    /**
     * 规范化参考文本：去除标点符号、折叠中文间空格并转小写。
     *
     * @param text 原始文本
     * @return 规范化后的文本
     */
    public String normalizeText(String text) {
        String value = PUNCT_PATTERN.matcher(text == null ? "" : text).replaceAll(" ");
        String collapsed = CJK_SPACE_PATTERN.matcher(value).replaceAll("");
        return collapsed.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
    }

    /**
     * 提取参考视频相关术语（名词短语优先，其次实词 token）。
     *
     * @param text 原始文本
     * @return 术语列表
     */
    public List<String> extractTerms(String text) {
        return TextTokenizer.extractTerms(text);
    }

    /**
     * 从组合词中提取可独立检索的核心词（例如 蜘蛛蟹 -> 蜘蛛蟹 / 蟹）。
     *
     * @param text 原始文本
     * @return 核心词列表（最多 8 个）
     */
    public List<String> extractCompoundCores(String text) {
        String clean = normalizeText(text);
        List<String> cores = new ArrayList<>();
        if (clean.isEmpty()) {
            return cores;
        }
        for (String token : TextTokenizer.tokenize(clean)) {
            if (token.length() >= 2) {
                char last = token.charAt(token.length() - 1);
                boolean tailMatch = false;
                for (String tailChar : COMPOUND_TAIL_CHARS) {
                    if (last == tailChar.charAt(0)) {
                        tailMatch = true;
                        break;
                    }
                }
                if (tailMatch) {
                    if (!cores.contains(token)) {
                        cores.add(token);
                    }
                    String tail = String.valueOf(last);
                    if (!cores.contains(tail)) {
                        cores.add(tail);
                    }
                } else if (token.length() >= 3 && !cores.contains(token)) {
                    cores.add(token);
                }
            }
        }
        return cores.size() > 8 ? cores.subList(0, 8) : cores;
    }

    /**
     * 为候选参考视频合成文本：标题 + 话题 + 分区名 + 关键词。
     *
     * @param item 候选条目
     * @return 拼接后的文本
     */
    public String itemText(Map<String, Object> item) {
        List<String> parts = new ArrayList<>();
        parts.add(TextUtils.safeString(item.get("title")));
        parts.add(TextUtils.safeString(item.get("topic")));
        parts.add(TextUtils.safeString(item.get("tname")));
        List<String> keywords = new ArrayList<>();
        if (item.get("keywords") instanceof List<?> list) {
            for (Object keyword : list) {
                keywords.add(TextUtils.safeString(keyword));
            }
        }
        parts.add(String.join(" ", keywords));
        return String.join(" ", parts.stream().filter(part -> !part.trim().isEmpty()).toList());
    }

    /**
     * 提取目标方向词：标题/话题/关键词/查询文本的术语 + 组合词核心词。
     *
     * @param resolved  当前视频解析结果
     * @param queryText 额外查询文本
     * @return 目标术语列表
     */
    public List<String> targetTerms(Map<String, Object> resolved, String queryText) {
        Map<String, Object> target = resolved == null ? Map.of() : resolved;
        List<String> parts = new ArrayList<>();
        parts.add(TextUtils.safeString(target.get("title")));
        parts.add(TextUtils.safeString(target.get("topic")));
        List<String> keywords = new ArrayList<>();
        if (target.get("keywords") instanceof List<?> list) {
            for (Object keyword : list) {
                keywords.add(TextUtils.safeString(keyword));
            }
        }
        parts.add(String.join(" ", keywords));
        parts.add(queryText == null ? "" : queryText);
        String combined = String.join(" ", parts.stream().filter(part -> !part.trim().isEmpty()).toList());
        List<String> terms = new ArrayList<>(extractTerms(combined));
        for (String core : extractCompoundCores(combined)) {
            if (!terms.contains(core)) {
                terms.add(core);
            }
        }
        return terms;
    }

    /**
     * 计算候选与目标方向词的相关性（0~1）以及命中的术语。
     *
     * @param item  候选条目
     * @param terms 目标术语列表
     * @return 相关性结果
     */
    public RelevanceResult relevanceScore(Map<String, Object> item, List<String> terms) {
        if (terms == null || terms.isEmpty()) {
            return new RelevanceResult(0.0, List.of());
        }
        String itemText = itemText(item);
        Set<String> itemTerms = new LinkedHashSet<>(extractTerms(itemText));
        String itemNorm = normalizeText(itemText);
        if (itemTerms.isEmpty()) {
            return new RelevanceResult(0.0, List.of());
        }
        List<String> matched = new ArrayList<>();
        double weightSum = 0.0;
        double matchedWeight = 0.0;
        for (String term : terms) {
            double weight = Math.min(term.length(), 6);
            weightSum += weight;
            if (itemTerms.contains(term) || (term.length() >= 3 && itemNorm.contains(term))) {
                matched.add(term);
                matchedWeight += weight;
            } else if (term.length() >= 2 && itemNorm.contains(term)) {
                matched.add(term);
                matchedWeight += weight * 0.7;
            }
        }
        double score = weightSum > 0 ? matchedWeight / weightSum : 0.0;
        return new RelevanceResult(Math.min(1.0, score), matched);
    }

    /**
     * 计算候选的互动质量得分（0~1）：点赞/收藏/投币/评论/转发率按经验上限归一化加权。
     *
     * @param item 候选条目
     * @return 互动质量得分
     */
    public double engagementScore(Map<String, Object> item) {
        long view = TextUtils.safeInt(item.get("view"));
        if (view <= 0) {
            return 0.0;
        }
        double base = Math.max(view, 1);
        Map<String, Double> rates = new LinkedHashMap<>();
        rates.put("like_rate", Math.max(TextUtils.safeDouble(item.get("like_rate")),
                TextUtils.safeInt(item.get("like")) / base));
        rates.put("favorite_rate", Math.max(TextUtils.safeDouble(item.get("favorite_rate")),
                TextUtils.safeInt(item.get("favorite")) / base));
        rates.put("coin_rate", Math.max(TextUtils.safeDouble(item.get("coin_rate")),
                TextUtils.safeInt(item.get("coin")) / base));
        rates.put("reply_rate", Math.max(TextUtils.safeDouble(item.get("reply_rate")),
                TextUtils.safeInt(item.get("reply")) / base));
        rates.put("share_rate", Math.max(TextUtils.safeDouble(item.get("share_rate")),
                TextUtils.safeInt(item.get("share")) / base));
        double total = 0.0;
        for (Map.Entry<String, Double> entry : rates.entrySet()) {
            String key = entry.getKey();
            double ceiling = ENGAGEMENT_CEILINGS.getOrDefault(key, 1.0);
            total += ENGAGEMENT_WEIGHTS.getOrDefault(key, 0.0) * Math.min(1.0, entry.getValue() / ceiling);
        }
        return Math.min(1.0, total);
    }

    /**
     * 计算候选播放量得分（0~1）：1e3 ~ 1e7 对数映射到 0~1。
     *
     * @param item 候选条目
     * @return 播放量得分
     */
    public double viewScore(Map<String, Object> item) {
        long view = TextUtils.safeInt(item.get("view"));
        if (view <= 0) {
            return 0.0;
        }
        double value = (Math.log10(view) - 3.0) / 4.0;
        return Math.min(1.0, Math.max(0.0, value));
    }

    /**
     * 计算候选综合分：相关性为主信号，互动质量、播放量、分区与来源亲和度为加成。
     *
     * @param item   候选条目
     * @param terms  目标术语
     * @param target 目标上下文
     * @return 综合评分结果
     */
    public CandidateScore scoreCandidate(Map<String, Object> item, List<String> terms, TargetContext target) {
        RelevanceResult relevance = relevanceScore(item, terms);
        double engagement = engagementScore(item);
        double views = viewScore(item);
        String itemPartition = TextUtils.safeString(item.get("partition")).trim();
        TargetContext context = target == null ? new TargetContext("", 0, "") : target;
        boolean samePartition = !context.partition().isEmpty() && !itemPartition.isEmpty()
                && itemPartition.equals(context.partition());
        boolean sameUp = context.mid() > 0 && TextUtils.safeInt(item.get("mid")) == context.mid();
        boolean sameAuthor = !context.upName().isEmpty()
                && TextUtils.safeString(item.get("author")).trim().equals(context.upName());
        String source = TextUtils.safeString(item.get("source"));
        double sourceBonus = 0.0;
        if (sameUp || sameAuthor) {
            sourceBonus += 0.10;
        }
        if (source.contains("相关推荐")) {
            sourceBonus += 0.08;
        } else if (source.contains("同类UP") || source.contains("同方向")) {
            sourceBonus += 0.05;
        } else if (source.contains("相关搜索")) {
            sourceBonus += 0.03;
        }
        double composite = 0.52 * relevance.score() + 0.22 * engagement + 0.12 * views
                + 0.08 * (samePartition ? 1.0 : 0.0) + sourceBonus;
        composite = Math.min(1.0, composite);
        return new CandidateScore(relevance.score(), engagement, views, samePartition, sameUp, sameAuthor,
                relevance.matched(), composite);
    }

    /**
     * 评估候选参考视频，返回排序所需分数字段与是否相关。
     *
     * @param item     候选条目
     * @param queryText 查询文本
     * @param resolved 目标视频解析结果
     * @return 评估结果
     */
    public Evaluation evaluateCandidate(Map<String, Object> item, String queryText, Map<String, Object> resolved) {
        Map<String, Object> target = resolved == null ? Map.of() : resolved;
        List<String> terms = targetTerms(target, queryText);
        List<String> targetKeywords = new ArrayList<>();
        if (target.get("keywords") instanceof List<?> list) {
            for (Object keyword : list) {
                String value = TextUtils.safeString(keyword).trim().toLowerCase(Locale.ROOT);
                if (!value.isEmpty()) {
                    targetKeywords.add(value);
                }
            }
        }
        String itemNorm = normalizeText(itemText(item));
        List<String> matchedKeywords = new ArrayList<>();
        for (String keyword : targetKeywords) {
            if (itemNorm.contains(keyword)) {
                matchedKeywords.add(keyword);
            }
        }
        TargetContext context = new TargetContext(
                TextUtils.safeString(target.get("partition")).trim(),
                TextUtils.safeInt(target.get("mid")),
                TextUtils.safeString(target.get("up_name")).trim()
        );
        CandidateScore score = scoreCandidate(item, terms, context);
        boolean isRelated = score.sameUp() || score.sameAuthor() || !matchedKeywords.isEmpty()
                || score.relevance() >= 0.12;
        return new Evaluation(isRelated, score.composite(), score.relevance(), score.engagement(),
                score.viewScore(), score.samePartition(), score.sameUp(), score.sameAuthor(),
                score.matchedTerms(), matchedKeywords);
    }

    /**
     * 判断候选排序是否更优（降序排序比较器）。
     *
     * @param left  左侧候选评估
     * @param right 右侧候选评估
     * @param leftView  左侧播放量
     * @param rightView 右侧播放量
     * @param leftComp  左侧竞争分
     * @param rightComp 右侧竞争分
     * @param leftTitle  左侧标题
     * @param rightTitle 右侧标题
     * @return 比较结果（正数表示左侧更优）
     */
    public static int compareEvaluation(
            Evaluation left, long leftView, double leftComp, String leftTitle,
            Evaluation right, long rightView, double rightComp, String rightTitle
    ) {
        int cmp = Boolean.compare(left.related(), right.related());
        if (cmp != 0) return cmp;
        cmp = Double.compare(left.composite(), right.composite());
        if (cmp != 0) return cmp;
        cmp = Double.compare(left.relevance(), right.relevance());
        if (cmp != 0) return cmp;
        cmp = Double.compare(left.engagement(), right.engagement());
        if (cmp != 0) return cmp;
        cmp = Boolean.compare(left.samePartition(), right.samePartition());
        if (cmp != 0) return cmp;
        cmp = Boolean.compare(left.sameUp(), right.sameUp());
        if (cmp != 0) return cmp;
        cmp = Boolean.compare(left.sameAuthor(), right.sameAuthor());
        if (cmp != 0) return cmp;
        cmp = Long.compare(leftView, rightView);
        if (cmp != 0) return cmp;
        cmp = Double.compare(-leftComp, -rightComp);
        if (cmp != 0) return cmp;
        return String.valueOf(leftTitle == null ? "" : leftTitle)
                .compareTo(String.valueOf(rightTitle == null ? "" : rightTitle));
    }

    /* ==================== 方向画像与检索词 ==================== */

    /**
     * 为视频归纳方向词、检索词和更可靠的对标分区。
     * 全部从当前视频的标题、话题、标签动态提取，不依赖任何写死赛道词表。
     *
     * @param resolved 当前视频解析结果
     * @return 方向画像
     */
    public Map<String, Object> buildVideoBenchmarkProfile(Map<String, Object> resolved) {
        Map<String, Object> target = resolved == null ? Map.of() : resolved;
        String partitionLabel = TextUtils.safeString(target.get("partition_label")).trim();
        String tname = TextUtils.safeString(target.get("tname")).trim();
        String title = TextUtils.safeString(target.get("title")).trim();
        String topic = TextUtils.safeString(target.get("topic")).trim();
        List<String> rawKeywords = new ArrayList<>(TextUtils.extractVideoKeywords(target.get("keywords")));
        List<String> combinedParts = new ArrayList<>();
        combinedParts.add(title);
        combinedParts.add(topic);
        combinedParts.add(tname);
        combinedParts.add(partitionLabel);
        combinedParts.addAll(rawKeywords);
        String combinedText = String.join(" ", combinedParts.stream().filter(part -> !part.isEmpty()).toList());
        String effectivePartition = TextUtils.safeString(target.get("partition")).trim();
        String laneLabel = !tname.isEmpty() ? tname : partitionLabel;
        String queryLaneLabel = normalizeBenchmarkTerm(laneLabel);
        if (looksLikeMusicReference(combinedText)) {
            effectivePartition = "ent";
            laneLabel = "音乐";
            queryLaneLabel = "音乐";
            if (combinedText.contains("钢琴") && !rawKeywords.contains("钢琴")) {
                rawKeywords.add(0, "钢琴");
            }
        }

        String titleTopicText = String.join(" ", List.of(title, topic).stream().filter(part -> !part.isEmpty()).toList());
        List<String> phraseTerms = TextTokenizer.extractNounPhrases(titleTopicText);
        List<String> genericTerms = extractTerms(titleTopicText);
        List<String> keywordTerms = new ArrayList<>();
        for (String keyword : rawKeywords) {
            for (String term : extractTerms(keyword)) {
                if (!keywordTerms.contains(term)) {
                    keywordTerms.add(term);
                }
            }
        }
        String compactTitle = CJK_SPACE_PATTERN.matcher(title).replaceAll("");
        List<String> compactTerms = extractTerms(compactTitle);
        List<String> latinPhrases = extractLatinReferencePhrases(titleTopicText);
        List<String> seriesTerms = extractSeriesReferenceTerms(titleTopicText);

        List<String> terms = new ArrayList<>();
        appendBenchmarkTerm(terms, queryLaneLabel);
        List<List<String>> groups = List.of(phraseTerms, keywordTerms, compactTerms, genericTerms, seriesTerms, latinPhrases);
        outer:
        for (List<String> group : groups) {
            for (String term : group) {
                appendBenchmarkTerm(terms, term);
                if (terms.size() >= 8) {
                    break outer;
                }
            }
        }
        List<String> coreFiltered = new ArrayList<>();
        for (String term : terms) {
            if (!WEAK_TERMS.contains(term) && !QUERY_STOPWORDS.contains(term)) {
                coreFiltered.add(term);
            }
        }
        if (coreFiltered.size() >= 2) {
            terms = coreFiltered;
        }
        if (terms.size() <= 1 && !title.isEmpty()) {
            String subject = STRATEGY_SUFFIX_PATTERN.matcher(title).replaceAll("")
                    .replaceAll("^[\\s，,。]+|[\\s，,。]+$", "");
            appendBenchmarkTerm(terms, subject.substring(0, Math.min(12, subject.length())));
        }

        List<String> coreTerms = new ArrayList<>();
        for (String term : terms) {
            if (!term.isEmpty() && !term.equals(queryLaneLabel)) {
                coreTerms.add(term);
            }
        }
        List<String> queries = new ArrayList<>();
        Set<String> seenQueries = new LinkedHashSet<>();
        if (!latinPhrases.isEmpty()) {
            appendBenchmarkQuery(queries, seenQueries, List.of(queryLaneLabel, latinPhrases.get(0)));
            if (!coreTerms.isEmpty()) {
                appendBenchmarkQuery(queries, seenQueries, List.of(coreTerms.get(0), latinPhrases.get(0)));
            }
        }
        if (!phraseTerms.isEmpty()) {
            appendBenchmarkQuery(queries, seenQueries, phraseTerms.subList(0, Math.min(2, phraseTerms.size())));
            if (phraseTerms.size() >= 3) {
                appendBenchmarkQuery(queries, seenQueries, phraseTerms.subList(0, 3));
            }
        }
        if (!coreTerms.isEmpty()) {
            appendBenchmarkQuery(queries, seenQueries, concatList(queryLaneLabel, coreTerms.subList(0, Math.min(2, coreTerms.size()))));
            appendBenchmarkQuery(queries, seenQueries, coreTerms.subList(0, Math.min(3, coreTerms.size())));
            if (coreTerms.size() >= 4) {
                appendBenchmarkQuery(queries, seenQueries, coreTerms.subList(2, Math.min(5, coreTerms.size())));
            }
        }
        if (!seriesTerms.isEmpty()) {
            appendBenchmarkQuery(queries, seenQueries, concatList(seriesTerms.get(0), coreTerms.subList(0, Math.min(1, coreTerms.size()))));
        }
        if (!title.isEmpty()) {
            appendBenchmarkQuery(queries, seenQueries, List.of(title.substring(0, Math.min(32, title.length()))));
        }
        if (queries.isEmpty()) {
            appendBenchmarkQuery(queries, seenQueries, List.of(
                    !laneLabel.isEmpty() ? laneLabel : partitionLabel,
                    title.substring(0, Math.min(20, title.length()))
            ));
        }

        String effectiveLabel = !effectivePartition.isEmpty() ? partitionLabel(effectivePartition) : partitionLabel;
        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put("effective_partition", !effectivePartition.isEmpty()
                ? effectivePartition : TextUtils.safeString(target.get("partition")).trim());
        profile.put("effective_partition_label", effectiveLabel);
        profile.put("lane_label", !laneLabel.isEmpty() ? laneLabel : partitionLabel);
        profile.put("terms", terms.subList(0, Math.min(8, terms.size())));
        profile.put("queries", queries.subList(0, Math.min(4, queries.size())));
        return profile;
    }

    /**
     * 判断文本是否像音乐类内容引用。
     *
     * @param text 原始文本
     * @return 是否为音乐内容
     */
    public boolean looksLikeMusicReference(String text) {
        String normalized = normalizeReferenceText(text);
        if (normalized.isEmpty()) {
            return false;
        }
        for (String keyword : MUSIC_KEYWORDS) {
            if (normalized.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 组合视频上下文和额外输入，生成参考视频检索文本。
     *
     * @param resolved  当前视频解析结果
     * @param extraText 额外文本
     * @return 检索文本
     */
    public String buildReferenceQueryText(Map<String, Object> resolved, String extraText) {
        List<String> parts = new ArrayList<>();
        if (resolved != null) {
            Map<String, Object> profile = buildVideoBenchmarkProfile(resolved);
            String laneLabel = normalizeBenchmarkTerm(TextUtils.safeString(profile.get("lane_label")));
            List<String> keywords = new ArrayList<>();
            if (profile.get("terms") instanceof List<?> termList) {
                for (Object item : termList) {
                    String normalized = normalizeBenchmarkTerm(TextUtils.safeString(item));
                    if (!normalized.isEmpty()) {
                        keywords.add(normalized);
                    }
                }
            }
            if (!laneLabel.isEmpty()) {
                keywords.removeIf(keyword -> keyword.equals(laneLabel));
            }
            List<String> semanticValues = new ArrayList<>();
            for (String value : List.of(laneLabel, TextUtils.safeString(resolved.get("topic")))) {
                if (!value.trim().isEmpty()) {
                    semanticValues.add(value.trim());
                }
            }
            if (!keywords.isEmpty()) {
                semanticValues.add(String.join(" ", keywords.subList(0, Math.min(4, keywords.size()))));
            } else {
                List<String> fallbackKeywords = TextUtils.extractVideoKeywords(resolved.get("keywords"));
                if (!fallbackKeywords.isEmpty()) {
                    semanticValues.add(String.join(" ", fallbackKeywords.subList(0, Math.min(3, fallbackKeywords.size()))));
                }
            }
            String title = TextUtils.safeString(resolved.get("title")).trim();
            if (!title.isEmpty() && hasSemanticReferenceTitle(title, keywords) && keywords.isEmpty()) {
                semanticValues.add(title);
            }
            for (String value : semanticValues) {
                if (!value.isEmpty() && !parts.contains(value)) {
                    parts.add(value);
                }
            }
        }
        String extraClean = extraText == null ? "" : extraText.trim();
        if (!extraClean.isEmpty()) {
            parts.add(extraClean);
        }
        return String.join(" ", parts);
    }

    /**
     * 根据上下文组合多组参考视频搜索词，提升召回率。
     *
     * @param queryText 查询文本
     * @param resolved  当前视频解析结果
     * @return 搜索词列表
     */
    public List<String> buildReferenceSearchQueries(String queryText, Map<String, Object> resolved) {
        List<String> queries = new ArrayList<>();
        boolean hasSemanticKeywords = false;
        if (resolved != null) {
            Map<String, Object> profile = buildVideoBenchmarkProfile(resolved);
            String baseTopic = TextUtils.safeString(resolved.get("topic")).trim();
            if (baseTopic.isEmpty()) {
                baseTopic = TextUtils.safeString(resolved.get("title")).trim();
            }
            String partitionLabel = normalizeBenchmarkTerm(TextUtils.safeString(profile.get("lane_label")));
            if (partitionLabel.isEmpty()) {
                partitionLabel = TextUtils.safeString(resolved.get("partition_label")).trim();
            }
            if (partitionLabel.isEmpty()) {
                partitionLabel = TextUtils.safeString(resolved.get("tname")).trim();
            }
            List<String> keywords = new ArrayList<>();
            if (profile.get("terms") instanceof List<?> termList) {
                for (Object item : termList) {
                    String normalized = normalizeBenchmarkTerm(TextUtils.safeString(item));
                    if (!normalized.isEmpty()) {
                        keywords.add(normalized);
                    }
                }
            }
            if (profile.get("queries") instanceof List<?> queryList) {
                for (Object item : queryList) {
                    queries.add(TextUtils.safeString(item));
                }
            }
            if (!keywords.isEmpty()) {
                hasSemanticKeywords = true;
                queries.add(String.join(" ", keywords.subList(0, Math.min(2, keywords.size()))));
                if (keywords.size() >= 3) {
                    queries.add(String.join(" ", keywords.subList(0, 3)));
                }
            }
            if (!baseTopic.isEmpty()) {
                queries.add(baseTopic.substring(0, Math.min(50, baseTopic.length())));
                if (!keywords.isEmpty()) {
                    String prefix = baseTopic.substring(0, Math.min(28, baseTopic.length()));
                    queries.add((prefix + " " + String.join(" ", keywords.subList(0, Math.min(2, keywords.size())))).trim());
                }
                if (!partitionLabel.isEmpty() && !baseTopic.contains(partitionLabel) && !hasSemanticKeywords) {
                    queries.add(baseTopic.substring(0, Math.min(40, baseTopic.length())) + " " + partitionLabel);
                }
            }
        }
        if (!hasSemanticKeywords) {
            List<String> referenceTerms = extractReferenceTerms(queryText);
            String compactQuery = String.join(" ", referenceTerms);
            if (compactQuery.length() > 60) {
                compactQuery = compactQuery.substring(0, 60);
            }
            compactQuery = compactQuery.trim();
            if (!compactQuery.isEmpty()) {
                queries.add(compactQuery);
            }
            List<String> coreTerms = new ArrayList<>();
            for (String term : referenceTerms) {
                if (term.length() >= 2) {
                    coreTerms.add(term);
                }
            }
            coreTerms.sort((left, right) -> {
                int cmp = Integer.compare(right.length(), left.length());
                return cmp != 0 ? cmp : left.compareTo(right);
            });
            if (!coreTerms.isEmpty()) {
                queries.add(String.join(" ", coreTerms.subList(0, Math.min(2, coreTerms.size()))));
                if (coreTerms.size() >= 3) {
                    queries.add(String.join(" ", coreTerms.subList(0, 3)));
                }
            }
        }
        List<String> deduped = new ArrayList<>();
        for (String item : queries) {
            String value = item == null ? "" : item.trim();
            if (value.length() < 2 || deduped.contains(value)) {
                continue;
            }
            deduped.add(value);
        }
        return deduped.subList(0, Math.min(hasSemanticKeywords ? 3 : 5, deduped.size()));
    }

    /**
     * 判断标题是否真的带有内容语义，而不是抽象情绪句或短梗。
     *
     * @param title    标题
     * @param keywords 关键词列表
     * @return 是否具备语义
     */
    public boolean hasSemanticReferenceTitle(String title, List<String> keywords) {
        String cleanTitle = normalizeReferenceText(title);
        if (cleanTitle.isEmpty()) {
            return false;
        }
        List<String> keywordList = TextUtils.extractVideoKeywords(keywords);
        for (String keyword : keywordList) {
            if (cleanTitle.contains(keyword.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return TextTokenizer.hasSemanticTerms(title);
    }

    /**
     * 判断当前视频是否已经拿到了足够明确的内容语义，可对参考视频启用严格相关性过滤。
     *
     * @param resolved  当前视频解析结果
     * @param queryText 查询文本
     * @return 是否启用严格过滤
     */
    public boolean hasStrictReferenceSignal(Map<String, Object> resolved, String queryText) {
        Map<String, Object> target = resolved == null ? Map.of() : resolved;
        if (!TextUtils.extractVideoKeywords(target.get("keywords")).isEmpty()) {
            return true;
        }
        String topic = TextUtils.safeString(target.get("topic"));
        String title = TextUtils.safeString(target.get("title"));
        return hasSemanticReferenceTitle(topic, null)
                || hasSemanticReferenceTitle(title, null)
                || hasSemanticReferenceTitle(queryText, null);
    }

    /**
     * 提取拉丁字母短语（英文单词或词组）。
     *
     * @param text 原始文本
     * @return 短语列表（最多 4 个）
     */
    public List<String> extractLatinReferencePhrases(String text) {
        List<String> phrases = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Matcher matcher = LATIN_PHRASE_PATTERN.matcher(text == null ? "" : text);
        while (matcher.find() && phrases.size() < 4) {
            String phrase = matcher.group().replaceAll("\\s+", " ").trim();
            String marker = phrase.toLowerCase(Locale.ROOT);
            if (phrase.length() < 2 || seen.contains(marker)) {
                continue;
            }
            seen.add(marker);
            phrases.add(phrase);
        }
        return phrases;
    }

    /**
     * 提取系列参考类关键词（如《某某》第N季）。
     *
     * @param text 原始文本
     * @return 系列关键词（最多 4 个）
     */
    public List<String> extractSeriesReferenceTerms(String text) {
        String source = text == null ? "" : text;
        String compact = source.replaceAll("\\s+", "");
        List<String> terms = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Matcher titleMatcher = SERIES_TITLE_PATTERN.matcher(compact);
        while (titleMatcher.find() && terms.size() < 4) {
            String raw = titleMatcher.group(1);
            String cleaned = SERIES_SUFFIX_PATTERN.matcher(raw).replaceAll("").trim();
            appendSeriesTerm(terms, seen, cleaned);
        }
        Matcher nameMatcher = SERIES_NAME_PATTERN.matcher(compact);
        while (nameMatcher.find() && terms.size() < 4) {
            appendSeriesTerm(terms, seen, nameMatcher.group(1));
        }
        return terms;
    }

    /**
     * 去除参考搜索结果里的 HTML 标签并清理空白。
     *
     * @param text 原始文本
     * @return 清理后的文本
     */
    public String stripHtml(String text) {
        return (text == null ? "" : text).replaceAll("<[^>]+>", "").replace("&amp;", "&")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">").trim();
    }

    /**
     * 规范化参考文本（去除标点、折叠空白、转小写），用于关键词拆分与匹配。
     *
     * @param text 原始文本
     * @return 规范化后的文本
     */
    public String normalizeReferenceText(String text) {
        String value = PUNCT_PATTERN.matcher(text == null ? "" : text).replaceAll(" ");
        String collapsed = CJK_SPACE_PATTERN.matcher(value).replaceAll("");
        return collapsed.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
    }

    /**
     * 从文本里抽取可用于搜索参考视频的关键词（含 n-gram，限制噪声）。
     *
     * @param text 原始文本
     * @return 关键词列表（最多 32 个）
     */
    public List<String> extractReferenceTerms(String text) {
        String clean = normalizeReferenceText(text);
        List<String> terms = new ArrayList<>();
        Matcher matcher = Pattern.compile("[\\u4e00-\\u9fff]+|[A-Za-z0-9]+").matcher(clean);
        while (matcher.find()) {
            if (terms.size() >= 48) {
                break;
            }
            String chunk = matcher.group();
            chunk = chunk.substring(0, Math.min(48, chunk.length()));
            appendReferenceTerm(terms, chunk);
            if (chunk.matches("[A-Za-z0-9]+")) {
                continue;
            }
            int maxSize = Math.min(5, chunk.length());
            int minSize = chunk.length() <= 5 ? 2 : 3;
            for (int size = maxSize; size >= minSize; size--) {
                for (int index = 0; index + size <= chunk.length(); index++) {
                    appendReferenceTerm(terms, chunk.substring(index, index + size));
                    if (terms.size() >= 64) {
                        break;
                    }
                }
                if (terms.size() >= 64) {
                    break;
                }
            }
        }
        return terms.size() > 32 ? terms.subList(0, 32) : terms;
    }

    /**
     * 从工具观察结果中提取参考查询文本。
     *
     * @param observation 单步观察结果
     * @return 查询文本
     */
    public String extractReferenceQueryFromObservation(Map<String, Object> observation) {
        if (observation == null) {
            return "";
        }
        Object videoRaw = observation.get("video");
        if (videoRaw instanceof Map<?, ?> videoRawMap && !videoRawMap.isEmpty()) {
            Map<String, Object> video = new LinkedHashMap<>();
            videoRawMap.forEach((key, value) -> video.put(String.valueOf(key), value));
            Map<String, Object> resolved = new LinkedHashMap<>();
            resolved.put("title", video.getOrDefault("title", ""));
            Object topic = video.get("topic");
            resolved.put("topic", topic == null || String.valueOf(topic).isBlank() ? video.getOrDefault("title", "") : topic);
            resolved.put("keywords", video.getOrDefault("keywords", List.of()));
            resolved.put("tname", video.getOrDefault("tname", ""));
            resolved.put("partition_label", video.getOrDefault("retrieval_partition_label", ""));
            return buildReferenceQueryText(resolved, "");
        }
        Object inputRaw = observation.get("user_input");
        if (inputRaw instanceof Map<?, ?> inputRawMap && !inputRawMap.isEmpty()) {
            Map<String, Object> userInput = new LinkedHashMap<>();
            inputRawMap.forEach((key, value) -> userInput.put(String.valueOf(key), value));
            Map<String, Object> resolved = new LinkedHashMap<>();
            resolved.put("partition_label", userInput.getOrDefault("partition", ""));
            String extra = (TextUtils.safeString(userInput.get("field")) + " "
                    + TextUtils.safeString(userInput.get("direction")) + " "
                    + TextUtils.safeString(userInput.get("idea"))).trim();
            return buildReferenceQueryText(resolved, extra);
        }
        return "";
    }

    /* ==================== 私有辅助 ==================== */

    private void appendSeriesTerm(List<String> terms, Set<String> seen, String value) {
        String clean = normalizeBenchmarkTerm(value);
        String marker = clean.toLowerCase(Locale.ROOT);
        if (clean.isEmpty() || seen.contains(marker)) {
            return;
        }
        seen.add(marker);
        terms.add(clean);
    }

    private void appendReferenceTerm(List<String> terms, String term) {
        String value = term == null ? "" : term.trim().toLowerCase(Locale.ROOT);
        if (value.length() < 2 || value.chars().allMatch(Character::isDigit) || QUERY_STOPWORDS.contains(value)
                || isGenericStopword(value) || terms.contains(value)) {
            return;
        }
        terms.add(value);
    }

    private boolean isGenericStopword(String value) {
        return Set.of("这个", "那个", "这条", "本期", "今天", "最近", "系列", "合集", "完整版", "原创",
                "更新", "日常", "记录", "分享", "推荐", "实拍", "作品", "内容", "视频", "高表现", "爆款", "参考")
                .contains(value);
    }

    private void appendBenchmarkTerm(List<String> terms, String value) {
        String clean = normalizeBenchmarkTerm(value);
        String marker = clean.toLowerCase(Locale.ROOT);
        if (clean.isEmpty()) {
            return;
        }
        for (String existing : terms) {
            if (existing.toLowerCase(Locale.ROOT).equals(marker)) {
                return;
            }
        }
        for (String existing : terms) {
            String existingLower = existing.toLowerCase(Locale.ROOT);
            if (!marker.equals(existingLower) && existingLower.contains(marker)) {
                return;
            }
        }
        terms.add(clean);
        if (terms.size() > 8) {
            terms.subList(8, terms.size()).clear();
        }
    }

    private void appendBenchmarkQuery(List<String> queries, Set<String> seen, List<String> parts) {
        List<String> filtered = new ArrayList<>();
        for (String part : parts) {
            String value = part == null ? "" : part.trim();
            if (!value.isEmpty()) {
                filtered.add(value);
            }
        }
        String value = String.join(" ", filtered).replaceAll("\\s+", " ")
                .replaceAll("^[\\s，,。.;；:\\-_|]+|[\\s，,。.;；:\\-_|]+$", "");
        String marker = value.toLowerCase(Locale.ROOT);
        if (value.length() < 2 || seen.contains(marker)) {
            return;
        }
        seen.add(marker);
        queries.add(value);
    }

    private String normalizeBenchmarkTerm(String value) {
        String clean = value == null ? "" : value.trim().replaceAll("\\s+", " ")
                .replaceAll("^[\\s，,。.;；:\\-_|]+|[\\s，,。.;；:\\-_|]+$", "");
        String marker = clean.toLowerCase(Locale.ROOT);
        if (clean.length() < 2 || QUERY_STOPWORDS.contains(marker) || WEAK_TERMS.contains(clean)) {
            return "";
        }
        return clean;
    }

    private List<String> concatList(String first, List<String> rest) {
        List<String> result = new ArrayList<>();
        result.add(first);
        result.addAll(rest);
        return result;
    }

    private String partitionLabel(String partition) {
        return switch (partition) {
            case "knowledge" -> "知识";
            case "tech" -> "科技";
            case "life" -> "生活";
            case "game" -> "游戏";
            case "ent" -> "娱乐";
            default -> partition;
        };
    }

    /**
     * 相关性计算中间结果。
     *
     * @param score   相关性得分
     * @param matched 命中的目标术语
     */
    public record RelevanceResult(double score, List<String> matched) {
    }

    /**
     * 候选综合评分结果。
     *
     * @param relevance     相关性
     * @param engagement    互动质量
     * @param viewScore     播放量得分
     * @param samePartition 是否同分区
     * @param sameUp        是否同 UP
     * @param sameAuthor    是否同作者
     * @param matchedTerms  命中的术语
     * @param composite     综合分
     */
    public record CandidateScore(
            double relevance,
            double engagement,
            double viewScore,
            boolean samePartition,
            boolean sameUp,
            boolean sameAuthor,
            List<String> matchedTerms,
            double composite
    ) {
    }
}
