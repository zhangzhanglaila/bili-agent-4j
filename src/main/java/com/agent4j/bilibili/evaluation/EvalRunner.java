package com.agent4j.bilibili.evaluation;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 评估框架。
 * 加载 golden test cases，运行流水线，检查输出质量，生成评估报告。
 */
@Component
public class EvalRunner {

    private static final List<String> BAD_TITLE_PATTERNS = List.of(
            "为什么", "如何", "怎么", "哪种", "教你", "教程", "攻略", "更容易起量"
    );

    private final ObjectMapper objectMapper;

    public EvalRunner(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 从 JSON 文件加载 golden test cases。
     *
     * @param path JSON 文件路径
     * @return 评估用例列表
     */
    public List<Map<String, Object>> loadGoldenCases(Path path) {
        try {
            byte[] bytes = Files.readAllBytes(path);
            return objectMapper.readValue(bytes, new TypeReference<>() {});
        } catch (IOException exception) {
            return List.of();
        }
    }

    /**
     * 评估内容创作结果。
     *
     * @param result       创作结果
     * @param expectations 期望条件
     * @return 检查项结果
     */
    public Map<String, Boolean> evaluateCreateResult(Map<String, Object> result, Map<String, Object> expectations) {
        Map<String, Boolean> checks = new LinkedHashMap<>();

        /* 选题结果检查 */
        Object topicResult = result.get("topic_result");
        if (topicResult instanceof Map<?, ?> tr) {
            Object ideas = tr.get("ideas");
            int expectedMinIdeas = readInt(expectations.get("topic_result_ideas_count"),
                    readInt(expectations.get("min_ideas"), 1));
            checks.put("topic_ideas_count", ideas instanceof List<?> list && list.size() >= expectedMinIdeas);
        }

        /* 文案结果检查 */
        Object copyResult = result.get("copy_result");
        if (copyResult instanceof Map<?, ?> cr) {
            Object titles = cr.get("titles");
            int expectedMinTitles = readInt(expectations.get("copy_result_titles_count"),
                    readInt(expectations.get("min_titles"), 2));
            checks.put("titles_count", titles instanceof List<?> list && list.size() >= expectedMinTitles);

            if (titles instanceof List<?> titleList) {
                List<String> titleStrs = titleList.stream().map(String::valueOf).toList();
                checks.put("no_question_titles", checkNoQuestionTitles(titleStrs));
            }

            Object script = cr.get("script");
            checks.put("script_quality", checkScriptQuality(script, 4));

            Object tags = cr.get("tags");
            checks.put("tags_quality", checkTagsQuality(tags, 5, 2));
        }

        return checks;
    }

    /**
     * 评估视频分析结果。
     *
     * @param result       分析结果
     * @param expectations 期望条件
     * @return 检查项结果
     */
    public Map<String, Boolean> evaluateAnalyzeResult(Map<String, Object> result, Map<String, Object> expectations) {
        Map<String, Boolean> checks = new LinkedHashMap<>();

        Object optimizeResult = result.get("optimize_result");
        if (optimizeResult instanceof Map<?, ?> or) {
            checks.put("diagnosis_exists", or.containsKey("diagnosis") && !String.valueOf(or.get("diagnosis")).isBlank());
            Object titles = or.get("optimized_titles");
            checks.put("optimized_titles_count", titles instanceof List<?> list && !list.isEmpty());
        }

        /* 分析字段检查：同方向对标诊断与数据驱动的高级分析 */
        Object analysisRaw = result.get("analysis");
        if (analysisRaw instanceof Map<?, ?> aa) {
            checks.put("has_analysis_points", aa.get("analysis_points") instanceof List<?> list && !list.isEmpty());
            checks.put("has_diagnosis", aa.get("diagnosis") instanceof Map<?, ?> diag && diag.containsKey("diagnosis_type"));
            checks.put("has_benchmark_analysis", aa.get("benchmark_analysis") instanceof Map<?, ?> ba
                    && ba.get("common_title_formulas") instanceof List<?>);
            checks.put("has_title_sets", aa.containsKey("advanced_title_sets"));
            checks.put("has_cover_plan", aa.containsKey("cover_plan"));
            checks.put("has_tag_strategy", aa.containsKey("tag_strategy"));
            checks.put("has_publish_strategy", aa.containsKey("publish_strategy"));
            checks.put("has_reusable_hit_points", aa.containsKey("reusable_hit_points"));
        }
        Object performance = result.get("performance");
        if (performance instanceof Map<?, ?> perf) {
            checks.put("has_diagnosis_type", perf.containsKey("diagnosis_type"));
        }

        return checks;
    }

    /**
     * 评估文案结果。
     *
     * @param result       文案结果
     * @param expectations 期望条件
     * @return 检查项结果
     */
    public Map<String, Boolean> evaluateCopyResult(Map<String, Object> result, Map<String, Object> expectations) {
        Map<String, Boolean> checks = new LinkedHashMap<>();
        List<String> titles = new ArrayList<>();
        if (result.get("titles") instanceof List<?> list) {
            for (Object item : list) {
                titles.add(String.valueOf(item));
            }
        }
        int expectedTitles = readInt(expectations.get("titles_count"), 3);
        checks.put("titles_count", titles.size() >= expectedTitles);
        if (Boolean.TRUE.equals(expectations.getOrDefault("no_question_titles", Boolean.TRUE))) {
            checks.put("no_question_titles", checkNoQuestionTitles(titles));
        }
        int minSections = readInt(expectations.get("script_min_sections"), 4);
        checks.put("script_quality", checkScriptQuality(result.get("script"), minSections));
        int minTags = readInt(expectations.get("tags_count_min"), 5);
        checks.put("tags_quality", checkTagsQuality(result.get("tags"), minTags, 2));
        return checks;
    }

    /**
     * 运行评估套件。
     *
     * @param cases     评估用例列表
     * @param runnerFunc 执行函数，输入 case.input，返回 (result, latencyMs)
     * @return 评估报告
     */
    public Map<String, Object> runSuite(List<Map<String, Object>> cases, SuiteRunner runnerFunc) {
        int total = cases.size();
        int passed = 0;
        List<Map<String, Object>> results = new ArrayList<>();

        for (Map<String, Object> testCase : cases) {
            String caseId = String.valueOf(testCase.getOrDefault("id", ""));
            String module = String.valueOf(testCase.getOrDefault("module", ""));
            @SuppressWarnings("unchecked")
            Map<String, Object> input = (Map<String, Object>) testCase.getOrDefault("input", Map.of());
            @SuppressWarnings("unchecked")
            Map<String, Object> expectations = (Map<String, Object>) testCase.getOrDefault("expectations", Map.of());

            long startTime = System.currentTimeMillis();
            Map<String, Boolean> checks;
            boolean success = true;
            List<String> errors = new ArrayList<>();

            try {
                Map<String, Object> result = runnerFunc.run(input);
                long latencyMs = System.currentTimeMillis() - startTime;

                checks = switch (module) {
                    case "module_create" -> evaluateCreateResult(result, expectations);
                    case "module_analyze" -> evaluateAnalyzeResult(result, expectations);
                    case "copy" -> evaluateCopyResult(result, expectations);
                    default -> Map.of("unknown_module", false);
                };

                boolean casePassed = checks.values().stream().allMatch(v -> v);
                if (casePassed) passed++;

                Map<String, Object> evalResult = new LinkedHashMap<>();
                evalResult.put("case_id", caseId);
                evalResult.put("module", module);
                evalResult.put("passed", casePassed);
                evalResult.put("checks", checks);
                evalResult.put("latency_ms", latencyMs);
                evalResult.put("errors", errors);
                results.add(evalResult);

            } catch (Exception exception) {
                long latencyMs = System.currentTimeMillis() - startTime;
                Map<String, Object> evalResult = new LinkedHashMap<>();
                evalResult.put("case_id", caseId);
                evalResult.put("module", module);
                evalResult.put("passed", false);
                evalResult.put("checks", Map.of());
                evalResult.put("latency_ms", latencyMs);
                evalResult.put("errors", List.of(exception.getMessage()));
                results.add(evalResult);
            }
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("total", total);
        report.put("passed", passed);
        report.put("failed", total - passed);
        report.put("pass_rate", total > 0 ? Math.round(passed * 10000.0 / total) / 100.0 : 0.0);
        report.put("results", results);
        return report;
    }

    /**
     * 检查标题是否包含疑问式模式。
     */
    private boolean checkNoQuestionTitles(List<String> titles) {
        for (String title : titles) {
            if (title.contains("?") || title.contains("？")) return false;
            for (String pattern : BAD_TITLE_PATTERNS) {
                if (title.contains(pattern)) return false;
            }
        }
        return true;
    }

    /**
     * 检查脚本质量。
     */
    private boolean checkScriptQuality(Object script, int minSections) {
        if (!(script instanceof List<?> list) || list.size() < minSections) return false;
        for (Object item : list) {
            if (item instanceof Map<?, ?> section) {
                Object content = section.get("content");
                if (content == null || String.valueOf(content).isBlank()) return false;
            }
        }
        return true;
    }

    /**
     * 检查标签质量。
     */
    private boolean checkTagsQuality(Object tags, int minCount, int minLength) {
        if (!(tags instanceof List<?> list) || list.size() < minCount) return false;
        for (Object tag : list) {
            if (String.valueOf(tag).trim().length() < minLength) return false;
        }
        return true;
    }

    private int readInt(Object raw, int fallback) {
        if (raw instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(raw));
        } catch (Exception e) {
            return fallback;
        }
    }

    /**
     * 评估套件执行函数接口。
     */
    @FunctionalInterface
    public interface SuiteRunner {
        Map<String, Object> run(Map<String, Object> input) throws Exception;
    }
}
