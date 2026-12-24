package com.agent4j.bilibili.service;

import com.agent4j.bilibili.util.TextUtils;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class VideoDiagnosisServiceTest {

    private final VideoDiagnosisService service = new VideoDiagnosisService();

    private Map<String, Object> peer(String bvid, String title, int view, int like, int favorite, int reply, int share, int coin) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("bvid", bvid);
        item.put("title", title);
        item.put("author", "UP-" + bvid);
        item.put("url", "https://www.bilibili.com/video/" + bvid);
        item.put("view", view);
        item.put("like", like);
        item.put("favorite", favorite);
        item.put("reply", reply);
        item.put("share", share);
        item.put("coin", coin);
        return item;
    }

    private Map<String, Object> resolved(int view, int like, int coin, int favorite, int reply, int share) {
        Map<String, Object> resolved = new LinkedHashMap<>();
        resolved.put("bv_id", "BV1target0001");
        resolved.put("title", "法国赶海遇蜘蛛蟹，徒手抓了十几只回家");
        resolved.put("topic", "赶海收获记录");
        resolved.put("partition", "life");
        resolved.put("partition_label", "生活");
        resolved.put("keywords", List.of("法国", "赶海", "蜘蛛蟹"));
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("view", view);
        stats.put("like", like);
        stats.put("coin", coin);
        stats.put("favorite", favorite);
        stats.put("reply", reply);
        stats.put("share", share);
        stats.put("like_rate", like / (double) Math.max(view, 1));
        stats.put("coin_rate", coin / (double) Math.max(view, 1));
        stats.put("favorite_rate", favorite / (double) Math.max(view, 1));
        resolved.put("stats", stats);
        return resolved;
    }

    private List<Map<String, Object>> peers() {
        List<Map<String, Object>> peers = new ArrayList<>();
        peers.add(peer("BV1peer00001", "法国赶海蜘蛛蟹收获满满", 300000, 18000, 5000, 800, 200, 900));
        peers.add(peer("BV1peer00002", "赶海遇到蜘蛛蟹，徒手抓了十几只", 150000, 9000, 2000, 400, 100, 500));
        peers.add(peer("BV1peer00003", "法国海边赶海捡海鲜", 80000, 4000, 900, 150, 40, 200));
        peers.add(peer("BV1peer00004", "蜘蛛蟹繁殖季赶海记录", 60000, 2000, 500, 90, 20, 80));
        return peers;
    }

    @Test
    void peerRelativeDiagnosisMarksWeaknessesWithNumbers() {
        Map<String, Object> result = service.diagnoseVideo(resolved(12000, 240, 30, 80, 12, 5), peers());

        assertThat(result.get("diagnosis_type")).isEqualTo("peer_relative");
        assertThat(result.get("peer_count")).isEqualTo(4);
        assertThat(result.get("is_hot")).isEqualTo(false);
        List<String> weaknesses = (List<String>) result.get("weaknesses");
        assertThat(weaknesses).isNotEmpty();
        assertThat(weaknesses.get(0)).contains("播放量").contains("115,000");
        Map<String, Object> insights = (Map<String, Object>) result.get("benchmark_insights");
        List<Map<String, Object>> topPeers = (List<Map<String, Object>>) insights.get("top_peers");
        assertThat(topPeers.get(0).get("bvid")).isEqualTo("BV1peer00001");
        assertThat(String.valueOf(topPeers.get(0).get("why_better"))).contains("播放");
        assertThat((List<String>) insights.get("what_good_looks_like")).isNotEmpty();
        String actions = String.join(" ", (List<String>) result.get("improvement_actions"));
        assertThat(actions).contains("播放").contains("点赞率");
    }

    @Test
    void peerRelativeDiagnosisRecognizesTrueQualityVideo() {
        Map<String, Object> result = service.diagnoseVideo(resolved(500000, 40000, 8000, 12000, 2500, 600), peers());

        assertThat(result.get("is_hot")).isEqualTo(true);
        assertThat(((Number) result.get("score")).intValue()).isGreaterThanOrEqualTo(82);
        assertThat((List<String>) result.get("strengths")).isNotEmpty();
        assertThat(String.join(" ", (List<String>) result.get("key_findings"))).contains("优势");
    }

    @Test
    void fallbackWithoutPeersUsesAbsoluteThresholds() {
        Map<String, Object> result = service.diagnoseVideo(resolved(12000, 240, 30, 80, 12, 5), List.of());

        assertThat(result.get("diagnosis_type")).isEqualTo("absolute_fallback");
        assertThat(result.get("peer_count")).isEqualTo(0);
        assertThat((List<String>) result.get("weaknesses")).isNotEmpty();
        assertThat((List<String>) result.get("improvement_actions")).isNotEmpty();
    }

    @Test
    void selectPeersPrefersOverlapAndExcludesTargetAndPseudoSamples() {
        List<Map<String, Object>> peers = new ArrayList<>(peers());
        peers.add(peer("BV1target0001", "法国赶海遇蜘蛛蟹", 999999, 1, 1, 1, 1, 1));
        peers.add(peer("BV1other0001", "完全无关的钢琴演奏", 999999, 1, 1, 1, 1, 1));
        Map<String, Object> pseudo = peer("tag-赶海 教程/趋势", "赶海 教程/趋势", 999999, 1, 1, 1, 1, 1);
        peers.add(pseudo);

        List<Map<String, Object>> selected = service.selectDiagnosisPeers(resolved(12000, 240, 30, 80, 12, 5), peers, 12);
        List<String> bvids = selected.stream().map(item -> String.valueOf(item.get("bvid"))).toList();
        assertThat(bvids).doesNotContain("BV1target0001", "BV1other0001", "tag-赶海 教程/趋势");
    }

    @Test
    void classifyAndAnalysisHelpersIncludeDiagnosisAndBenchmarkPoints() {
        Map<String, Object> resolved = resolved(12000, 240, 30, 80, 12, 5);
        Map<String, Object> performance = service.classifyVideoPerformance(resolved, peers());
        Map<String, Object> low = service.buildLowPerformanceAnalysis(resolved, performance, Map.of("diagnosis", "标题偏长"), Map.of("ideas", List.of()));
        Map<String, Object> hot = service.buildHotAnalysis(resolved, performance, Map.of("ideas", List.of()));

        assertThat(performance.get("diagnosis_type")).isEqualTo("peer_relative");
        List<String> lowPoints = (List<String>) low.get("analysis_points");
        assertThat(lowPoints.stream().anyMatch(p -> p.contains("标题层面") || p.contains("同方向标杆"))).isTrue();
        assertThat((List<String>) low.get("improvement_actions")).isNotEmpty();
        Map<String, Object> diagnosis = (Map<String, Object>) low.get("diagnosis");
        assertThat(diagnosis.get("diagnosis_type")).isEqualTo("peer_relative");
        assertThat((List<String>) hot.get("analysis_points")).isNotEmpty();
        assertThat((List<Map<String, Object>>) ((Map<String, Object>) hot.get("benchmark_insights")).get("top_peers")).isNotEmpty();
    }

    @Test
    void metricParserSupportsBilibiliUnits() {
        assertThat(TextUtils.safeMetricInt("10 万 +")).isEqualTo(100000);
        assertThat(TextUtils.safeMetricInt("5.2 万")).isEqualTo(52000);
        assertThat(TextUtils.safeMetricInt("3.4亿")).isEqualTo(340000000);
        assertThat(TextUtils.safeMetricInt("1.2k")).isEqualTo(1200);
    }
}
