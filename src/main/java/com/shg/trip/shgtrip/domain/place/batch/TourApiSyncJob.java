package com.shg.trip.shgtrip.domain.place.batch;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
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
    private static final int ROWS = 100;
    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;
    /** 처음 돌 때 볼 기간. 그 전 변경은 상세 조회가 이미 최신 값을 받았다. */
    private static final int FIRST_LOOKBACK_DAYS = 7;

    private final TourApiClient client;
    private final NamedParameterJdbcTemplate jdbc;

    @Value("${batch.tourapi.sync.max-pages:40}")
    private int maxPages = 40;

    @Value("${batch.tourapi.review-max-calls:80}")
    private int maxReview = 80;

    public record Counts(int seen, int refreshed, int hidden, int discovered, List<String> changedIds, List<String> discoveredIds, boolean complete, List<JsonNode> listings) {}

    public Counts run(boolean apply) {
        return run(apply, null, true);
    }

    Counts run(boolean apply, java.util.Map<String, Long> approved, boolean fullyReviewed) {
        if (!client.configured()) return new Counts(0, 0, 0, 0, List.of(), List.of(), false, List.of());
        LocalDate today = client.today();
        var previous = cursor();
        String from = previous.orElse(today.minusDays(FIRST_LOOKBACK_DAYS).format(DAY));
        String[] checkpointParts = from.split(":", 2);
        String dayFrom = checkpointParts[0];
        int nextPage = checkpointParts.length == 2 ? Integer.parseInt(checkpointParts[1]) : 1;
        int rows = Math.min(ROWS, Math.max(1, maxReview));
        int scanPages = Math.min(maxPages, Math.max(1, maxReview / rows));
        String checkpoint = from;
        int refreshed = 0, hidden = 0;
        var discovered = new java.util.LinkedHashSet<String>();
        boolean complete = false;
        var seen = new java.util.HashSet<String>();
        var changed = new java.util.LinkedHashSet<String>();
        var listings = new java.util.ArrayList<JsonNode>();
        try {
            for (int page = nextPage; page < nextPage + scanPages; page++) {
                JsonNode root = client.call("areaBasedSyncList2", "numOfRows=" + rows + "&pageNo=" + page
                        + "&modifiedtime=" + dayFrom);
                for (JsonNode item : TourApiClient.items(root)) {
                    String contentId = item.path("contentid").asText("");
                    String modified = item.path("modifiedtime").asText("");
                    if (!contentId.matches("[0-9]+") || !modified.matches("[0-9]{8}([0-9]{6})?")) continue;
                    if (!seen.add(contentId + "/" + modified)) continue;
                    listings.add(item);
                    boolean shown = !"0".equals(item.path("showflag").asText("1"));
                    var params = new MapSqlParameterSource("id", contentId).addValue("listed", shown)
                            .addValue("modified", modified);
                    List<Long> ids = changedPlaces(params);
                    if (ids.isEmpty()) {
                        if (shown && !known(params)) discovered.add(contentId);
                        continue;
                    }
                    if (apply) {
                        if (approved != null && shown) {
                            Long representative = approved.get(contentId);
                            if (representative == null) continue;
                            ids = ids.stream().filter(representative::equals).toList();
                            if (ids.isEmpty()) continue;
                        }
                        if (shown) {
                            List<Integer> types = jdbc.queryForList("""
                                    SELECT DISTINCT tourapi_content_type FROM places
                                    WHERE id IN (:ids) AND tourapi_content_type IS NOT NULL
                                    """, new MapSqlParameterSource("ids", ids), Integer.class);
                            client.evictDetails(contentId, types);
                        }
                        jdbc.update("""
                                WITH listing AS (
                                  INSERT INTO place_fact_claims (place_id, field, value, source_kind, source_ref, method, evidence)
                                  SELECT p, 'listing_status', jsonb_build_object('listed', :listed, 'source_modified_at', :modified),
                                         'TOURISM', 'tourapi:' || :id, 'dataset', 'areaBasedSyncList2'
                                  FROM unnest(ARRAY[:ids]) AS p
                                  ON CONFLICT (place_id, field, source_ref, method) DO UPDATE SET
                                    value = EXCLUDED.value, evidence = EXCLUDED.evidence, observed_at = now(), superseded_at = NULL
                                  WHERE coalesce(place_fact_claims.value ->> 'source_modified_at', '') < :modified
                                     OR (place_fact_claims.value ->> 'source_modified_at' = :modified
                                         AND place_fact_claims.value ->> 'listed' IS DISTINCT FROM CAST(:listed AS text))
                                  RETURNING place_id
                                )
                                UPDATE places SET tourapi_detail_at = NULL, tourapi_common_at = NULL,
                                    tourapi_images_at = NULL, tourapi_info_at = NULL
                                WHERE :listed AND id IN (SELECT place_id FROM listing)
                                """, params.addValue("ids", ids));
                    }
                    if (shown) {
                        changed.add(contentId);
                        refreshed += ids.size();
                    } else {
                        hidden += ids.size();
                    }
                }
                if (!TourApiClient.hasNextPage(root, rows, page)) {
                    checkpoint = today.format(DAY);
                    complete = true;
                    break;
                }
                checkpoint = dayFrom + ":" + (page + 1);
            }
        } catch (TourApiClient.QuotaExhausted e) {
            log.warn("TourAPI 변경 목록 호출 보류: {}", e.getMessage());
        } catch (TourApiClient.Unavailable e) {
            throw new BatchStageFailed("TourAPI 변경 목록 중단: " + e.getMessage());
        }
        if (apply && fullyReviewed && !checkpoint.equals(from)) saveCursor(checkpoint, previous.orElse(null));
        log.info("TourAPI 변경 목록 {} - {} 이후 콘텐츠 {}, 변경 장소 {}, 비공개 {}, 미연결 신규 후보 {}, 전체 조회 {}",
                apply ? "apply" : "report", from, seen.size(), refreshed, hidden, discovered.size(), complete);
        if (!apply && (!changed.isEmpty() || !discovered.isEmpty())) {
            log.info("TourAPI 변경 검토 콘텐츠 ID {}, 미연결 콘텐츠 ID {}", changed, discovered);
        }
        return new Counts(seen.size(), refreshed, hidden, discovered.size(), List.copyOf(changed), List.copyOf(discovered), complete, List.copyOf(listings));
    }

    private List<Long> changedPlaces(MapSqlParameterSource params) {
        return jdbc.queryForList("""
                SELECT p.id FROM places p
                LEFT JOIN place_fact_claims f ON f.place_id = p.id AND f.field = 'listing_status'
                    AND f.source_ref = 'tourapi:' || :id AND f.method = 'dataset'
                WHERE p.tourapi_content_id = :id AND p.country = 'KR' AND p.active AND p.merged_into_id IS NULL
                  AND (coalesce(f.value ->> 'source_modified_at', '') < :modified
                       OR (f.value ->> 'source_modified_at' = :modified
                           AND f.value ->> 'listed' IS DISTINCT FROM CAST(:listed AS text)))
                """, params, Long.class);
    }

    private boolean known(MapSqlParameterSource params) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM places WHERE tourapi_content_id = :id)", params, Boolean.class));
    }

    private java.util.Optional<String> cursor() {
        List<String> v = jdbc.queryForList("SELECT value FROM batch_cursors WHERE name = :n",
                new MapSqlParameterSource("n", CURSOR), String.class);
        return v.stream().findFirst();
    }

    private void saveCursor(String value, String previous) {
        jdbc.update("""
                INSERT INTO batch_cursors (name, value) VALUES (:n, :v)
                ON CONFLICT (name) DO UPDATE SET value=EXCLUDED.value, updated_at=now()
                WHERE batch_cursors.value=:previous
                """, new MapSqlParameterSource("n", CURSOR).addValue("v", value).addValue("previous", previous));
    }

    static BigDecimal coordinate(String text) {
        try {
            return text == null || text.isBlank() ? null : new BigDecimal(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
