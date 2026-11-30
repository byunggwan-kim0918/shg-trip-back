package com.shg.trip.shgtrip.domain.place.batch;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 관광공사 변경 목록(areaBasedSyncList2)으로 바뀐 콘텐츠만 다시 받게 한다. 마지막으로 본 수정일을 batch_cursors에 남겨 다음 실행이
 * 이어서 본다. 바뀐 콘텐츠는 상세·공통·이미지 조회 시각을 비워 상세 작업이 다시 받는다. 내려간 콘텐츠(showflag 0)는 장소를 끄지 않고
 * listing_status 사실로만 남긴다. 관광공사에서 내려가도 다른 출처로는 운영 중일 수 있다. 새 콘텐츠는 시더가 넣는다.
 * 좌표가 바뀐 콘텐츠는 기존 장소 좌표를 덮지 않는다. 일정 참조 장소 확인([5])이 장소 이동을 따로 본다.
 */
@Slf4j
@Component
@Profile("batch")
@RequiredArgsConstructor
public class TourApiSyncJob {

    private static final String CURSOR = "tourapi.sync.modifiedtime";
    private static final int ROWS = 1000;
    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;
    /** 처음 돌 때 볼 기간. 그 전 변경은 상세 조회가 이미 최신 값을 받았다. */
    private static final int FIRST_LOOKBACK_DAYS = 7;

    private final TourApiClient client;
    private final NamedParameterJdbcTemplate jdbc;

    public record Counts(int seen, int refreshed, int hidden) {}

    public Counts run() {
        if (!client.configured()) {
            log.warn("TourAPI 변경 목록: 서비스키가 없어 건너뜁니다");
            return new Counts(0, 0, 0);
        }
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
        String from = cursor().orElse(today.minusDays(FIRST_LOOKBACK_DAYS).format(DAY));
        int seen = 0, refreshed = 0, hidden = 0;
        String newest = from;
        try {
            for (int page = 1; ; page++) {
                JsonNode root = client.call("areaBasedSyncList2", "numOfRows=" + ROWS + "&pageNo=" + page
                        + "&modifiedtime=" + from);
                List<JsonNode> items = TourApiClient.items(root);
                for (JsonNode item : items) {
                    seen++;
                    String contentId = item.path("contentid").asText("");
                    String modified = item.path("modifiedtime").asText("");
                    if (modified.length() >= 8 && modified.substring(0, 8).compareTo(newest) > 0) {
                        newest = modified.substring(0, 8);
                    }
                    boolean shown = !"0".equals(item.path("showflag").asText("1"));
                    int n = jdbc.update("""
                            INSERT INTO place_fact_claims (place_id, field, value, source_kind, source_ref, method, evidence)
                            SELECT id, 'listing_status', CAST(:value AS jsonb), 'TOURISM', 'tourapi:' || :id, 'dataset',
                                   'areaBasedSyncList2 showflag=' || :flag
                            FROM places WHERE tourapi_content_id = :id
                            ON CONFLICT (place_id, field, source_ref, method) DO UPDATE SET value = EXCLUDED.value,
                                evidence = EXCLUDED.evidence, observed_at = now(), superseded_at = NULL
                            """, new MapSqlParameterSource("id", contentId).addValue("flag", shown ? "1" : "0")
                            .addValue("value", "{\"listed\": " + shown + "}"));
                    if (!shown) {
                        hidden += n;
                    } else {
                        refreshed += jdbc.update("""
                                UPDATE places SET tourapi_detail_at = NULL, tourapi_common_at = NULL, tourapi_images_at = NULL, tourapi_info_at = NULL
                                WHERE tourapi_content_id = :id
                                """, new MapSqlParameterSource("id", contentId));
                    }
                }
                if (items.size() < ROWS || page * ROWS >= TourApiClient.totalCount(root)) break;
            }
        } catch (TourApiClient.QuotaExhausted | TourApiClient.Unavailable e) {
            // 받은 데까지만 진행 지점을 옮기지 않는다. 다음 실행이 같은 날짜부터 다시 본다.
            log.warn("TourAPI 변경 목록 중단: {}", e.getMessage());
            log.info("TourAPI 변경 목록 - 본 콘텐츠 {}건, 다시 받을 장소 {}곳, 내려간 장소 {}곳", seen, refreshed, hidden);
            throw new BatchStageFailed("TourAPI 변경 목록 중단: " + e.getMessage());
        }
        saveCursor(newest);
        log.info("TourAPI 변경 목록 - {} 이후 콘텐츠 {}건, 다시 받을 장소 {}곳, 내려간 장소 {}곳", from, seen, refreshed, hidden);
        return new Counts(seen, refreshed, hidden);
    }

    private java.util.Optional<String> cursor() {
        List<String> v = jdbc.queryForList("SELECT value FROM batch_cursors WHERE name = :n",
                new MapSqlParameterSource("n", CURSOR), String.class);
        return v.stream().findFirst();
    }

    private void saveCursor(String value) {
        jdbc.update("""
                INSERT INTO batch_cursors (name, value) VALUES (:n, :v)
                ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, updated_at = now()
                """, new MapSqlParameterSource("n", CURSOR).addValue("v", value));
    }

    static BigDecimal coordinate(String text) {
        try {
            return text == null || text.isBlank() ? null : new BigDecimal(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
