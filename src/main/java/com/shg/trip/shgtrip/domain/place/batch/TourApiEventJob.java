package com.shg.trip.shgtrip.domain.place.batch;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 관광공사 축제·행사(searchFestival2)를 place_events에 둔다. 기간이 있어 상시 방문지(places)에 섞지 않는다. 열리는 장소 이름
 * (venue, 상세 eventplace)이 있을 때만 300m 안 같은 이름 장소에 잇는다. 주소에는 "중구" 같은 장소 이름이 흔히 들어 있어 쓰지 않는다.
 * 오늘 이후 끝나는 행사만 받는다.
 */
@Slf4j
@Component
@Profile("batch")
@RequiredArgsConstructor
public class TourApiEventJob {

    private static final int ROWS = 1000;
    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;
    private static final double VENUE_RADIUS_DEGREES = 0.003;

    private final TourApiClient client;
    private final NamedParameterJdbcTemplate jdbc;

    public int run() {
        if (!client.configured()) {
            log.warn("TourAPI 행사: 서비스키가 없어 건너뜁니다");
            return 0;
        }
        String from = LocalDate.now(ZoneId.of("Asia/Seoul")).format(DAY);
        int upserted = 0;
        try {
            for (int page = 1; ; page++) {
                JsonNode root = client.call("searchFestival2", "numOfRows=" + ROWS + "&pageNo=" + page
                        + "&eventStartDate=" + from.substring(0, 4) + "0101&arrange=A");
                List<JsonNode> items = TourApiClient.items(root);
                for (JsonNode item : items) {
                    String ends = item.path("eventenddate").asText("");
                    if (ends.length() == 8 && ends.compareTo(from) < 0) continue;
                    upserted += upsert(item);
                }
                if (items.size() < ROWS || page * ROWS >= TourApiClient.totalCount(root)) break;
            }
        } catch (TourApiClient.QuotaExhausted | TourApiClient.Unavailable e) {
            log.warn("TourAPI 행사 중단: {}", e.getMessage());
            throw new BatchStageFailed("TourAPI 행사 중단: " + e.getMessage());
        }
        int linked = jdbc.update("""
                UPDATE place_events e SET place_id = (
                    SELECT p.id FROM places p
                    WHERE p.active AND p.country = 'KR' AND e.latitude IS NOT NULL
                      AND abs(p.latitude - e.latitude) < :r AND abs(p.longitude - e.longitude) < :r
                      AND e.venue IS NOT NULL AND length(p.name) >= 2 AND strpos(e.venue, p.name) > 0
                    ORDER BY length(p.name) DESC LIMIT 1)
                WHERE e.source = 'tourapi' AND e.place_id IS NULL
                """, new MapSqlParameterSource("r", VENUE_RADIUS_DEGREES));
        log.info("TourAPI 행사 - 오늘 이후 끝나는 행사 {}건, 장소 연결 {}건", upserted, linked);
        return upserted;
    }

    private int upsert(JsonNode item) {
        String addr = (item.path("addr1").asText("") + " " + item.path("addr2").asText("")).strip();
        return jdbc.update("""
                INSERT INTO place_events (source, source_id, title, country, address, latitude, longitude, starts_on,
                                          ends_on, venue, image_url, image_license)
                VALUES ('tourapi', :id, :title, 'KR', :addr, :lat, :lon, to_date(NULLIF(:start, ''), 'YYYYMMDD'),
                        to_date(NULLIF(:end, ''), 'YYYYMMDD'), :venue, NULLIF(:image, ''), :license)
                ON CONFLICT (source, source_id) DO UPDATE SET title = EXCLUDED.title, address = EXCLUDED.address,
                    latitude = EXCLUDED.latitude, longitude = EXCLUDED.longitude, starts_on = EXCLUDED.starts_on,
                    ends_on = EXCLUDED.ends_on, image_url = EXCLUDED.image_url, image_license = EXCLUDED.image_license,
                    fetched_at = now()
                """, new MapSqlParameterSource("id", item.path("contentid").asText(""))
                .addValue("title", truncate(item.path("title").asText(""), 255)).addValue("addr", addr)
                .addValue("lat", TourApiSyncJob.coordinate(item.path("mapy").asText(null)))
                .addValue("lon", TourApiSyncJob.coordinate(item.path("mapx").asText(null)))
                .addValue("start", item.path("eventstartdate").asText(""))
                .addValue("end", item.path("eventenddate").asText(""))
                .addValue("venue", null)
                .addValue("image", TourApiSeeder.secureImageUrl(item.path("firstimage").asText("")))
                .addValue("license", switch (item.path("cpyrhtDivCd").asText("")) {
                    case "Type1" -> "공공누리 제1유형";
                    case "Type3" -> "공공누리 제3유형";
                    default -> null;
                }));
    }

    private static String truncate(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }
}
