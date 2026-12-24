package com.agent4j.bilibili.service;

import com.agent4j.bilibili.model.CopywritingResult;
import com.agent4j.bilibili.model.TopicIdea;
import com.agent4j.bilibili.util.JsonUtils;
import com.agent4j.bilibili.util.TextUtils;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 文案生成服务：根据选题生成发布文案。
 * 不依赖模型时仅基于当前选题构造最小兜底结构，不再使用写死的异地恋/约会/起号等赛道文案模板。
 */
@Service
public class CopywritingService {

    private static final Map<String, String> STYLE_GUIDE = Map.of(
            "干货", "表达清晰，节奏快，强调结论先行和可执行步骤。",
            "教学", "像老师带着做一遍，步骤明确，适合新手。",
            "搞笑", "保留信息量，同时加入轻松调侃和反差包袱。",
            "混剪", "强调高能片段、节奏感和视觉冲击。"
    );
    private static final List<String> BAD_TITLE_TOKENS = List.of(
            "为什么", "如何", "怎么", "哪种", "哪类", "该怎么", "先做什么", "先拍什么",
            "先跳什么", "更容易起量", "更容易进推荐", "更容易被推荐",
            "先做哪种切口", "教程", "攻略", "教你"
    );
    private static final List<String> BAD_TITLE_PREFIXES = List.of("别直接", "别一上来就");

    private final LlmClientService llmClientService;

    /**
     * 创建文案服务并注入模型依赖
     * @param llmClientService LLM 客户端服务
     */
    public CopywritingService(LlmClientService llmClientService) {
        this.llmClientService = llmClientService;
    }

    /**
     * 根据主题、创意和风格生成完整文案
     * @param topic 目标主题
     * @param topicIdea 选题创意
     * @param style 文案风格
     * @return 标题、脚本、简介和标签结果
     */
    public CopywritingResult run(String topic, TopicIdea topicIdea, String style) {
        String finalTopic = cleanText(topic == null || topic.isBlank()
                ? topicIdea == null ? "B站高效运营" : topicIdea.getTopic()
                : topic);
        String finalStyle = cleanText(style).isBlank() ? "干货" : cleanText(style);

        CopywritingResult fallbackResult = fallback(finalTopic, finalStyle);
        Map<String, Object> fallbackJson = new LinkedHashMap<>();
        fallbackJson.put("titles", fallbackResult.getTitles());
        fallbackJson.put("script", fallbackResult.getScript());
        fallbackJson.put("description", fallbackResult.getDescription());
        fallbackJson.put("tags", fallbackResult.getTags());
        fallbackJson.put("pinned_comment", fallbackResult.getPinnedComment());

        JsonNode data = llmClientService.invokeJson(
                "你是 B 站百万粉 UP 主的文案总监，输出能直接发布的视频文案。",
                "主题：" + finalTopic + "\n"
                        + "风格：" + finalStyle + "\n"
                        + "风格要求：" + STYLE_GUIDE.getOrDefault(finalStyle, STYLE_GUIDE.get("干货")) + "\n"
                        + "请基于创作者场景生成自然、可直接口播和发布的 JSON，避免复读输入词，避免机械使用\"高效做法\"等空泛表达。"
                        + " 字段为：titles(3个标题), script(数组，每项包含 section/duration/content), description, tags(10-15个), pinned_comment。",
                fallbackJson
        );

        CopywritingResult result = new CopywritingResult();
        result.setTopic(finalTopic);
        result.setStyle(finalStyle);
        result.setTitles(pickTitles(data, fallbackResult));
        result.setScript(pickScript(data, fallbackResult));
        result.setDescription(cleanText(JsonUtils.text(data, "description")).isBlank()
                ? fallbackResult.getDescription()
                : cleanText(JsonUtils.text(data, "description")));
        result.setTags(pickTags(data, fallbackResult));
        String pinned = cleanText(JsonUtils.text(data, "pinned_comment"));
        result.setPinnedComment(pinned.isBlank() ? fallbackResult.getPinnedComment() : pinned);
        result.setRawText(data.toString());
        return result;
    }

    /**
     * 清理文案中的空白和异常字符
     * @param text 原始文本
     * @return 清理后的文本
     */
    public String cleanText(String text) {
        return TextUtils.cleanCopyText(text == null ? "" : text);
    }

    /**
     * 不依赖模型时的最小兜底：只基于当前选题本身构造结构，不再使用写死的赛道文案模板。
     *
     * @param topic 目标主题
     * @param style 文案风格
     * @return 回退文案结果
     */
    public CopywritingResult fallback(String topic, String style) {
        String cleanTopic = cleanText(topic);
        if (cleanTopic.isBlank()) {
            cleanTopic = "B站内容策划";
        }
        String cleanStyle = cleanText(style);
        if (cleanStyle.isBlank()) {
            cleanStyle = "干货";
        }
        CopywritingResult result = new CopywritingResult();
        result.setTopic(cleanTopic);
        result.setStyle(cleanStyle);

        List<String> titles = new ArrayList<>();
        titles.add(cleanTopic);
        titles.add(cleanTopic.endsWith("记录") ? cleanTopic + "的细节拆解" : cleanTopic + "：完整过程记录");
        titles.add(cleanTopic + "：这次把关键细节都拍下来了");
        result.setTitles(titles);

        List<Map<String, String>> script = List.of(
                CopywritingResult.scriptItem("开头钩子", "0-8 秒", "先用一句话点明" + cleanTopic + "里最值得看的结果或反差。"),
                CopywritingResult.scriptItem("核心内容 1", "8-30 秒", "交代" + cleanTopic + "最关键的场景和对象。"),
                CopywritingResult.scriptItem("核心内容 2", "30-60 秒", "补充" + cleanTopic + "的细节、对比或变化。"),
                CopywritingResult.scriptItem("结尾互动", "60-75 秒", "结尾留一个和" + cleanTopic + "有关的低门槛问题。")
        );
        result.setScript(script);

        String description = "围绕「" + cleanTopic + "」的完整记录，文案风格：" + cleanStyle + "。";
        result.setDescription(description);

        List<String> tags = new ArrayList<>();
        for (String tag : List.of(cleanTopic, cleanStyle, "B站创作")) {
            if (tag.length() >= 2 && !tags.contains(tag)) {
                tags.add(tag);
            }
        }
        result.setTags(tags);
        result.setPinnedComment("你更想看" + cleanTopic + "里的哪一段继续展开？评论区告诉我。");
        result.setRawText("fallback");
        return result;
    }

    /**
     * 从模型结果中提取标题并规范化
     * @param data 模型返回数据
     * @param fallback 回退文案结果
     * @return 标题列表
     */
    private List<String> pickTitles(JsonNode data, CopywritingResult fallback) {
        List<String> rawTitles = new ArrayList<>();
        if (JsonUtils.has(data, "titles") && data.get("titles").isArray()) {
            for (JsonNode item : data.get("titles")) {
                String clean = cleanText(item.asText(""));
                if (!clean.isBlank()) {
                    rawTitles.add(clean);
                }
            }
        }
        if (rawTitles.isEmpty()) {
            return fallback.getTitles();
        }
        return normalizeTitles(rawTitles, fallback.getTitles());
    }

    /**
     * 从模型结果中提取脚本并回退默认值
     * @param data 模型返回数据
     * @param fallback 回退文案结果
     * @return 脚本分段列表
     */
    private List<Map<String, String>> pickScript(JsonNode data, CopywritingResult fallback) {
        if (!JsonUtils.has(data, "script") || !data.get("script").isArray()) {
            return fallback.getScript();
        }
        List<Map<String, String>> script = new ArrayList<>();
        for (JsonNode item : data.get("script")) {
            if (!item.isObject()) {
                continue;
            }
            String content = cleanText(JsonUtils.text(item, "content"));
            if (content.isBlank()) {
                continue;
            }
            String section = cleanText(JsonUtils.text(item, "section"));
            script.add(CopywritingResult.scriptItem(
                    section.isBlank() ? "片段" : section,
                    cleanText(JsonUtils.text(item, "duration")),
                    content
            ));
        }
        if (script.size() < 4) {
            return fallback.getScript();
        }
        return script;
    }

    /**
     * 从模型结果中提取标签并回退默认值
     * @param data 模型返回数据
     * @param fallback 回退文案结果
     * @return 标签列表
     */
    private List<String> pickTags(JsonNode data, CopywritingResult fallback) {
        if (!JsonUtils.has(data, "tags") || !data.get("tags").isArray()) {
            return fallback.getTags();
        }
        List<String> result = new ArrayList<>();
        for (JsonNode item : data.get("tags")) {
            String clean = cleanText(item.asText(""));
            if (clean.length() >= 2 && !result.contains(clean)) {
                result.add(clean);
            }
            if (result.size() >= 15) {
                break;
            }
        }
        return result.isEmpty() ? fallback.getTags() : result;
    }

    /**
     * 判断标题是否仍然模板化或提问式
     * @param title 标题
     * @return 是否为劣质标题
     */
    private boolean isBadTitle(String title) {
        String clean = cleanText(title);
        if (clean.isBlank()) {
            return true;
        }
        if (clean.contains("?") || clean.contains("？") || clean.endsWith("吗") || clean.endsWith("呢")) {
            return true;
        }
        for (String prefix : BAD_TITLE_PREFIXES) {
            if (clean.startsWith(prefix)) {
                return true;
            }
        }
        for (String token : BAD_TITLE_TOKENS) {
            if (clean.contains(token)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 统一清洗标题列表，劣质标题自动过滤
     * @param rawTitles 原始标题列表
     * @param fallbackTitles 兜底标题列表
     * @return 清洗后的标题列表
     */
    private List<String> normalizeTitles(List<String> rawTitles, List<String> fallbackTitles) {
        List<String> result = new ArrayList<>();
        for (String item : rawTitles) {
            String clean = cleanText(item);
            if (isBadTitle(clean) || result.contains(clean)) {
                continue;
            }
            result.add(clean);
        }
        for (String item : fallbackTitles) {
            String clean = cleanText(item);
            if (clean.isBlank() || result.contains(clean)) {
                continue;
            }
            result.add(clean);
            if (result.size() >= 3) {
                break;
            }
        }
        return result.size() > 3 ? result.subList(0, 3) : (result.isEmpty() ? fallbackTitles : result);
    }
}
