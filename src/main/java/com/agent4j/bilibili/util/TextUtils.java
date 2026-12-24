package com.agent4j.bilibili.util;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通用文本处理工具（清理、关键词、指标解析、术语提取）。
 */
public final class TextUtils {

    private static final Pattern WORD_PATTERN = Pattern.compile("[\\u4e00-\\u9fffA-Za-z0-9]{2,}");
    private static final Pattern BVID_PATTERN = Pattern.compile("(BV[0-9A-Za-z]{10})", Pattern.CASE_INSENSITIVE);

    private TextUtils() {
    }

    /**
     * 合并连续空白并去掉首尾空格。
     *
     * @param value 原始文本
     * @return 清理后的文本
     */
    public static String cleanSpaces(String value) {
        if (value == null) {
            return "";
        }
        return value.replaceAll("\\s+", " ").trim();
    }

    /**
     * 清理文案首尾的多余标点和空白。
     *
     * @param value 原始文本
     * @return 清理后的文案
     */
    public static String cleanCopyText(String value) {
        return cleanSpaces(value).replaceAll("^[ ：:，,。;；_\\-]+|[ ：:，,。;；_\\-]+$", "");
    }

    /**
     * 规范化创作者文本：/ | 转为空格，折叠空白并去除首尾常见标点。
     *
     * @param value 原始文本
     * @return 规范化后的文本
     */
    public static String normalizeCreatorText(String value) {
        if (value == null) {
            return "";
        }
        String text = value.replaceAll("[/|｜]+", " ").replaceAll("\\s+", " ").trim();
        return text.replaceAll("^[\\s\\-_|，,。.;；:]+|[\\s\\-_|，,。.;；:]+$", "");
    }

    /**
     * 从文本中提取不重复关键词（jieba 分词优先，失败时退回正则切分）。
     *
     * @param value 原始文本
     * @param limit 最多返回数量
     * @return 关键词列表
     */
    public static List<String> extractKeywords(String value, int limit) {
        List<String> result = new ArrayList<>();
        String cleaned = cleanCopyText(value);
        for (String token : TextTokenizer.tokenize(cleaned)) {
            if (!result.contains(token)) {
                result.add(token);
            }
            if (result.size() >= limit) {
                break;
            }
        }
        if (!result.isEmpty()) {
            return result;
        }
        Matcher matcher = WORD_PATTERN.matcher(cleaned);
        while (matcher.find() && result.size() < limit) {
            String keyword = matcher.group();
            if (!result.contains(keyword)) {
                result.add(keyword);
            }
        }
        return result;
    }

    /**
     * 从页面关键词/标签文本中抽取规范化关键词列表。
     * 支持字符串、字符串数组、Map（tag_name/keyword/name），按中英文逗号、斜杠切分并去重。
     *
     * @param raw 原始关键词对象
     * @return 关键词列表（最多 8 个）
     */
    public static List<String> extractVideoKeywords(Object raw) {
        List<String> keywords = new ArrayList<>();
        for (String fragment : iterKeywordFragments(raw)) {
            for (String part : fragment.split("[,，/|｜]+")) {
                String clean = normalizeCreatorText(part).replaceAll("^[\\[\\](){}'\"]+|[\\[\\](){}'\"]+$", "");
                clean = normalizeCreatorText(clean);
                if (clean.length() < 2) {
                    continue;
                }
                String lowered = clean.toLowerCase(Locale.ROOT);
                if (lowered.equals("哔哩哔哩") || lowered.equals("bilibili") || lowered.equals("b站")
                        || lowered.equals("视频") || lowered.equals("原创") || lowered.equals("弹幕")) {
                    continue;
                }
                if (!keywords.contains(clean)) {
                    keywords.add(clean);
                }
                if (keywords.size() >= 8) {
                    return keywords;
                }
            }
        }
        return keywords;
    }

    private static List<String> iterKeywordFragments(Object raw) {
        List<String> fragments = new ArrayList<>();
        if (raw == null) {
            return fragments;
        }
        if (raw instanceof CharSequence) {
            fragments.add(raw.toString());
        } else if (raw instanceof Map<?, ?> map) {
            List<String> nested = new ArrayList<>();
            for (String key : List.of("tag_name", "keyword", "name", "title", "text")) {
                Object value = map.get(key);
                if (value != null) {
                    nested.addAll(iterKeywordFragments(value));
                }
            }
            if (!nested.isEmpty()) {
                return nested;
            }
            for (Object value : map.values()) {
                if (value != null) {
                    fragments.addAll(iterKeywordFragments(value));
                }
            }
        } else if (raw instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                fragments.addAll(iterKeywordFragments(item));
            }
        } else {
            fragments.add(String.valueOf(raw));
        }
        return fragments;
    }

    /**
     * 从文本中查找 BV 号。
     *
     * @param value 原始文本
     * @return 匹配到的 BV 号
     */
    public static String findBvid(String value) {
        Matcher matcher = BVID_PATTERN.matcher(value == null ? "" : value);
        if (matcher.find()) {
            String matched = matcher.group(1);
            return "BV" + matched.substring(2);
        }
        return "";
    }

    /**
     * 将输入安全转换为整数。
     *
     * @param value 原始值
     * @return 转换后的整数结果
     */
    public static int safeInt(Object value) {
        try {
            if (value == null) {
                return 0;
            }
            if (value instanceof Number number) {
                return number.intValue();
            }
            String text = String.valueOf(value).trim();
            if (text.isBlank()) {
                return 0;
            }
            return (int) Math.round(Double.parseDouble(text));
        } catch (Exception exception) {
            return 0;
        }
    }

    /**
     * 将输入安全转换为长整数。
     *
     * @param value 原始值
     * @return 转换后的长整型结果
     */
    public static long safeLong(Object value) {
        try {
            if (value == null) {
                return 0L;
            }
            if (value instanceof Number number) {
                return number.longValue();
            }
            String text = String.valueOf(value).trim();
            if (text.isBlank()) {
                return 0L;
            }
            return Math.round(Double.parseDouble(text));
        } catch (Exception exception) {
            return 0L;
        }
    }

    /**
     * 将输入安全转换为浮点数。
     *
     * @param value 原始值
     * @return 转换后的浮点结果
     */
    public static double safeDouble(Object value) {
        try {
            if (value == null) {
                return 0.0;
            }
            if (value instanceof Number number) {
                return number.doubleValue();
            }
            String text = String.valueOf(value).trim();
            if (text.isBlank()) {
                return 0.0;
            }
            return Double.parseDouble(text);
        } catch (Exception exception) {
            return 0.0;
        }
    }

    /**
     * 解析带单位的指标文本并转为整数。
     * 支持 B 站搜索接口常见的 "10 万 +"、"5.2 万"、"3.4亿"、"1.2k"、"1.5M" 等格式。
     *
     * @param value 原始值
     * @return 规范化后的指标数值
     */
    public static int safeMetricInt(Object value) {
        if (value == null) {
            return 0;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof Boolean flag) {
            return flag ? 1 : 0;
        }
        String text = String.valueOf(value).replaceAll("<[^>]+>", "").trim().toLowerCase(Locale.ROOT);
        if (text.isEmpty()) {
            return 0;
        }
        text = text.replace(",", "").replace("，", "").replace(" ", "").replace("＋", "+");
        double multiplier = 1.0;
        String[][] units = {
                {"亿", "100000000"}, {"万", "10000"}, {"千", "1000"},
                {"b", "1000000000"}, {"m", "1000000"}, {"k", "1000"}, {"w", "10000"}
        };
        for (String[] unit : units) {
            if (text.contains(unit[0])) {
                multiplier = Double.parseDouble(unit[1]);
                break;
            }
        }
        Matcher matcher = Pattern.compile("\\d+(?:\\.\\d+)?").matcher(text);
        if (!matcher.find()) {
            return 0;
        }
        try {
            return (int) Math.round(Double.parseDouble(matcher.group()) * multiplier);
        } catch (Exception exception) {
            return 0;
        }
    }

    /**
     * 安全转换为字符串，null 返回空字符串。
     *
     * @param value 原始值
     * @return 字符串结果
     */
    public static String safeString(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * 规范化文本值：折叠空白并去除首尾常见分隔标点。
     *
     * @param value 原始值
     * @return 规范化后的文本
     */
    public static String normalizeTextValue(Object value) {        String text = value == null ? "" : String.valueOf(value).replaceAll("\\s+", " ").trim();
        return text.replaceAll("^[\\s\\-_|，,。.;；]+|[\\s\\-_|，,。.;；]+$", "");
    }

    /**
     * 将任意值规范化为字符串列表并去重。
     *
     * @param value 原始值（字符串、集合或单个对象）
     * @param limit 数量上限（<=0 表示不限）
     * @return 规范化后的文本列表
     */
    public static List<String> normalizeTextList(Object value, int limit) {
        List<String> result = new ArrayList<>();
        if (value == null) {
            return result;
        }
        List<Object> rawItems = new ArrayList<>();
        if (value instanceof CharSequence chars) {
            for (String part : chars.toString().split("[\\r\\n]+|[；;]+")) {
                rawItems.add(part);
            }
        } else if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                rawItems.add(item);
            }
        } else {
            rawItems.add(value);
        }
        Map<String, Boolean> seen = new LinkedHashMap<>();
        for (Object item : rawItems) {
            String text = normalizeTextValue(item);
            if (text.isEmpty()) {
                continue;
            }
            String marker = text.toLowerCase(Locale.ROOT);
            if (seen.containsKey(marker)) {
                continue;
            }
            seen.put(marker, Boolean.TRUE);
            result.add(text);
            if (limit > 0 && result.size() >= limit) {
                break;
            }
        }
        return result;
    }

    /**
     * 合并多个文本列表并去重，可选限制数量。
     *
     * @param limit  数量上限（<=0 表示不限）
     * @param values 各文本来源（字符串、集合或单个对象）
     * @return 合并去重后的文本列表
     */
    public static List<String> mergeTextLists(int limit, Object... values) {
        List<String> result = new ArrayList<>();
        Map<String, Boolean> seen = new LinkedHashMap<>();
        for (Object value : values) {
            for (String text : normalizeTextList(value, 0)) {
                String marker = text.toLowerCase(Locale.ROOT);
                if (seen.containsKey(marker)) {
                    continue;
                }
                seen.put(marker, Boolean.TRUE);
                result.add(text);
                if (limit > 0 && result.size() >= limit) {
                    return result;
                }
            }
        }
        return result;
    }
}
