package com.agent4j.bilibili.service;

import com.agent4j.bilibili.util.TextTokenizer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ReferenceRankingServiceTest {

    private final ReferenceRankingService service = new ReferenceRankingService();

    @Test
    void profileTermsComeFromVideoItself() {
        Map<String, Object> resolved = new LinkedHashMap<>();
        resolved.put("title", "露营夜里突然下暴雨，帐篷差点被吹跑");
        resolved.put("topic", "露营夜里突然下暴雨");
        resolved.put("partition", "life");
        resolved.put("partition_label", "生活");
        resolved.put("tname", "");
        resolved.put("keywords", List.of("露营", "暴雨", "帐篷"));

        Map<String, Object> profile = service.buildVideoBenchmarkProfile(resolved);
        List<String> terms = (List<String>) profile.get("terms");
        assertThat(terms).contains("露营", "暴雨");
        assertThat(String.join(" ", terms)).doesNotContain("赶海").doesNotContain("网络喷子");
        assertThat((List<String>) profile.get("queries")).isNotEmpty();
    }

    @Test
    void nounPhraseExtractionIsGeneric() {
        assertThat(TextTokenizer.extractNounPhrases("终于抓到了当初骂我的网络喷子")).contains("网络喷子");
        assertThat(TextTokenizer.extractNounPhrases("开启2026生活记录")).contains("生活记录");
        List<String> phrases = TextTokenizer.extractNounPhrases("法国赶海遇蜘蛛蟹繁殖，徒手抓十几只");
        assertThat(phrases.stream().anyMatch(p -> p.contains("记录法国"))).isFalse();
    }

    @Test
    void relevancePrefersSemanticMatchOverViewCount() {
        Map<String, Object> resolved = new LinkedHashMap<>();
        resolved.put("title", "露营夜里突然下暴雨，帐篷差点被吹跑");
        resolved.put("topic", "露营夜里突然下暴雨");
        resolved.put("partition", "life");
        resolved.put("keywords", List.of("露营", "暴雨", "帐篷"));

        Map<String, Object> matching = new LinkedHashMap<>();
        matching.put("title", "露营遇到暴雨，帐篷进水一整夜");
        matching.put("view", 50000);
        matching.put("like", 3000);
        matching.put("partition", "life");
        Map<String, Object> unrelatedBig = new LinkedHashMap<>();
        unrelatedBig.put("title", "钢琴演奏合集");
        unrelatedBig.put("view", 9000000);
        unrelatedBig.put("like", 300000);
        unrelatedBig.put("partition", "ent");

        ReferenceRankingService.Evaluation matchingEval = service.evaluateCandidate(matching, "", resolved);
        ReferenceRankingService.Evaluation unrelatedEval = service.evaluateCandidate(unrelatedBig, "", resolved);
        assertThat(matchingEval.relevance()).isGreaterThan(0.3);
        assertThat(unrelatedEval.relevance()).isEqualTo(0.0);
        assertThat(matchingEval.related()).isTrue();
        assertThat(unrelatedEval.related()).isFalse();
        assertThat(matchingEval.composite()).isGreaterThan(unrelatedEval.composite());
    }

    @Test
    void engagementScoreUsesInteractionRates() {
        Map<String, Object> low = Map.of("view", 10000, "like", 100, "favorite", 10, "reply", 5);
        Map<String, Object> high = Map.of("view", 10000, "like", 800, "favorite", 300, "reply", 100, "coin", 80, "share", 30);
        assertThat(service.engagementScore(high)).isGreaterThan(service.engagementScore(low) * 3);
    }

    @Test
    void searchQueriesAndSemanticTitleAreGeneric() {
        Map<String, Object> resolved = new LinkedHashMap<>();
        resolved.put("title", "露营夜里突然下暴雨，帐篷差点被吹跑");
        resolved.put("topic", "露营夜里突然下暴雨");
        resolved.put("partition", "life");
        resolved.put("partition_label", "生活");
        resolved.put("keywords", List.of("露营", "暴雨"));

        List<String> queries = service.buildReferenceSearchQueries("", resolved);
        assertThat(queries.stream().anyMatch(query -> query.contains("露营"))).isTrue();
        assertThat(service.hasSemanticReferenceTitle("露营夜里突然下暴雨", null)).isTrue();
        assertThat(service.hasSemanticReferenceTitle("", null)).isFalse();
    }
}
