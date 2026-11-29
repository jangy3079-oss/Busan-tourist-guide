package kr.busan.safetrip.emergency.service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import kr.busan.safetrip.common.ai.AiRequest;
import kr.busan.safetrip.emergency.entity.HelpPlaceEntity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * [긴급 담당] HelpPlaceNameReader 단위 테스트 (#222, #252, CHG-125)
 * 허용 한자만 통과, 지어낸 한자(再松 등) 거름, 가타카나+브랜드 통과, en 통과·ja 실패 시 부분 저장,
 * 기존 name_ja 재검사 초기화(revalidateExisting), 공용 프롬프트 + jaInstruction 결합,
 * 한글 섞임·없는 id·원문에 없던 숫자·길이 초과·LLM 실패 무시, HelpPlaceEntity.updateFromSource 검증.
 */
class HelpPlaceNameReaderTest {

    private static final List<String> ALLOWED_KANJI = List.of(
            "薬局", "店", "支店", "本店", "病院", "総合病院", "医院", "医療院", "医療財団",
            "警察", "警察署", "交番", "派出所", "地区隊", "治安", "観光案内所", "案内所",
            "釜山", "海雲台", "水営", "広安", "広安里", "海辺", "第一", "第二", "駅", "前", "号");

    private static HelpPlaceNameReader.Settings settings(boolean revalidateExisting) {
        return new HelpPlaceNameReader.Settings(
                true,
                15,
                90,
                200,
                revalidateExisting,
                ALLOWED_KANJI,
                "For \"ja\": katakana only for Korean proper names. Allowed kanji: <jaKanjiAllowed>.");
    }

    @Test
    void validatesAllowedKanjiAndRejectsInventedKanji() {
        List<String> sorted = HelpPlaceNameReader.sortAllowedKanji(ALLOWED_KANJI);

        // 허용 한자만 사용 → 통과
        assertThat(HelpPlaceNameReader.hasOnlyAllowedKanji("チョウン広安病院", sorted)).isTrue();
        assertThat(HelpPlaceNameReader.hasOnlyAllowedKanji("セジョン薬局", sorted)).isTrue();
        assertThat(HelpPlaceNameReader.hasOnlyAllowedKanji("海雲台観光案内所", sorted)).isTrue();
        assertThat(HelpPlaceNameReader.hasOnlyAllowedKanji("センタム医療財団センタム総合病院", sorted)).isTrue();
        assertThat(HelpPlaceNameReader.hasOnlyAllowedKanji("GS25広安里海辺店", sorted)).isTrue();

        // 가타카나 + 브랜드 → 통과
        assertThat(HelpPlaceNameReader.hasOnlyAllowedKanji("GS25 チェソンチェバン店", sorted)).isTrue();
        assertThat(HelpPlaceNameReader.hasOnlyAllowedKanji("CU ミョンジャンセッサク店", sorted)).isTrue();

        // 지어낸 한자·허용 목록 밖 고유명사 한자 → 실패
        assertThat(HelpPlaceNameReader.hasOnlyAllowedKanji("GS25 再松再半店", sorted)).isFalse();
        assertThat(HelpPlaceNameReader.hasOnlyAllowedKanji("Cスペース 才松第一店", sorted)).isFalse();
        assertThat(HelpPlaceNameReader.hasOnlyAllowedKanji("CU 明将セセ店", sorted)).isFalse();
        assertThat(HelpPlaceNameReader.hasOnlyAllowedKanji("GS25 釜山会洞店", sorted)).isFalse();
        assertThat(HelpPlaceNameReader.hasOnlyAllowedKanji("世宗薬局", sorted)).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void fillsValidRowsAppendsJaInstructionAndAllowsNumbersPresentInOriginalName() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("WHERE name_en IS NULL OR name_ja IS NULL"))).thenReturn(List.of(
                Map.of("id", 1L, "name", "세종약국"),
                Map.of("id", 2L, "name", "GS25 재송재반점"),
                Map.of("id", 3L, "name", "좋은강안병원")));

        final AiRequest[] capturedReq = new AiRequest[1];
        HelpPlaceNameReader reader = new HelpPlaceNameReader(
                jdbc,
                req -> {
                    capturedReq[0] = req;
                    return """
                            ```json
                            {
                              "1": {"en": "Sejong Pharmacy", "ja": "セジョン薬局"},
                              "2": {"en": "GS25 Jaesong Jaeban Branch", "ja": "GS25 チェソンチェバン店"},
                              "3": {"en": "Good Gangan Hospital", "ja": "チョウン広安病院"}
                            }
                            ```
                            """;
                },
                settings(false));

        HelpPlaceNameReader.FillSummary summary = reader.fill();
        assertThat(summary.cleared()).isEqualTo(0);
        assertThat(summary.filled()).isEqualTo(3);
        assertThat(summary.partial()).isEqualTo(0);
        assertThat(summary.skipped()).isEqualTo(0);
        assertThat(summary.failedBatches()).isEqualTo(0);

        // 공용 프롬프트 뒤에 jaInstruction(허용 한자 치환 포함)이 덧붙는지 확인
        assertThat(capturedReq[0].system())
                .contains("Revised Romanization of Korean")
                .contains("katakana only for Korean proper names")
                .contains("薬局")
                .doesNotContain("<jaKanjiAllowed>");

        ArgumentCaptor<List<Object[]>> captor = ArgumentCaptor.forClass(List.class);
        verify(jdbc).batchUpdate(contains("SET name_en = ?, name_ja = ?"), captor.capture());
        assertThat(captor.getValue()).hasSize(3);
        assertThat(captor.getValue().get(0)).containsExactly("Sejong Pharmacy", "セジョン薬局", 1L);
        assertThat(captor.getValue().get(1)).containsExactly("GS25 Jaesong Jaeban Branch", "GS25 チェソンチェバン店", 2L);
        assertThat(captor.getValue().get(2)).containsExactly("Good Gangan Hospital", "チョウン広安病院", 3L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void savesValidEnAndKeepsJaNullWhenJaContainsDisallowedKanji() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        Map<String, Object> existingEnRow = new LinkedHashMap<>();
        existingEnRow.put("id", 21L);
        existingEnRow.put("name", "CU 명장새싹점");
        existingEnRow.put("name_en", "CU Myeongjang Saessak Branch");
        existingEnRow.put("name_ja", null);

        when(jdbc.queryForList(contains("WHERE name_en IS NULL OR name_ja IS NULL"))).thenReturn(List.of(
                Map.of("id", 20L, "name", "GS25 재송재반점"),
                existingEnRow));

        HelpPlaceNameReader reader = new HelpPlaceNameReader(
                jdbc,
                req -> """
                        {
                          "20": {"en": "GS25 Jaesong Jaeban Branch", "ja": "GS25 再松再半店"},
                          "21": {"en": "CU Myeongjang Saessak Branch", "ja": "CU 明将セセ店"}
                        }
                        """,
                settings(false));

        HelpPlaceNameReader.FillSummary summary = reader.fill();
        assertThat(summary.filled()).isEqualTo(0);
        assertThat(summary.partial()).isEqualTo(1);
        assertThat(summary.skipped()).isEqualTo(1);

        ArgumentCaptor<List<Object[]>> captor = ArgumentCaptor.forClass(List.class);
        verify(jdbc).batchUpdate(contains("SET name_en = ?, name_ja = ?"), captor.capture());
        assertThat(captor.getValue()).hasSize(1);
        assertThat(captor.getValue().get(0)).containsExactly("GS25 Jaesong Jaeban Branch", null, 20L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void revalidatesExistingJaAndClearsOnlyDisallowedKanjiRowsBeforeFilling() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("WHERE name_ja IS NOT NULL"))).thenReturn(List.of(
                Map.of("id", 1L, "name", "좋은강안병원", "name_ja", "チョウン広安病院"),
                Map.of("id", 2L, "name", "GS25 재송재반점", "name_ja", "GS25 再松再半店"),
                Map.of("id", 3L, "name", "CU 명장새싹점", "name_ja", "CU 明将セセ店"),
                Map.of("id", 4L, "name", "GS25 센텀점", "name_ja", "GS25 センタム店")));

        Map<String, Object> pendingRow = new LinkedHashMap<>();
        pendingRow.put("id", 2L);
        pendingRow.put("name", "GS25 재송재반점");
        pendingRow.put("name_en", "GS25 Jaesong Jaeban Branch");
        pendingRow.put("name_ja", null);
        when(jdbc.queryForList(contains("WHERE name_en IS NULL OR name_ja IS NULL")))
                .thenReturn(List.of(pendingRow));

        HelpPlaceNameReader reader = new HelpPlaceNameReader(
                jdbc,
                req -> "{\"2\":{\"en\":\"Ignored New En\",\"ja\":\"GS25 チェソンチェバン店\"}}",
                settings(true));

        HelpPlaceNameReader.FillSummary summary = reader.fill();
        assertThat(summary.cleared()).isEqualTo(2);
        assertThat(summary.filled()).isEqualTo(1);
        assertThat(summary.skipped()).isEqualTo(0);

        ArgumentCaptor<List<Object[]>> clearCaptor = ArgumentCaptor.forClass(List.class);
        verify(jdbc).batchUpdate(contains("SET name_ja = NULL"), clearCaptor.capture());
        assertThat(clearCaptor.getValue()).hasSize(2);
        assertThat(clearCaptor.getValue().get(0)).containsExactly(2L);
        assertThat(clearCaptor.getValue().get(1)).containsExactly(3L);

        ArgumentCaptor<List<Object[]>> updateCaptor = ArgumentCaptor.forClass(List.class);
        verify(jdbc).batchUpdate(contains("SET name_en = ?, name_ja = ?"), updateCaptor.capture());
        assertThat(updateCaptor.getValue()).hasSize(1);
        // 기존 name_en 유지 + 새 가타카나 name_ja 저장
        assertThat(updateCaptor.getValue().get(0))
                .containsExactly("GS25 Jaesong Jaeban Branch", "GS25 チェソンチェバン店", 2L);
    }

    @Test
    void skipsHangulMixedUnknownIdsUnexpectedNumbersAndTooLongValues() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("WHERE name_en IS NULL OR name_ja IS NULL"))).thenReturn(List.of(
                Map.of("id", 10L, "name", "바다약국"),
                Map.of("id", 11L, "name", "청춘약국"),
                Map.of("id", 12L, "name", "좋은강안병원"),
                Map.of("id", 13L, "name", "광남지구대")));

        String longName = "A".repeat(201);
        HelpPlaceNameReader reader = new HelpPlaceNameReader(
                jdbc,
                req -> """
                        {
                          "10": {"en": "바다 Pharmacy", "ja": "바다薬局"},
                          "11": {"en": "청춘 Pharmacy", "ja": "청춘薬局"},
                          "12": {"en": "Good Gangan Hospital 051-610-9000", "ja": "グッド広安病院 999"},
                          "13": {"en": "%s", "ja": "広南地区隊"},
                          "999": {"en": "Unknown Place", "ja": "不明な場所"}
                        }
                        """.formatted(longName),
                settings(false));

        HelpPlaceNameReader.FillSummary summary = reader.fill();
        assertThat(summary.filled()).isEqualTo(0);
        assertThat(summary.partial()).isEqualTo(0);
        assertThat(summary.skipped()).isEqualTo(4);
        assertThat(summary.failedBatches()).isEqualTo(0);
        verify(jdbc, never()).batchUpdate(anyString(), anyList());
    }

    @Test
    void ignoresLlmFailureGracefullyAndContinuesRemainingBatches() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("WHERE name_en IS NULL OR name_ja IS NULL"))).thenReturn(List.of(
                Map.of("id", 1L, "name", "세종약국"),
                Map.of("id", 2L, "name", "바다약국")));

        HelpPlaceNameReader reader = new HelpPlaceNameReader(
                jdbc,
                req -> {
                    if (req.user().contains("세종약국")) {
                        throw new RuntimeException("LLM unavailable");
                    }
                    return "{\"2\":{\"en\":\"Bada Pharmacy\",\"ja\":\"パダ薬局\"}}";
                },
                new HelpPlaceNameReader.Settings(true, 1, 90, 200, false, ALLOWED_KANJI, ""));

        HelpPlaceNameReader.FillSummary summary = reader.fill();
        assertThat(summary.filled()).isEqualTo(1);
        assertThat(summary.skipped()).isEqualTo(1);
        assertThat(summary.failedBatches()).isEqualTo(1);
        assertThat(summary.total()).isEqualTo(2);
    }

    @Test
    void loadsDefaultConfigJsonSuccessfully() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString())).thenReturn(List.of());
        HelpPlaceNameReader reader = new HelpPlaceNameReader(jdbc, req -> "{}");
        assertThat(reader.fill().total()).isEqualTo(0);
        assertThat(reader.buildPrompt())
                .contains("katakana only")
                .contains("薬局")
                .doesNotContain("<jaKanjiAllowed>");
    }

    @Test
    void updateFromSourceResetsNameReadingOnlyWhenNameChanges() {
        HelpPlaceEntity entity = new HelpPlaceEntity(
                "PHARMACY", "세종약국", "부산 수영구", "051-000-0000", 35.15, 129.11,
                null, Instant.now(), "NMC", "C1", "수영구", null, false);
        entity.setNameReading("Sejong Pharmacy", "セジョン薬局");

        // 이름이 같으면 읽는 법 유지
        entity.updateFromSource(
                "세종약국", "부산 수영구 새주소", "051-111-1111", 35.15, 129.11,
                null, Instant.now(), "수영구", "{\"1\":\"0900-2100\"}", false);
        assertThat(entity.getNameEn()).isEqualTo("Sejong Pharmacy");
        assertThat(entity.getNameJa()).isEqualTo("セジョン薬局");

        // 이름이 바뀌면 옛 이름의 읽는 법 초기화
        entity.updateFromSource(
                "새세종약국", "부산 수영구 새주소", "051-111-1111", 35.15, 129.11,
                null, Instant.now(), "수영구", "{\"1\":\"0900-2100\"}", false);
        assertThat(entity.getName()).isEqualTo("새세종약국");
        assertThat(entity.getNameEn()).isNull();
        assertThat(entity.getNameJa()).isNull();
    }
}
