package com.agent4j.bilibili.util;

import com.huaban.analysis.jieba.JiebaSegmenter;
import com.huaban.analysis.jieba.SegToken;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 基于 jieba-analysis 的中文分词与术语抽取工具。
 * 与 Python 版本的 core.bm25._tokenize / reference_ranking 对齐：
 * 过滤单字与停用词、输出实词 token、相邻名词短语与组合方向词。
 */
public final class TextTokenizer {

    private static final JiebaSegmenter SEGMENTER = new JiebaSegmenter();
    private static final Pattern TOKEN_RE = Pattern.compile("[\\u4e00-\\u9fffA-Za-z0-9]+");
    private static final Pattern PURE_CHINESE_RE = Pattern.compile("[\\u4e00-\\u9fff]+");
    private static final Pattern CLAUSE_SPLIT_RE =
            Pattern.compile("[\\s，,。！？!?；;：:、|｜【】\\[\\]（）()<>《》\"'`]+");

    /** 高频停用词：不携带主题信息，参与 BM25 只会制造噪声（与 core.bm25 一致）。 */
    private static final Set<String> STOPWORDS = Set.of(
            "的", "了", "和", "是", "在", "我", "有", "就", "不", "人", "都", "一", "一个",
            "上", "也", "很", "到", "说", "要", "去", "你", "会", "着", "没有", "看", "好",
            "自己", "这", "那", "个", "吗", "呢", "吧", "啊", "与", "及", "或", "而", "但",
            "the", "a", "an", "and", "or", "of", "to", "in", "on", "for", "is", "are", "be"
    );

    /** 仅过滤无检索价值的通用词，不包含任何赛道/题材专用词（与 reference_ranking 一致）。 */
    private static final Set<String> GENERIC_STOPWORDS = Set.of(
            "视频", "内容", "教程", "方法", "什么", "怎么", "如何", "应该", "一个", "我们", "你们",
            "自己", "账号", "这个", "那个", "这条", "本期", "今天", "最近", "系列", "合集", "完整版",
            "原创", "更新", "日常", "记录", "分享", "推荐", "实拍", "作品", "高表现", "爆款", "参考",
            "生活", "娱乐", "知识", "科技", "游戏", "音乐", "练习", "热门", "高赞", "分区", "赛道",
            "样本", "对标", "短视频", "b站", "哔哩哔哩", "bilibili", "相关", "故事", "第1条"
    );

    /** 仅有语气的虚词，避免进入关键词。 */
    private static final Set<String> FILLER_TOKENS = Set.of(
            "持续", "终于", "当初", "几个", "两年", "一样", "随着", "正在", "抓到", "发现", "遇到",
            "满满", "收获", "展示", "话题", "东西", "时候", "地方", "部分", "之后", "之前", "开始",
            "开启", "做了", "做出", "变成", "成为", "就是", "还是", "不会", "不能", "可以", "没有"
    );

    private TextTokenizer() {
    }

    /**
     * 对中文/英文文本执行 jieba 分词，过滤单字、停用词与非字母数字 token。
     *
     * @param text 原始文本
     * @return token 列表（小写）
     */
    public static List<String> tokenize(String text) {
        String raw = text == null ? "" : text.toLowerCase(Locale.ROOT).trim();
        if (raw.isEmpty()) {
            return List.of();
        }
        List<SegToken> segments = SEGMENTER.process(raw, JiebaSegmenter.SegMode.SEARCH);
        List<String> result = new ArrayList<>();
        for (SegToken segment : segments) {
            String token = segment.word == null ? "" : segment.word.trim();
            if (token.length() < 2 || STOPWORDS.contains(token)) {
                continue;
            }
            if (!TOKEN_RE.matcher(token).lookingAt()) {
                continue;
            }
            result.add(token);
        }
        return result;
    }

    /**
     * 提取有意义的 token（过滤通用停用词、语气词与纯数字，去重）。
     *
     * @param text 原始文本
     * @return 内容 token 列表
     */
    public static List<String> contentTokens(String text) {
        List<String> result = new ArrayList<>();
        for (String token : tokenize(text)) {
            if (token.length() < 2 || GENERIC_STOPWORDS.contains(token) || FILLER_TOKENS.contains(token)) {
                continue;
            }
            if (isAllDigits(token)) {
                continue;
            }
            if (!result.contains(token)) {
                result.add(token);
            }
        }
        return result;
    }

    /**
     * 按分句提取相邻名词短语，例如 网络+喷子 -> 网络喷子、生活+记录 -> 生活记录。
     * 不绑定任何赛道词表，仅依赖词典词性标注。
     *
     * @param text 原始文本
     * @return 名词短语列表（最多 6 个）
     */
    public static List<String> extractNounPhrases(String text) {
        String clean = text == null ? "" : text;
        if (clean.trim().isEmpty()) {
            return List.of();
        }
        List<String> phrases = new ArrayList<>();
        String[] clauses = CLAUSE_SPLIT_RE.split(clean);
        for (String clause : clauses) {
            String trimmed = clause == null ? "" : clause.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            StringBuilder buffer = new StringBuilder();
            List<SegToken> tokens = SEGMENTER.process(trimmed, JiebaSegmenter.SegMode.SEARCH);
            for (SegToken token : tokens) {
                String word = token.word == null ? "" : token.word.trim();
                if (word.length() >= 2 && isNounWord(word) && PURE_CHINESE_RE.matcher(word).matches()) {
                    buffer.append(word);
                } else {
                    flushPhrase(buffer, phrases);
                }
            }
            flushPhrase(buffer, phrases);
            if (phrases.size() >= 6) {
                break;
            }
        }
        return phrases.size() > 6 ? phrases.subList(0, 6) : phrases;
    }

    /**
     * 提取参考/对标用的术语：名词短语优先，其次是实词 token。
     *
     * @param text 原始文本
     * @return 术语列表
     */
    public static List<String> extractTerms(String text) {
        Set<String> terms = new LinkedHashSet<>();
        for (String phrase : extractNounPhrases(text)) {
            if (!phrase.isBlank() && !GENERIC_STOPWORDS.contains(phrase)) {
                terms.add(phrase);
            }
        }
        for (String token : contentTokens(text)) {
            if (!token.isBlank() && !GENERIC_STOPWORDS.contains(token)) {
                terms.add(token);
            }
        }
        return new ArrayList<>(terms);
    }

    /**
     * 判断文本是否包含至少一个有效实词/名词短语。
     *
     * @param text 原始文本
     * @return 是否具备内容语义
     */
    public static boolean hasSemanticTerms(String text) {
        return !extractTerms(text).isEmpty();
    }

    private static void flushPhrase(StringBuilder buffer, List<String> phrases) {
        if (buffer.length() >= 2) {
            String phrase = buffer.toString();
            if (phrase.length() <= 10 && !phrases.contains(phrase)) {
                phrases.add(phrase);
            }
        }
        buffer.setLength(0);
    }

    private static boolean isNounWord(String word) {
        return PosDictionary.NOUN_WORDS.contains(word.toLowerCase(Locale.ROOT));
    }

    private static boolean isAllDigits(String token) {
        for (int index = 0; index < token.length(); index++) {
            if (!Character.isDigit(token.charAt(index))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 从 jieba-analysis 自带词典资源中懒加载名词词性词集合。
     * 词典格式为 word freq pos，与 Python jieba 的 dict.txt 一致。
     */
    private static final class PosDictionary {
        static final Set<String> NOUN_WORDS = load();

        private static Set<String> load() {
            Set<String> nouns = new HashSet<>(200_000);
            try (InputStream stream = com.huaban.analysis.jieba.WordDictionary.class.getResourceAsStream("/dict.txt")) {
                if (stream == null) {
                    return Collections.emptySet();
                }
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        String[] parts = line.split("[\\t ]+");
                        if (parts.length < 3) {
                            continue;
                        }
                        String word = parts[0].trim();
                        String pos = parts[2].trim();
                        if (word.isEmpty() || pos.equals("eng")) {
                            continue;
                        }
                        if (pos.startsWith("n") || pos.equals("vn") || pos.equals("l")
                                || pos.equals("i") || pos.equals("j")) {
                            nouns.add(word.toLowerCase(Locale.ROOT));
                        }
                    }
                }
            } catch (Exception ignored) {
                return nouns;
            }
            return nouns;
        }
    }
}
