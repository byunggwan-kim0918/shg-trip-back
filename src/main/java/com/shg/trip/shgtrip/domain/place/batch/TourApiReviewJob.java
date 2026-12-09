package com.shg.trip.shgtrip.domain.place.batch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.place.catalog.TourApiSourceHolds;
import com.shg.trip.shgtrip.domain.place.web.AccessibilityFacts;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.shg.trip.shgtrip.domain.place.batch.TourApiClient.Service.ACCESSIBILITY;
import static com.shg.trip.shgtrip.domain.place.batch.TourApiClient.Service.KOREAN;

@Slf4j
@Component
@Profile("batch")
public class TourApiReviewJob {

    private static final String ACCESS_FIELD = "accessibility";
    private static final String LOOKUP_FIELD = "tourapi_access_lookup";
    private static final String CURSOR = "tourapi.with.modifiedtime";
    private static final int PAGE_ROWS = 50;

    private final TourApiClient client;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TourApiIdentity identity;
    private final TransactionTemplate tx;

    @Value("${batch.tourapi.accessibility.max-calls:50}")
    private int maxAccessCalls = 50;

    @Value("${batch.tourapi.accessibility.max-pages:4}")
    private int maxPages = 4;

    @Value("${batch.tourapi.review-max-calls:80}")
    private int maxKoreanReview = 80;

    @Value("${batch.tourapi.area-codes:39}")
    private String areas = "39";

    public TourApiReviewJob(TourApiClient client, NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        this.client = client;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.identity = new TourApiIdentity(jdbc);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(
                Objects.requireNonNull(jdbc.getJdbcTemplate().getDataSource())));
    }

    public record Review(String contentId, String name, String address, double latitude, double longitude, int contentType,
                         String modified, String status, Long placeId, List<Long> candidates, String reason,
                         boolean koreanIdVerified, int features, int writes) {}

    private record Ranked(JsonNode row, int priority) {}

    public List<Review> reviewKorean(List<JsonNode> listings) {
        var results = new ArrayList<Review>();
        for (Ranked item : prioritized(listings, false)) {
            JsonNode listing = item.row();
            String id = listing.path("contentid").asText();
            if (results.size() >= maxKoreanReview) {
                results.add(held(listing, "review_per_run_limit"));
                continue;
            }
            try {
                JsonNode common = "0".equals(listing.path("showflag").asText()) ? mapper.createObjectNode()
                        : readCommon(KOREAN, id);
                var source = TourApiIdentity.Source.from(listing, common);
                var decision = identity.resolve(source, false, false);
                results.add(review(source, decision, false, 0, 0));
            } catch (TourApiClient.QuotaExhausted | TourApiClient.Unavailable e) {
                results.add(held(listing, "source_query_deferred"));
            }
        }
        return results;
    }

    boolean applyKoreanLink(Review review) {
        if (!"LINKED".equals(review.status()) || review.placeId() == null || !review.contentId().matches("[0-9]{1,20}")) {
            return false;
        }
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (TourApiSourceHolds.contains(jdbc, review.contentId())) return false;
            var args = new MapSqlParameterSource("pid", review.placeId()).addValue("id", review.contentId())
                    .addValue("type", review.contentType());
            Boolean eligible = jdbc.query("""
                    SELECT (tourapi_content_id IS NULL OR tourapi_content_id=:id)
                    FROM places WHERE id=:pid AND country='KR' AND active AND merged_into_id IS NULL FOR UPDATE
                    """, args, rs -> rs.next() && rs.getBoolean(1));
            if (!Boolean.TRUE.equals(eligible)) return false;
            jdbc.update("""
                    INSERT INTO place_source_refs(source,source_record_id,place_id)
                    VALUES ('tourapi',:id,:pid) ON CONFLICT DO NOTHING
                    """, args);
            Long owner = jdbc.queryForObject("""
                    SELECT place_id FROM place_source_refs WHERE source='tourapi' AND source_record_id=:id
                    """, args, Long.class);
            if (!Objects.equals(owner, review.placeId())) return false;
            jdbc.update("""
                    UPDATE places SET tourapi_content_id=:id, tourapi_content_type=coalesce(tourapi_content_type,:type)
                    WHERE id=:pid AND (tourapi_content_id IS NULL OR tourapi_content_type IS NULL)
                    """, args);
            return true;
        }));
    }

    public List<Review> runAccessibility(boolean apply) {
        if (!client.accessibilityConfigured()) return List.of();
        String from = jdbc.query("SELECT value FROM batch_cursors WHERE name = :name",
                new MapSqlParameterSource("name", CURSOR), rs -> rs.next() ? rs.getString(1) : null);
        if (from == null) from = client.today().minusDays(7).format(DateTimeFormatter.BASIC_ISO_DATE);
        Map<String, JsonNode> listings = new LinkedHashMap<>();
        var results = new ArrayList<Review>();
        boolean complete = false;
        String[] cursor = from.split(":", 2);
        String day = cursor[0];
        int nextPage = cursor.length == 2 ? Integer.parseInt(cursor[1]) : 1;
        String checkpoint = from;
        int pageRows = Math.min(PAGE_ROWS, Math.max(1, maxAccessCalls));
        try {
            for (int page = nextPage; page < nextPage + maxPages && results.size() + pageRows <= maxAccessCalls; page++) {
                var root = client.call(ACCESSIBILITY, "areaBasedSyncList2",
                        "numOfRows=" + pageRows + "&pageNo=" + page + "&modifiedtime=" + day);
                listings.clear();
                collect(listings, root);
                for (Ranked row : prioritized(List.copyOf(listings.values()), true)) {
                    results.add(reviewAccess(row.row(), apply));
                }
                if (!TourApiClient.hasNextPage(root, pageRows, page)) {
                    checkpoint = client.today().format(DateTimeFormatter.BASIC_ISO_DATE);
                    complete = true;
                    break;
                }
                checkpoint = day + ":" + (page + 1);
            }
            // 변경 피드 밖 시설의 첫 보강은 처리 여유가 있을 때 지역별로 진행한다.
            List<String> configuredAreas = java.util.Arrays.stream(areas.split(","))
                    .map(String::strip).filter(a -> TourApiSeeder.parseArea(a) != null).distinct().toList();
            if (!configuredAreas.isEmpty() && results.size() < maxAccessCalls) {
                int offset = Math.floorMod(client.today().toEpochDay(), configuredAreas.size());
                var area = TourApiSeeder.parseArea(configuredAreas.get(offset));
                int rows = Math.min(PAGE_ROWS, maxAccessCalls - results.size());
                var root = client.call(ACCESSIBILITY, "areaBasedList2",
                        "numOfRows=" + rows + "&pageNo=1&arrange=C" + area.queries().getFirst());
                var regional = new LinkedHashMap<String, JsonNode>();
                collect(regional, root);
                var seen = results.stream().map(Review::contentId).collect(java.util.stream.Collectors.toSet());
                for (Ranked row : prioritized(List.copyOf(regional.values()), true)) {
                    if (seen.add(row.row().path("contentid").asText())) results.add(reviewAccess(row.row(), apply));
                }
            }
        } catch (TourApiClient.QuotaExhausted | TourApiClient.Unavailable e) {
            log.warn("무장애 수집 보류 {}", e.getMessage());
        }
        if (apply && !checkpoint.equals(from)) {
            jdbc.update("""
                    INSERT INTO batch_cursors(name,value) VALUES(:name,:value)
                    ON CONFLICT(name) DO UPDATE SET value=EXCLUDED.value, updated_at=now()
                    WHERE batch_cursors.value=:previous
                    """, new MapSqlParameterSource("name", CURSOR).addValue("value", checkpoint).addValue("previous", from));
        }
        log.info("무장애 {} 장소 {}곳, 처리 집계 {}, 기록 {}건, 전체 조회 {}",
                apply ? "apply" : "report", results.size(),
                results.stream().collect(java.util.stream.Collectors.groupingBy(Review::status, java.util.stream.Collectors.counting())),
                results.stream().mapToInt(Review::writes).sum(), complete);
        return results;
    }

    Review reviewAccess(JsonNode listing, boolean apply) throws TourApiClient.QuotaExhausted, TourApiClient.Unavailable {
        String id = listing.path("contentid").asText("");
        if (!id.matches("[0-9]{1,20}")) return held(listing, "invalid_content_id");
        if ("0".equals(listing.path("showflag").asText())) {
            // 공급자 비표출은 폐업 판정과 별개다. 장소와 다른 원천을 유지한다.
            return review(TourApiIdentity.Source.from(listing, mapper.createObjectNode()),
                    new TourApiIdentity.Decision(TourApiIdentity.Status.SOURCE_HIDDEN, null, List.of(), "provider_showflag_0"),
                    false, 0, 0);
        }
        var access = TourApiIdentity.Source.from(listing, readCommon(ACCESSIBILITY, id));
        boolean verified = false;
        if (client.configured()) {
            try {
                JsonNode common = readCommon(KOREAN, id);
                verified = !common.isEmpty() && TourApiIdentity.sameAcrossServices(
                        TourApiIdentity.Source.from(common, common), access);
            } catch (TourApiClient.QuotaExhausted ignored) {
                // 이 경우에도 주소·전화 등 자체 근거가 충분하면 별도 원천 ID로 검토한다.
            }
        }

        var decision = identity.resolve(access, true, verified);
        if (decision.status() != TourApiIdentity.Status.LINKED) return review(access, decision, verified, 0, 0);

        Long placeId = decision.placeId();
        var latest = new MapSqlParameterSource("pid", placeId).addValue("ref", "tourapi-with:" + id);
        String version = jdbc.query("""
                SELECT value ->> 'sourceModifiedAt' FROM place_fact_claims
                WHERE place_id = :pid AND source_ref = :ref AND field IN ('accessibility', 'tourapi_access_lookup')
                  AND superseded_at IS NULL AND observed_at > now() - interval '30 days'
                ORDER BY observed_at DESC LIMIT 1
                """, latest, rs -> rs.next() ? rs.getString(1) : null);
        if (version != null && (access.modified().isBlank() || version.compareTo(access.modified()) >= 0)) {
            return review(access, decision, verified, 0, 0);
        }

        if (apply && version != null) client.evictAccessibilityDetail(id);
        var facts = client.call(ACCESSIBILITY, "detailWithTour2", "contentId=" + id);
        var items = TourApiClient.items(facts);
        if ((!items.isEmpty() && items.stream().anyMatch(item -> !id.equals(item.path("contentid").asText())))
                || items.size() > 1) return held(listing, "detail_content_mismatch");
        AccessibilityFacts normalized = TourApiAccessibility.parse(items.isEmpty() ? mapper.createObjectNode() : items.getFirst());
        int writes = apply ? storeAccess(access, placeId, normalized) : 0;
        return review(access, decision, verified, normalized.features().size(), writes);
    }

    private int storeAccess(TourApiIdentity.Source source, long placeId, AccessibilityFacts normalized) {
        return Objects.requireNonNull(tx.execute(status -> {
            if (TourApiSourceHolds.contains(jdbc, source.id())) return 0;
            var args = new MapSqlParameterSource("pid", placeId).addValue("id", source.id())
                    .addValue("ref", "tourapi-with:" + source.id());
            Boolean active = jdbc.query("SELECT active AND merged_into_id IS NULL FROM places WHERE id = :pid FOR UPDATE",
                    args, rs -> rs.next() && rs.getBoolean(1));
            if (!Boolean.TRUE.equals(active)) return 0;
            int links = jdbc.update("""
                    INSERT INTO place_source_refs(source, source_record_id, place_id)
                    VALUES('tourapi-with',:id,:pid) ON CONFLICT DO NOTHING
                    """, args);
            Long owner = jdbc.queryForObject("""
                    SELECT place_id FROM place_source_refs WHERE source='tourapi-with' AND source_record_id=:id
                    """, args, Long.class);
            if (owner == null || owner != placeId) return 0;
            var value = mapper.createObjectNode().put("schema", normalized.schema())
                    .put("sourceModifiedAt", source.modified()).put("found", !normalized.features().isEmpty());
            value.set("features", mapper.valueToTree(normalized.features()));
            String field = normalized.features().isEmpty() ? LOOKUP_FIELD : ACCESS_FIELD;
            return links + jdbc.update("""
                    INSERT INTO place_fact_claims(place_id, field, value, source_kind, source_ref, method, evidence)
                    VALUES (:pid, :field, CAST(:value AS jsonb), 'TOURISM', :ref, 'dataset', 'KorWithService2/detailWithTour2')
                    ON CONFLICT(place_id,field,source_ref,method) DO UPDATE SET
                        value=EXCLUDED.value, observed_at=now(), superseded_at=NULL
                    WHERE (place_fact_claims.value IS DISTINCT FROM EXCLUDED.value OR place_fact_claims.superseded_at IS NOT NULL)
                      AND coalesce(place_fact_claims.value->>'sourceModifiedAt','') <= :modified
                    """, args.addValue("field", field).addValue("value", value.toString()).addValue("modified", source.modified()));
        }));
    }

    private JsonNode readCommon(TourApiClient.Service service, String id)
            throws TourApiClient.QuotaExhausted, TourApiClient.Unavailable {
        var items = TourApiClient.items(client.call(service, "detailCommon2", "contentId=" + id));
        return items.size() == 1 && id.equals(items.getFirst().path("contentid").asText())
                ? items.getFirst() : mapper.createObjectNode();
    }

    private static void collect(Map<String, JsonNode> out, JsonNode root) {
        for (JsonNode item : TourApiClient.items(root)) {
            String id = item.path("contentid").asText();
            if (id.matches("[0-9]{1,20}")) out.putIfAbsent(id, item);
        }
    }

    private List<Ranked> prioritized(List<JsonNode> rows, boolean access) {
        if (rows.isEmpty()) return List.of();
        var ids = rows.stream().map(r -> r.path("contentid").asText()).distinct().toList();
        var priorities = jdbc.query("""
                SELECT link.content_id,
                    min(CASE WHEN EXISTS(SELECT 1 FROM itinerary_steps s WHERE s.place_id=p.id) THEN 0
                        WHEN p.last_candidate_at IS NOT NULL OR p.wikidata_sitelinks > 0 THEN 1
                        WHEN p.opening_hours_source IS NULL OR p.admission_fee_source IS NULL THEN 2 ELSE 3 END)
                FROM (SELECT p.id, p.tourapi_content_id AS content_id FROM places p
                      WHERE p.tourapi_content_id IN (:ids)
                      UNION
                      SELECT r.place_id, r.source_record_id FROM place_source_refs r
                      WHERE r.source = :source AND r.source_record_id IN (:ids)) link
                JOIN places p ON p.id=link.id AND p.country='KR' AND p.active AND p.merged_into_id IS NULL
                GROUP BY link.content_id
                """, new MapSqlParameterSource("ids", ids).addValue("source", access ? "tourapi-with" : "tourapi"),
                rs -> {
                    Map<String, Integer> m = new java.util.HashMap<>();
                    while (rs.next()) m.put(rs.getString(1), rs.getInt(2));
                    return m;
                });
        return rows.stream().map(r -> new Ranked(r, Objects.requireNonNull(priorities)
                        .getOrDefault(r.path("contentid").asText(), 4)))
                .sorted(Comparator.comparingInt(Ranked::priority)).toList();
    }

    private Review held(JsonNode listing, String reason) {
        return review(TourApiIdentity.Source.from(listing, mapper.createObjectNode()),
                new TourApiIdentity.Decision(TourApiIdentity.Status.HOLD, null, List.of(), reason), false, 0, 0);
    }

    private static Review review(TourApiIdentity.Source s, TourApiIdentity.Decision d, boolean verified, int features, int writes) {
        return new Review(s.id(), s.name(), s.address(), s.lat(), s.lon(), s.type(), s.modified(), d.status().name(),
                d.placeId(), d.candidates(), d.reason(), verified, features, writes);
    }
}
