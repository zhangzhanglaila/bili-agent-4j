package com.agent4j.bilibili.service;

import com.agent4j.bilibili.model.OptimizationSuggestion;
import com.agent4j.bilibili.model.VideoMetrics;
import com.agent4j.bilibili.repository.VideoMetricRepository;
import com.agent4j.bilibili.util.JsonUtils;
import com.agent4j.bilibili.util.TextTokenizer;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * 视频优化服务：拉取视频指标并用规则诊断 + LLM 增强输出优化建议。
 * 规则模式全部围绕真实数据生成：中位数对标、多维度互动率诊断、基于原标题结构的标题改写。
 */
@Service
public class OptimizationService {

    private static final Pattern EPISODE_PREFIX = Pattern.compile("^(第\\s*\\d+\\s*期)[：:\\s-]*");
    private static final Pattern COMMA_SPLIT = Pattern.compile("[，,。；;]");
    private static final Pattern DETAIL_SPLIT = Pattern.compile("[+＋|｜/、，,]");
    private static final Pattern LEADING_PRONOUN = Pattern.compile("^(你的|我的|我们|你们)");
    private static final Pattern TAIL_QUESTION = Pattern.compile("(怎么|如何|为什么|教程|攻略|技巧|方法)$");
    private static final Pattern CHINESE_NGRAM = Pattern.compile("[\\u4e00-\\u9fff]{2,}");

    private final VideoResolverService videoResolverService;
    private final VideoMetricRepository repository;
    private final LlmClientService llmClientService;

    /**
     * 创建视频优化服务。
     *
     * @param videoResolverService 视频解析服务
     * @param repository          视频指标仓库
     * @param llmClientService    LLM 客户端服务
     */
    public OptimizationService(VideoResolverService videoResolverService, VideoMetricRepository repository, LlmClientService llmClientService) {
        this.videoResolverService = videoResolverService;
        this.repository = repository;
        this.llmClientService = llmClientService;
    }

    /**
     * 围绕目标视频生成优化建议。
     * 输出诊断结论、标题优化、封面建议和内容方向。
     *
     * @param bvId            目标视频 BV 号
     * @param benchmarkVideos 对标视频列表
     * @return 视频优化建议
     */
    public OptimizationSuggestion run(String bvId, List<VideoMetrics> benchmarkVideos) {
        VideoMetrics current = fetchVideoMetrics(bvId);
        List<VideoMetrics> benchmarks = benchmarkVideos == null ? List.of() : benchmarkVideos;
        List<Map<String, Object>> history = repository.getHistory(bvId, 5);
        RuleDiagnosis rules = ruleBasedDiagnosis(current, benchmarks);
        List<String> benchmarkTitles = new ArrayList<>();
        for (VideoMetrics video : benchmarks) {
            if (video != null && video.getTitle() != null && !video.getTitle().isBlank()) {
                benchmarkTitles.add(video.getTitle());
            }
        }
        List<String> fallbackTitles = buildFallbackTitles(current.getTitle(), benchmarkTitles);

        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("diagnosis", rules.diagnosis());
        fallback.put("optimized_titles", fallbackTitles);
        fallback.put("cover_suggestion", "封面突出主体画面和结果词，使用高反差底色 + 6-10 字大字标题。");
        fallback.put("content_suggestions", rules.contentSuggestions());

        String benchmarkSummary = "历史记录 "
                + history.size()
                + " 条；对比样本 "
                + benchmarks.size()
                + " 条；当前播放 "
                + String.format(Locale.ROOT, "%,d", current.getView())
                + "，点赞率 "
                + String.format(Locale.ROOT, "%.2f%%", current.getLikeRate() * 100)
                + "，估算完播率 "
                + String.format(Locale.ROOT, "%.2f%%", current.getCompletionRate() * 100)
                + "。";

        JsonNode data = llmClientService.invokeJson(
                "你是 B 站增长顾问，请基于数据输出可执行优化建议。",
                "当前视频标题：" + current.getTitle() + "\n"
                        + "当前数据：播放 " + current.getView()
                        + "，点赞 " + current.getLike()
                        + "，投币 " + current.getCoin()
                        + "，收藏 " + current.getFavorite()
                        + "，评论 " + current.getReply()
                        + "，转发 " + current.getShare()
                        + "，时长 " + current.getDuration()
                        + " 秒，估算完播率 " + String.format(Locale.ROOT, "%.2f%%", current.getCompletionRate() * 100)
                        + "。\n规则诊断：" + rules.diagnosis()
                        + "\n基准总结：" + benchmarkSummary
                        + "\n请返回 JSON，字段包含 diagnosis, optimized_titles(2个), cover_suggestion, content_suggestions(数组)。"
                        + "优化建议必须对应上面规则诊断中提到的具体指标短板；标题必须贴合原视频题材和口吻，不要提问句、不要套用通用模板。",
                fallback
        );

        OptimizationSuggestion result = new OptimizationSuggestion();
        result.setBvId(bvId);
        result.setDiagnosis(JsonUtils.text(data, "diagnosis").isBlank() ? rules.diagnosis() : JsonUtils.text(data, "diagnosis"));
        result.setOptimizedTitles(normalizeOptimizedTitles(readStringList(data.get("optimized_titles"), fallbackTitles), fallbackTitles));
        result.setCoverSuggestion(JsonUtils.text(data, "cover_suggestion").isBlank()
                ? String.valueOf(fallback.get("cover_suggestion")) : JsonUtils.text(data, "cover_suggestion"));
        result.setContentSuggestions(readStringList(data.get("content_suggestions"), rules.contentSuggestions()));
        result.setBenchmarkSummary(benchmarkSummary);
        result.setRawText(data.toString());
        return result;
    }

    /**
     * 构造基于视频真实数据与对标样本的规则优化结果（规则模式 / LLM 不可用时的确定性输出）。
     * 直接基于已解析的 resolved 数据与同方向对标样本给出建议，无需再次请求视频接口。
     *
     * @param resolved        当前视频解析结果
     * @param diagnosis       视频诊断结果
     * @param benchmarkVideos 同方向对标样本（Map 列表或 VideoMetrics 列表）
     * @return 优化建议 payload（diagnosis / optimized_titles / cover_suggestion / content_suggestions）
     */
    public Map<String, Object> buildRuleOptimizationPayload(
            Map<String, Object> resolved,
            Map<String, Object> diagnosis,
            List<?> benchmarkVideos
    ) {
        Map<String, Object> target = resolved == null ? Map.of() : resolved;
        Map<String, Object> performance = diagnosis == null ? Map.of() : diagnosis;
        String title = TextUtils.safeString(target.get("title")).trim();
        List<String> benchmarkTitles = new ArrayList<>();
        for (Object item : benchmarkVideos == null ? List.of() : benchmarkVideos) {
            String value = "";
            if (item instanceof Map<?, ?> map) {
                Object raw = map.get("title");
                value = raw == null ? "" : String.valueOf(raw);
            } else if (item instanceof VideoMetrics metrics) {
                value = metrics.getTitle() == null ? "" : metrics.getTitle();
            }
            value = value.trim();
            if (!value.isEmpty()) {
                benchmarkTitles.add(value);
            }
        }
        List<String> weakPoints = new ArrayList<>(TextUtils.normalizeTextList(performance.get("weaknesses"), 0));
        List<String> actions = new ArrayList<>(TextUtils.normalizeTextList(performance.get("improvement_actions"), 0));
        Map<String, Object> insights = performance.get("benchmark_insights") instanceof Map<?, ?> rawInsights
                ? toMap(rawInsights) : Map.of();
        List<String> titleGap = new ArrayList<>(TextUtils.normalizeTextList(insights.get("title_gap"), 0));

        List<String> diagnosisParts = new ArrayList<>();
        for (int index = 0; index < Math.min(2, weakPoints.size()); index++) {
            diagnosisParts.add(trimEnd(weakPoints.get(index)));
        }
        if (!titleGap.isEmpty()) {
            diagnosisParts.add(trimEnd(titleGap.get(0)));
        }
        String diagnosisText = String.join("；", diagnosisParts.stream().filter(part -> !part.isEmpty()).toList());
        if (diagnosisText.isEmpty()) {
            diagnosisText = trimEnd(TextUtils.safeString(performance.get("summary")));
        }
        if (diagnosisText.isEmpty()) {
            diagnosisText = "当前未拿到足够对标数据，建议先基于现有指标优化标题和封面。";
        }

        List<String> fallbackTitles = buildFallbackTitles(title, benchmarkTitles);
        List<String> contentSuggestions = new ArrayList<>(TextUtils.mergeTextLists(5, actions, titleGap));
        if (contentSuggestions.isEmpty()) {
            contentSuggestions = List.of("保持当前内容结构，优先测试标题措辞和封面文案。");
        }
        String topPeerTitle = "";
        if (insights.get("top_peers") instanceof List<?> topPeers) {
            for (Object peer : topPeers) {
                if (peer instanceof Map<?, ?> peerMap) {
                    String peerTitle = TextUtils.safeString(peerMap.get("title")).trim();
                    if (!peerTitle.isEmpty()) {
                        topPeerTitle = peerTitle;
                        break;
                    }
                }
            }
        }
        String coverSuggestion = !topPeerTitle.isEmpty()
                ? "对标《" + topPeerTitle + "》的封面构图：保留一个主体画面，配 6-10 字结果型文案。"
                : "封面保留一个主体画面 + 6-10 字结果型文案，别把说明文字堆满画面。";

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("diagnosis", diagnosisText);
        payload.put("optimized_titles", fallbackTitles);
        payload.put("cover_suggestion", coverSuggestion);
        payload.put("content_suggestions", contentSuggestions);
        return payload;
    }

    /**
     * 获取或估算目标视频的当前指标。
     *
     * @param bvId 目标视频 BV 号
     * @return 当前视频指标
     */
    public VideoMetrics fetchVideoMetrics(String bvId) {
        try {
            Map<String, Object> info = videoResolverService.fetchVideoInfo("https://www.bilibili.com/video/" + bvId, bvId);
            Map<String, Object> owner = map(info.get("owner"));
            Map<String, Object> stat = map(info.get("stat"));
            int duration = intValue(info.get("duration"));
            int view = intValue(stat.get("view"));
            int like = intValue(stat.get("like"));
            int coin = intValue(stat.get("coin"));
            int favorite = intValue(stat.get("favorite"));

            VideoMetrics metrics = new VideoMetrics();
            metrics.setBvid(bvId);
            metrics.setTitle(String.valueOf(info.getOrDefault("title", "未知视频")));
            metrics.setAuthor(String.valueOf(owner.getOrDefault("name", "未知UP")));
            metrics.setMid(intValue(owner.get("mid")));
            metrics.setView(view);
            metrics.setLike(like);
            metrics.setCoin(coin);
            metrics.setFavorite(favorite);
            metrics.setReply(intValue(stat.get("reply")));
            metrics.setShare(intValue(stat.get("share")));
            metrics.setDuration(duration);
            metrics.setCompletionRate(estimateCompletionRate(duration, view, like, coin, favorite));
            metrics.setAvgViewDuration(duration * metrics.getCompletionRate());
            metrics.setLikeRate(like / (double) Math.max(view, 1));
            metrics.setSource("目标视频");
            metrics.setUrl("https://www.bilibili.com/video/" + bvId);
            metrics.setExtra(Map.of("estimated", true));
            repository.saveVideoMetrics(metrics);
            return metrics;
        } catch (Exception exception) {
            VideoMetrics fallback = new VideoMetrics();
            fallback.setBvid(bvId);
            fallback.setTitle("演示视频");
            fallback.setAuthor("演示UP");
            fallback.setView(12000);
            fallback.setLike(620);
            fallback.setCoin(180);
            fallback.setFavorite(240);
            fallback.setReply(86);
            fallback.setShare(30);
            fallback.setDuration(180);
            fallback.setAvgViewDuration(88);
            fallback.setLikeRate(620 / 12000.0);
            fallback.setCompletionRate(88 / 180.0);
            fallback.setSource("fallback");
            fallback.setExtra(Map.of("estimated", true));
            repository.saveVideoMetrics(fallback);
            return fallback;
        }
    }

    /**
     * 根据当前视频和对标样本生成规则诊断。
     * 播放量分布长尾偏态，使用中位数而非均值做基准；并对比点赞率/收藏率/评论率/转发率/投币率与完播率。
     *
     * @param current         当前视频指标
     * @param benchmarkVideos 对标视频列表
     * @return 规则诊断结果
     */
    private RuleDiagnosis ruleBasedDiagnosis(VideoMetrics current, List<VideoMetrics> benchmarkVideos) {
        long view = Math.max(current.getView(), 1);
        double likeRate = current.getLikeRate() > 0 ? current.getLikeRate() : current.getLike() / (double) view;
        Map<String, Double> currentRates = new LinkedHashMap<>();
        currentRates.put("like_rate", likeRate);
        currentRates.put("favorite_rate", current.getFavorite() / (double) view);
        currentRates.put("reply_rate", current.getReply() / (double) view);
        currentRates.put("share_rate", current.getShare() / (double) view);
        currentRates.put("coin_rate", current.getCoin() / (double) view);

        List<Double> views = new ArrayList<>();
        for (VideoMetrics video : benchmarkVideos) {
            if (video.getView() > 0) {
                views.add((double) video.getView());
            }
        }
        double medianViews = views.isEmpty() ? current.getView() : median(views);
        List<Double> completions = new ArrayList<>();
        for (VideoMetrics video : benchmarkVideos) {
            if (video.getCompletionRate() > 0) {
                completions.add(video.getCompletionRate());
            }
        }
        double medianCompletion = benchmarkVideos.isEmpty() ? current.getCompletionRate() : median(completions);

        List<String> diagnosis = new ArrayList<>();
        List<String> suggestions = new ArrayList<>();
        if (medianViews > 0 && current.getView() < medianViews * 0.6) {
            diagnosis.add("当前播放（" + String.format(Locale.ROOT, "%,d", current.getView()) + "）明显低于同类样本中位数（"
                    + String.format(Locale.ROOT, "%,d", (long) medianViews) + "），标题和封面吸引力不足。");
            suggestions.add("前 3 秒直接抛出结果或反差观点，减少铺垫。");
        }
        if (current.getCompletionRate() < Math.min(0.45, medianCompletion > 0 ? medianCompletion * 0.8 : 0.45)) {
            diagnosis.add("估算完播率偏低，开头钩子不够强或中段节奏偏慢。");
            suggestions.add("将开头控制在 8 秒内，并提前预告结尾收益点。");
        }

        String[][] rateMeta = {
                {"like_rate", "点赞率", "增加一条可直接复制执行的清单，提高收藏和点赞意愿。"},
                {"favorite_rate", "收藏率", "把核心方法整理成可保存的步骤/清单，并在开头提示值得收藏。"},
                {"reply_rate", "评论率", "结尾抛一个低门槛二选一或站队问题，增加评论讨论。"},
                {"share_rate", "转发率", "强化「转给朋友看」的场景（避坑、反差结论或共识表达）。"},
                {"coin_rate", "投币率", "结尾自然引导“觉得有用可以投币支持”，补充只有看完才拿得到的总结。"}
        };
        for (String[] meta : rateMeta) {
            String attr = meta[0];
            String label = meta[1];
            double peerValue = peerMedian(benchmarkVideos, attr);
            double currentValue = currentRates.getOrDefault(attr, 0.0);
            if (peerValue <= 0 || currentValue <= 0) {
                if (peerValue > 0 && currentValue <= 0) {
                    diagnosis.add(label + "（0.00%）明显低于同类样本中位数（" + formatPercent(peerValue) + "）。");
                    suggestions.add(meta[2]);
                }
                continue;
            }
            if (currentValue < peerValue * 0.8) {
                diagnosis.add(label + "（" + formatPercent(currentValue) + "）低于同类样本中位数（"
                        + formatPercent(peerValue) + "），对应维度的吸引力和转化不足。");
                suggestions.add(meta[2]);
            }
        }
        if (diagnosis.isEmpty()) {
            diagnosis.add("整体数据正常，建议做标题和封面的小幅 AB 测试。");
            suggestions.add("保持当前内容结构，只测试标题措辞和封面文案。");
        }
        return new RuleDiagnosis(String.join("；", diagnosis),
                new ArrayList<>(new LinkedHashSet<>(suggestions)).subList(0, Math.min(5, new LinkedHashSet<>(suggestions).size())));
    }

    private double peerMedian(List<VideoMetrics> benchmarkVideos, String attr) {
        String countAttr = attr.endsWith("_rate") ? attr.substring(0, attr.length() - 5) : attr;
        List<Double> values = new ArrayList<>();
        for (VideoMetrics video : benchmarkVideos) {
            long base = Math.max(video.getView(), 1);
            double value;
            if ("like_rate".equals(attr)) {
                value = video.getLikeRate() > 0 ? video.getLikeRate() : video.getLike() / (double) base;
            } else {
                value = switch (countAttr) {
                    case "favorite" -> video.getFavorite() / (double) base;
                    case "reply" -> video.getReply() / (double) base;
                    case "share" -> video.getShare() / (double) base;
                    case "coin" -> video.getCoin() / (double) base;
                    default -> 0.0;
                };
            }
            if (value > 0) {
                values.add(value);
            }
        }
        return median(values);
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

    /**
     * 规则模式下的标题改写：不写死任何赛道文案，完全基于原标题自身结构（期数/主语/细节）重组，
     * 并可选采用同方向高表现对标标题（要求共享核心词，避免硬搬无关标题）。
     *
     * @param title          原视频标题
     * @param benchmarkTitles 同方向对标标题
     * @return 优化标题列表（最多 2 个）
     */
    private List<String> buildFallbackTitles(String title, List<String> benchmarkTitles) {
        String original = cleanText(title);
        String episode = "";
        String remainder = original;
        Matcher episodeMatcher = EPISODE_PREFIX.matcher(original);
        if (episodeMatcher.find()) {
            episode = cleanText(episodeMatcher.group(1));
            remainder = cleanText(original.substring(episodeMatcher.end()));
        }
        String subject;
        String detail;
        boolean structuredColon = original.contains("：") || original.contains(":");
        int colon = remainder.indexOf("：");
        if (colon < 0) {
            colon = remainder.indexOf(":");
        }
        if (colon >= 0) {
            subject = cleanText(remainder.substring(0, colon));
            detail = cleanText(remainder.substring(colon + 1));
        } else {
            subject = remainder;
            detail = "";
        }
        if (detail.isEmpty() && !structuredColon) {
            List<String> commaParts = new ArrayList<>();
            for (String part : COMMA_SPLIT.split(subject)) {
                String value = cleanText(part);
                if (!value.isEmpty()) {
                    commaParts.add(value);
                }
            }
            if (commaParts.size() >= 2) {
                subject = commaParts.get(0);
                detail = String.join("，", commaParts.subList(1, commaParts.size()));
            }
        }
        subject = normalizeSubject(subject);
        List<String> segments = extractDetailSegments(detail);
        List<String> peerTitles = new ArrayList<>();
        for (String item : benchmarkTitles == null ? List.<String>of() : benchmarkTitles) {
            String value = cleanText(item);
            if (!value.isEmpty()) {
                peerTitles.add(value);
            }
        }
        List<String> result = new ArrayList<>();
        String originalClean = original;
        Set<String> targetTokens = new LinkedHashSet<>(contentTokens(title));

        peerTitles.sort(Comparator.comparingInt((String peer) -> sharedTokens(peer, targetTokens)).reversed());
        String bestPeer = "";
        for (String peer : peerTitles) {
            if (sharedTokens(peer, targetTokens) >= 1) {
                bestPeer = peer;
                break;
            }
        }
        if (!bestPeer.isEmpty()) {
            pushTitle(result, bestPeer, originalClean);
        }
        if (!detail.isEmpty() && !structuredColon) {
            pushTitle(result, joinEpisode(episode, subject + "：" + detail), originalClean);
        }
        if (segments.size() >= 2) {
            String head = segments.get(0);
            List<String> restParts = segments.subList(1, Math.min(3, segments.size()));
            pushTitle(result, joinEpisode(episode, head + "，" + subject + "：" + String.join("、", restParts)), originalClean);
        } else if (!detail.isEmpty() && structuredColon) {
            pushTitle(result, joinEpisode(episode, detail + "：" + subject), originalClean);
        }
        if (result.isEmpty() && !originalClean.isEmpty()) {
            result.add(originalClean);
        }
        return result.size() > 2 ? result.subList(0, 2) : result;
    }

    private int sharedTokens(String peer, Set<String> targetTokens) {
        if (targetTokens.isEmpty()) {
            return 0;
        }
        int shared = 0;
        for (String token : contentTokens(peer)) {
            if (targetTokens.contains(token)) {
                shared++;
            }
        }
        return shared;
    }

    private List<String> contentTokens(String text) {
        List<String> tokens = new ArrayList<>();
        try {
            tokens.addAll(TextTokenizer.contentTokens(text));
        } catch (Exception ignored) {
        }
        if (tokens.isEmpty() && text != null) {
            Matcher matcher = CHINESE_NGRAM.matcher(text);
            while (matcher.find()) {
                tokens.add(matcher.group());
            }
        }
        return tokens;
    }

    private void pushTitle(List<String> result, String value, String original) {
        String clean = cleanText(value);
        if (!clean.isEmpty() && !clean.equals(original) && !result.contains(clean)) {
            result.add(clean);
        }
    }

    private String joinEpisode(String episode, String text) {
        String body = cleanText(text);
        String prefix = cleanText(episode);
        return prefix.isEmpty() ? body : (prefix + " " + body).trim();
    }

    private String normalizeSubject(String subject) {
        String clean = cleanText(subject);
        clean = LEADING_PRONOUN.matcher(clean).replaceFirst("");
        clean = TAIL_QUESTION.matcher(clean).replaceFirst("");
        clean = cleanText(clean);
        return clean.isEmpty() ? "这条内容" : clean;
    }

    private List<String> extractDetailSegments(String detail) {
        String clean = cleanText(detail);
        if (clean.isEmpty()) {
            return List.of();
        }
        List<String> segments = new ArrayList<>();
        for (String part : DETAIL_SPLIT.split(clean)) {
            String value = cleanText(part);
            if (value.length() < 2 || segments.contains(value)) {
                continue;
            }
            segments.add(value);
        }
        return segments.size() > 8 ? segments.subList(0, 8) : segments;
    }

    private String cleanText(String text) {
        String value = text == null ? "" : text.replaceAll("\\s+", " ");
        return value.replaceAll("^[ ，,。.;；:：\\-_]+|[ ，,。.;；:：\\-_]+$", "");
    }

    private List<String> normalizeOptimizedTitles(List<String> rawTitles, List<String> fallbackTitles) {
        List<String> result = new ArrayList<>();
        for (String item : rawTitles) {
            String clean = cleanText(item);
            if (isBadOptimizedTitle(clean) || result.contains(clean)) {
                continue;
            }
            result.add(clean);
        }
        for (String item : fallbackTitles) {
            String clean = cleanText(item);
            if (clean.isEmpty() || result.contains(clean)) {
                continue;
            }
            result.add(clean);
            if (result.size() >= 2) {
                break;
            }
        }
        return result.size() > 2 ? result.subList(0, 2) : result;
    }

    private boolean isBadOptimizedTitle(String title) {
        String clean = cleanText(title);
        if (clean.isEmpty()) {
            return true;
        }
        if (clean.contains("?") || clean.contains("？") || clean.endsWith("吗") || clean.endsWith("呢")) {
            return true;
        }
        for (String token : List.of("90 秒讲清", "90秒讲清", "最关键的 3 个点", "最关键的3个点", "做对这一步",
                "效果会完全不一样", "为什么", "如何", "怎么", "哪种", "教程", "攻略", "教你")) {
            if (clean.contains(token)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 根据互动指标估算完播率。
     *
     * @param duration 视频时长
     * @param view     播放量
     * @param like     点赞量
     * @param coin     投币量
     * @param favorite 收藏量
     * @return 估算后的完播率
     */
    private double estimateCompletionRate(int duration, int view, int like, int coin, int favorite) {
        if (duration <= 0) {
            return 0.0;
        }
        double weighted = (like * 1.0 + coin * 1.2 + favorite * 1.4) / Math.max(view, 1);
        return Math.min(0.95, 0.22 + weighted * 10);
    }

    /**
     * 从 JSON 节点中读取字符串列表。
     *
     * @param node     JSON 节点
     * @param fallback 回退列表
     * @return 去重后的字符串列表
     */
    private List<String> readStringList(JsonNode node, List<String> fallback) {
        if (node == null || !node.isArray()) {
            return fallback;
        }
        List<String> result = new ArrayList<>();
        for (JsonNode item : node) {
            String value = item.asText("").trim();
            if (!value.isBlank() && !result.contains(value)) {
                result.add(value);
            }
        }
        return result.isEmpty() ? fallback : result;
    }

    /**
     * 将对象安全转换为 Map。
     *
     * @param value 原始值
     * @return 转换后的映射结果
     */
    private Map<String, Object> map(Object value) {
        return toMap(value);
    }

    private Map<String, Object> toMap(Object value) {
        if (value instanceof Map<?, ?> source) {
            LinkedHashMap<String, Object> result = new LinkedHashMap<>();
            source.forEach((key, item) -> result.put(String.valueOf(key), item));
            return result;
        }
        return new LinkedHashMap<>();
    }

    /**
     * 将对象安全转换为整数。
     *
     * @param value 原始值
     * @return 转换后的整数结果
     */
    private int intValue(Object value) {
        return TextUtils.safeInt(value);
    }

    private String formatPercent(double value) {
        return String.format(Locale.ROOT, "%.2f%%", value * 100);
    }

    private String trimEnd(String value) {
        return value == null ? "" : value.trim().replaceAll("[。；;，,]+$", "");
    }

    private record RuleDiagnosis(String diagnosis, List<String> contentSuggestions) {
    }
}
