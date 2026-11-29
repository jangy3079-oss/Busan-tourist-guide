package kr.busan.safetrip.emergency.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import kr.busan.safetrip.common.ai.AIService;
import kr.busan.safetrip.common.ai.AiRequest;

/**
 * [긴급 담당] 도움처 이름 영·일 읽는 법 채우기 (#222, #252, CHG-125)
 * 요구사항: FR-E004, FR-E014, NFR-E003, NFR-E004, NFR-E009
 * 상태: 완료
 * 수정 규칙: 긴급 담당만 수정. 코스·사진 담당은 수정 금지(필요하면 긴급 담당에게 요청).
 *
 * help_place.name_en / name_ja 중 하나라도 비어 있는 행만 공용 프롬프트(common/place-reading-prompt.txt)에
 * 긴급 설정(name-reading.json)의 jaInstruction 을 덧붙여 AIService 로 채운다. 원문 name 은 바꾸지 않는다.
 * 일본어 읽는 법(name_ja)은 jaKanjiAllowed 에 없는 한자가 하나라도 남으면 저장하지 않는다(name_en 은 통과하면 저장).
 * revalidateExisting=true 이면 채우기 전에 기존 name_ja 를 같은 규칙으로 재검사해 실패 행만 NULL 로 비운다.
 * 서버 시작(ApplicationReadyEvent), 약국·응급실 동기화(DataSyncScheduler), CSV 적재(HelpPlaceImporter) 뒤
 * 백그라운드 데몬 스레드에서 동시에 하나만 실행한다. LLM 이 없거나 실패하면 조용히 넘어간다(NFR-E003).
 */
@Component
public class HelpPlaceNameReader {
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Settings(
            boolean enabled,
            int batchSize,
            int timeoutSeconds,
            int maxLength,
            boolean revalidateExisting,
            List<String> jaKanjiAllowed,
            String jaInstruction) {
        Settings {
            jaKanjiAllowed = jaKanjiAllowed == null ? List.of() : List.copyOf(jaKanjiAllowed);
            jaInstruction = jaInstruction == null ? "" : jaInstruction;
        }
    }

    public record FillSummary(int cleared, int filled, int partial, int skipped, int failedBatches, int total) {}

    private static final Logger log = LoggerFactory.getLogger(HelpPlaceNameReader.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CONFIG_RESOURCE = "/emergency/name-reading.json";
    private static final String PROMPT_RESOURCE = "common/place-reading-prompt.txt";
    private static final String ALLOWED_PLACEHOLDER = "<jaKanjiAllowed>";
    private static final Pattern DIGITS = Pattern.compile("\\d+");

    private static final String SELECT_EXISTING_JA_SQL =
            "SELECT id, name, name_ja FROM help_place WHERE name_ja IS NOT NULL";

    private static final String CLEAR_JA_SQL =
            "UPDATE help_place SET name_ja = NULL WHERE id = ?";

    private static final String SELECT_PENDING_SQL = """
            SELECT id, name, name_en, name_ja FROM help_place
            WHERE name_en IS NULL OR name_ja IS NULL
            ORDER BY CASE kind
                WHEN 'ER' THEN 1
                WHEN 'POLICE' THEN 2
                WHEN 'TOURIST_INFO' THEN 3
                WHEN 'PHARMACY' THEN 4
                ELSE 5
            END, id
            """;

    private static final String UPDATE_READING_SQL =
            "UPDATE help_place SET name_en = ?, name_ja = ? WHERE id = ?";

    private final JdbcTemplate jdbc;
    private final AIService ai;
    private final Settings settings;
    private final List<String> allowedKanjiSorted;
    private final AtomicBoolean running = new AtomicBoolean();

    @Autowired
    public HelpPlaceNameReader(JdbcTemplate jdbc, AIService ai) {
        this(jdbc, ai, loadSettings(CONFIG_RESOURCE));
    }

    HelpPlaceNameReader(JdbcTemplate jdbc, AIService ai, Settings settings) {
        this.jdbc = jdbc;
        this.ai = ai;
        this.settings = validateSettings(settings);
        this.allowedKanjiSorted = sortAllowedKanji(this.settings.jaKanjiAllowed());
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        start();
    }

    /** 백그라운드 데몬 스레드에서 재검사 및 비어 있는 도움처 읽는 법을 채운다(동시 실행 1개 제한). */
    public void start() {
        if (!settings.enabled() || jdbc == null || ai == null) {
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                FillSummary s = fill();
                if (s.total() > 0 || s.cleared() > 0) {
                    log.info("emergency.help-place-reading done: cleared={} filled={} partial={} skipped={} failedBatches={} total={}",
                            s.cleared(), s.filled(), s.partial(), s.skipped(), s.failedBatches(), s.total());
                }
            } catch (RuntimeException e) {
                log.warn("emergency.help-place-reading stopped: {}", e.getClass().getSimpleName());
            } finally {
                running.set(false);
            }
        }, "help-place-name-reading");
        t.setDaemon(true);
        t.start();
    }

    /** 기존 name_ja 중 허용 한자 규칙을 위반한 행만 NULL 로 비우고 비운 건수를 돌려준다. */
    int revalidateExistingJa() {
        if (!settings.revalidateExisting() || jdbc == null) {
            return 0;
        }
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList(SELECT_EXISTING_JA_SQL);
        } catch (RuntimeException e) {
            log.warn("emergency.help-place-reading revalidate query failed: {}", e.getClass().getSimpleName());
            return 0;
        }
        if (rows == null || rows.isEmpty()) {
            return 0;
        }
        List<Object[]> toClear = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Object rawId = r.get("id");
            Object rawJa = r.get("name_ja");
            if (rawId == null || rawJa == null) {
                continue;
            }
            String name = r.get("name") == null ? "" : String.valueOf(r.get("name"));
            String ja = String.valueOf(rawJa);
            if (!isValidJaReading(name, ja, settings.maxLength(), allowedKanjiSorted)) {
                toClear.add(new Object[]{rawId});
            }
        }
        if (!toClear.isEmpty()) {
            try {
                jdbc.batchUpdate(CLEAR_JA_SQL, toClear);
            } catch (RuntimeException e) {
                log.warn("emergency.help-place-reading revalidate update failed: count={} reason={}",
                        toClear.size(), e.getClass().getSimpleName());
                return 0;
            }
        }
        log.info("emergency.help-place-reading revalidated: cleared={} checked={}", toClear.size(), rows.size());
        return toClear.size();
    }

    /** 재검사 뒤 name_en 또는 name_ja 가 NULL 인 행을 묶음 단위로 채운다. */
    public FillSummary fill() {
        if (!settings.enabled() || jdbc == null || ai == null) {
            return new FillSummary(0, 0, 0, 0, 0, 0);
        }
        int cleared = revalidateExistingJa();
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList(SELECT_PENDING_SQL);
        } catch (RuntimeException e) {
            log.warn("emergency.help-place-reading query failed: {}", e.getClass().getSimpleName());
            return new FillSummary(cleared, 0, 0, 0, 0, 0);
        }
        if (rows == null || rows.isEmpty()) {
            return new FillSummary(cleared, 0, 0, 0, 0, 0);
        }

        log.info("emergency.help-place-reading start: pending={}", rows.size());
        String prompt = buildPrompt();
        int batchSize = settings.batchSize();
        Duration timeout = Duration.ofSeconds(settings.timeoutSeconds());
        int filled = 0;
        int partial = 0;
        int skipped = 0;
        int failedBatches = 0;

        for (int from = 0; from < rows.size(); from += batchSize) {
            List<Map<String, Object>> slice = rows.subList(from, Math.min(from + batchSize, rows.size()));
            List<Map<String, String>> payload = new ArrayList<>(slice.size());
            Map<String, Object> rawIdByStr = new LinkedHashMap<>();
            Map<String, String> origNameByStr = new LinkedHashMap<>();
            Map<String, String> existingEnByStr = new LinkedHashMap<>();
            Map<String, String> existingJaByStr = new LinkedHashMap<>();
            for (Map<String, Object> r : slice) {
                Object rawId = r.get("id");
                Object rawName = r.get("name");
                if (rawId == null || rawName == null) {
                    skipped++;
                    continue;
                }
                String idStr = String.valueOf(rawId);
                String name = String.valueOf(rawName);
                rawIdByStr.put(idStr, rawId);
                origNameByStr.put(idStr, name);
                existingEnByStr.put(idStr, asNonBlank(r.get("name_en")));
                existingJaByStr.put(idStr, asNonBlank(r.get("name_ja")));
                payload.add(Map.of("id", idStr, "name", name));
            }
            if (payload.isEmpty()) {
                continue;
            }

            JsonNode out;
            try {
                String raw = ai.complete(new AiRequest(
                        "emergency.help-place-reading", prompt, writeJson(payload), true, timeout));
                out = parseJsonObject(raw);
            } catch (RuntimeException e) {
                failedBatches++;
                skipped += payload.size();
                log.warn("emergency.help-place-reading batch failed: batchSize={} reason={}",
                        payload.size(), e.getClass().getSimpleName());
                continue;
            }

            List<Object[]> updates = new ArrayList<>();
            int batchComplete = 0;
            int batchPartial = 0;
            for (Map.Entry<String, String> entry : origNameByStr.entrySet()) {
                String idStr = entry.getKey();
                String origName = entry.getValue();
                JsonNode item = out.get(idStr);
                if (item == null || !item.isObject()) {
                    skipped++;
                    continue;
                }
                String existingEn = existingEnByStr.get(idStr);
                String existingJa = existingJaByStr.get(idStr);
                String enCandidate = item.path("en").asText("").strip();
                String jaCandidate = item.path("ja").asText("").strip();

                boolean enOk = isValidEnReading(origName, enCandidate, settings.maxLength());
                boolean jaOk = isValidJaReading(origName, jaCandidate, settings.maxLength(), allowedKanjiSorted);

                String nextEn = existingEn != null ? existingEn : (enOk ? enCandidate : null);
                String nextJa = existingJa != null ? existingJa : (jaOk ? jaCandidate : null);

                boolean progressed = (existingEn == null && nextEn != null)
                        || (existingJa == null && nextJa != null);
                if (!progressed) {
                    skipped++;
                    continue;
                }
                updates.add(new Object[]{nextEn, nextJa, rawIdByStr.get(idStr)});
                if (nextEn != null && nextJa != null) {
                    batchComplete++;
                } else {
                    batchPartial++;
                }
            }

            if (!updates.isEmpty()) {
                try {
                    jdbc.batchUpdate(UPDATE_READING_SQL, updates);
                    filled += batchComplete;
                    partial += batchPartial;
                } catch (RuntimeException e) {
                    failedBatches++;
                    skipped += updates.size();
                    log.warn("emergency.help-place-reading db update failed: count={} reason={}",
                            updates.size(), e.getClass().getSimpleName());
                }
            }
        }
        return new FillSummary(cleared, filled, partial, skipped, failedBatches, rows.size());
    }

    /** 공용 프롬프트 원문에 긴급 설정의 jaInstruction 을 덧붙인다(공용 파일은 읽기만). */
    String buildPrompt() {
        String base = loadPrompt().stripTrailing();
        String extra = settings.jaInstruction().strip();
        if (extra.isEmpty()) {
            return base;
        }
        if (extra.contains(ALLOWED_PLACEHOLDER)) {
            extra = extra.replace(ALLOWED_PLACEHOLDER, String.join(", ", settings.jaKanjiAllowed()));
        }
        return base + "\n\n" + extra;
    }

    /** 영어·일본어 읽는 법 통합 검증(허용 한자 목록 포함). */
    static boolean isValidReading(
            String originalName, String en, String ja, int maxLength, List<String> allowedKanjiSorted) {
        return isValidEnReading(originalName, en, maxLength)
                && isValidJaReading(originalName, ja, maxLength, allowedKanjiSorted);
    }

    /** 영어 읽는 법 검증: 빈 값·길이 초과·한글 포함·원문에 없던 숫자 추가를 거른다. */
    static boolean isValidEnReading(String originalName, String en, int maxLength) {
        return isValidSingleReading(originalName, en, maxLength);
    }

    /** 일본어 읽는 법 검증: 기본 검증에 더해 허용 목록 밖 한자 포함 시 거른다. */
    static boolean isValidJaReading(
            String originalName, String ja, int maxLength, List<String> allowedKanjiSorted) {
        return isValidSingleReading(originalName, ja, maxLength)
                && hasOnlyAllowedKanji(ja, allowedKanjiSorted);
    }

    private static boolean isValidSingleReading(String originalName, String reading, int maxLength) {
        if (reading == null || reading.isBlank()) {
            return false;
        }
        if (reading.length() > maxLength) {
            return false;
        }
        if (containsHangul(reading)) {
            return false;
        }
        Set<String> allowedNumbers = extractDigitRuns(originalName);
        return !hasUnexpectedNumber(reading, allowedNumbers);
    }

    /**
     * 일본어 읽는 법에서 허용 한자 목록을 앞에서부터 가장 긴 단어로 지워 나가며,
     * 한자(\p{IsHan})가 하나라도 남으면 false 를 돌려준다.
     */
    static boolean hasOnlyAllowedKanji(String ja, List<String> allowedKanjiSorted) {
        if (ja == null) {
            return false;
        }
        List<String> allowed = allowedKanjiSorted == null ? List.of() : allowedKanjiSorted;
        int i = 0;
        int len = ja.length();
        while (i < len) {
            String matched = null;
            for (String word : allowed) {
                if (!word.isEmpty() && ja.startsWith(word, i)) {
                    matched = word;
                    break;
                }
            }
            if (matched != null) {
                i += matched.length();
                continue;
            }
            int cp = ja.codePointAt(i);
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) {
                return false;
            }
            i += Character.charCount(cp);
        }
        return true;
    }

    static List<String> sortAllowedKanji(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        return raw.stream()
                .filter(w -> w != null && !w.isBlank())
                .map(String::strip)
                .distinct()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
    }

    static boolean containsHangul(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= '\uAC00' && c <= '\uD7A3')
                    || (c >= '\u1100' && c <= '\u11FF')
                    || (c >= '\u3130' && c <= '\u318F')
                    || (c >= '\uA960' && c <= '\uA97F')
                    || (c >= '\uD7B0' && c <= '\uD7FF')) {
                return true;
            }
        }
        return false;
    }

    static boolean hasUnexpectedNumber(String candidate, Set<String> allowedNumbers) {
        Matcher m = DIGITS.matcher(normalizeDigits(candidate));
        while (m.find()) {
            String token = m.group();
            if (!allowedNumbers.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> extractDigitRuns(String text) {
        Set<String> nums = new HashSet<>();
        if (text == null || text.isEmpty()) {
            return nums;
        }
        Matcher m = DIGITS.matcher(normalizeDigits(text));
        while (m.find()) {
            nums.add(m.group());
        }
        return nums;
    }

    private static String normalizeDigits(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '\uFF10' && c <= '\uFF19') {
                sb.append((char) ('0' + (c - '\uFF10')));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String asNonBlank(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).strip();
        return s.isEmpty() ? null : s;
    }

    static JsonNode parseJsonObject(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("LLM 응답이 비어 있습니다.");
        }
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IllegalStateException("LLM 응답이 JSON 객체가 아닙니다.");
        }
        try {
            JsonNode node = JSON.readTree(raw.substring(start, end + 1));
            if (!node.isObject()) {
                throw new IllegalStateException("LLM 응답이 JSON 객체가 아닙니다.");
            }
            return node;
        } catch (IOException e) {
            throw new IllegalStateException("LLM JSON 파싱 실패", e);
        }
    }

    private static String writeJson(List<Map<String, String>> payload) {
        try {
            return JSON.writeValueAsString(payload);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String loadPrompt() {
        try {
            return new ClassPathResource(PROMPT_RESOURCE).getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("공용 읽는 법 프롬프트 읽기 실패", e);
        }
    }

    private static Settings loadSettings(String path) {
        try (InputStream in = HelpPlaceNameReader.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("설정을 찾을 수 없습니다: " + path);
            }
            return validateSettings(JSON.readValue(in, Settings.class));
        } catch (IOException e) {
            throw new UncheckedIOException("설정 읽기 실패: " + path, e);
        }
    }

    private static Settings validateSettings(Settings s) {
        if (s == null || s.batchSize() <= 0 || s.timeoutSeconds() <= 0 || s.maxLength() <= 0) {
            throw new IllegalStateException("name-reading.json 설정 값이 잘못되었습니다.");
        }
        return s;
    }
}
