package com.shg.trip.shgtrip.domain.place.batch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TourAPI 콘텐츠와 장소를 잇고(searchKeyword2), 공식 원문을 받는다.
 * <ul>
 *   <li>detailIntro2: 이용시간·쉬는날·요금 → opening_hours(official)·admission_fee, 주차·예약 → 출처별 사실</li>
 *   <li>detailCommon2: 개요·홈페이지·전화 → 출처별 사실(관광기관 수준), 대표 이미지 → 사진 후보(공공누리)</li>
 *   <li>detailImage2: 추가 이미지 → 사진 후보</li>
 *   <li>detailInfo2: 입장료·이용 안내 같은 반복 정보 → 출처별 사실, 소개 정보에 없던 공식 입장료</li>
 * </ul>
 * 하루 한도는 기능마다 {@link TourApiClient}가 날짜별로 세고, 조회 시각을 남겨 다음 실행이 이어서 처리한다.
 * 응답을 읽지 못하면 그 자리에서 멈추고, 한도를 다 쓰면 그 기능만 멈춘다.
 */
@Slf4j
@Component
@Profile("batch")
public class TourApiDetailJob {

    private static final int PAGE = 200;
    private static final int REPARSE_PAGE = 1_000;
    private static final String ALL_REGIONS = "ALL";

    /** contentTypeId → [이용시간, 쉬는날, 요금] 필드. 관광지(12)·쇼핑·음식점은 요금 필드가 없다. */
    static final Map<Integer, String[]> FIELDS = Map.of(
            12, new String[]{"usetime", "restdate", null},
            14, new String[]{"usetimeculture", "restdateculture", "usefee"},
            28, new String[]{"usetimeleports", "restdateleports", "usefeeleports"},
            32, new String[]{"checkintime", "checkouttime", null},
            38, new String[]{"opentime", "restdateshopping", null},
            39, new String[]{"opentimefood", "restdatefood", null});

    /** 원문으로 남기는 추가 필드(메뉴는 가격대 근거, 주차·예약은 방문 조건). */
    private static final Map<Integer, List<String>> EXTRA_FIELDS = Map.of(
            12, List.of("parking", "infocenter", "expguide", "chkbabycarriage"),
            14, List.of("spendtime", "parkingculture", "infocenterculture", "discountinfo"),
            28, List.of("parkingleports", "reservation", "infocenterleports", "expagerangeleports"),
            32, List.of("parkinglodging", "reservationlodging", "infocenterlodging", "roomtype"),
            38, List.of("parkingshopping", "infocentershopping", "saleitem"),
            39, List.of("treatmenu", "firstmenu", "parkingfood", "reservationfood", "infocenterfood", "packing"));

    private static final Pattern PARKING_NO = Pattern.compile("^(없음|불가|주차\\s*불가|주차장\\s*없음|X)");
    private static final Pattern PARKING_YES = Pattern.compile("주차\\s*가능|주차장\\s*(있음|이용)|^가능$|^있음$|[0-9,]+\\s*대");
    private static final Pattern RESERVATION_REQUIRED = Pattern.compile("필수|예약제|사전\\s*예약|예약\\s*후");
    private static final Pattern RESERVATION_NOT_NEEDED = Pattern.compile("^(없음|불필요|불가|X)");
    private static final Pattern HREF = Pattern.compile("href=[\"']([^\"']+)[\"']|(https?://[^\\s\"'<>]+)");

    private final PlaceRepository placeRepository;
    private final ObjectMapper objectMapper;
    private final TourApiClient client;
    private final NamedParameterJdbcTemplate jdbc;
    private final TourApiIdentity identity;

    @Value("${batch.tourapi.detail.regions:}")
    private String regionsRaw;

    /** 실행별 작업량을 제한해 일정에 필요한 사실부터 확인한다. 0은 이 기능을 쉰다. */
    @Value("${batch.tourapi.detail.max-search-calls:80}")
    private int maxSearchCalls = 80;

    @Value("${batch.tourapi.detail.max-detail-calls:200}")
    private int maxDetailCalls = 200;

    @Value("${batch.tourapi.detail.max-common-calls:25}")
    private int maxCommonCalls = 25;

    @Value("${batch.tourapi.detail.max-image-calls:0}")
    private int maxImageCalls;

    @Value("${batch.tourapi.detail.max-info-calls:120}")
    private int maxInfoCalls = 120;

    /** 후보로 나온 적 없는 장소까지 잇는다. 기본 한도(일 1,000건)에서는 끈다. */
    @Value("${batch.tourapi.detail.match-all:false}")
    private boolean matchAll;

    /** 동시에 보내는 호출 수. 공급처 초당 처리량 안에서 실행 시간을 줄인다. */
    @Value("${batch.tourapi.concurrency:2}")
    private int concurrency = 2;

    private static final List<String> DAYS = List.of("mon", "tue", "wed", "thu", "fri", "sat", "sun");
    private static final Pattern LAST_ENTRY = Pattern.compile(
            "입장\\s*마감\\s*[:：]?\\s*([01]?\\d|2[0-3]):([0-5]\\d)");
    private static final Pattern BEFORE_CLOSE = Pattern.compile("(?:마감|폐장)\\s*(\\d{1,2})분\\s*전까지\\s*입장");

    private final Map<String, Integer> calls = new java.util.concurrent.ConcurrentHashMap<>();

    public TourApiDetailJob(PlaceRepository placeRepository, ObjectMapper objectMapper, TourApiClient client,
                            NamedParameterJdbcTemplate jdbc) {
        this.placeRepository = placeRepository;
        this.objectMapper = objectMapper;
        this.client = client;
        this.jdbc = jdbc;
        this.identity = new TourApiIdentity(jdbc);
    }

    public record Counts(int matched, int notFound, int intro, int hours, int fees, int common, int images,
                         int infos, Map<String, Integer> requests, Map<String, Integer> facts) {}

    public Counts run(boolean apply, List<String> changedIds) {
        List<String> regions = regions();
        if (!client.configured() || regions.isEmpty()) {
            log.warn("TourAPI 상세: 서비스키 또는 batch.tourapi.detail.regions가 없어 건너뜁니다");
            return new Counts(0, 0, 0, 0, 0, 0, 0, 0, Map.of(), Map.of());
        }
        calls.clear();
        int[] counts = new int[8];
        Map<String, Integer> facts = new java.util.TreeMap<>();
        try {
            fetchIntros(regions, counts, apply, changedIds, facts);
            fetchInfos(regions, counts, apply, changedIds, facts);
            matchPlaces(regions, counts, apply);
            if (apply) {
                fetchIntros(regions, counts, true, List.of(), facts);
                fetchInfos(regions, counts, true, List.of(), facts);
            }
            fetchCommons(regions, counts, apply);
            fetchImages(regions, counts, apply);
        } catch (TourApiClient.Unavailable e) {
            throw new BatchStageFailed("TourAPI 상세 중단: " + e.getMessage());
        }
        Counts result = new Counts(counts[0], counts[1], counts[2], counts[3], counts[4], counts[5], counts[6],
                counts[7], Map.copyOf(calls), Map.copyOf(facts));
        log.info("TourAPI 상세 {} - {}", apply ? "apply" : "report", result);
        return result;
    }

    private List<String> regions() {
        if (regionsRaw == null || regionsRaw.isBlank()) return List.of();
        if (ALL_REGIONS.equalsIgnoreCase(regionsRaw.trim())) {
            return jdbc.queryForList("SELECT DISTINCT region FROM places WHERE active AND country = 'KR' "
                    + "AND region IS NOT NULL ORDER BY 1", new MapSqlParameterSource(), String.class);
        }
        return Arrays.stream(regionsRaw.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /**
     * 저장된 공식 요금 원문(attributes.official)을 지금 판독 규칙으로 다시 읽어, 읽힌 금액이 다르면 입장료를 바꾼다.
     * 공식 입장료를 쓰는 곳은 상세 조회와 이 단계뿐이다. 상세를 조회한 장소는 다시 조회하지 않아 이 단계 없이는 판독 규칙이 나아져도
     * 모델 추정 입장료가 남는다. 판독되지 않는 원문은 기존 값을 둔다.
     *
     * @return 바꾼 행 수
     */
    public int reparseStoredFees() {
        int changed = 0;
        int read = 0;
        long afterId = 0;
        while (true) {
            List<Object[]> page = placeRepository.findOfficialFeeTexts(afterId, REPARSE_PAGE);
            if (page.isEmpty()) break;
            for (Object[] row : page) {
                long id = ((Number) row[0]).longValue();
                Integer fee = OfficialHoursParser.admissionFee((String) row[1]);
                read++;
                if (fee != null) changed += placeRepository.writeOfficialFee(id, fee);
            }
            afterId = ((Number) page.get(page.size() - 1)[0]).longValue();
        }
        log.info("저장된 관광공사 요금 다시 읽기 - 원문 {}건, 입장료 바뀐 행 {}건", read, changed);
        return changed;
    }

    private boolean budgetLeft(String operation, int runCap) {
        int used = calls.getOrDefault(operation, 0);
        return used < runCap && client.remainingToday(operation) > 0;
    }

    private Optional<JsonNode> call(String operation, String query) throws TourApiClient.Unavailable {
        try {
            JsonNode root = client.call(operation, query);
            calls.merge(operation, 1, Integer::sum);
            return Optional.of(root);
        } catch (TourApiClient.QuotaExhausted e) {
            log.warn("TourAPI {}: {}", operation, e.getMessage());
            return Optional.empty();
        }
    }

    private void matchPlaces(List<String> regions, int[] counts, boolean apply) throws TourApiClient.Unavailable {
        while (budgetLeft("searchKeyword2", maxSearchCalls)) {
            List<Object[]> rows = matchTargets(regions);
            if (rows.isEmpty()) return;
            List<Object[]> searchable = new ArrayList<>();
            for (Object[] row : rows) {
                if (TourApiMatcher.keyword((String) row[1]).length() < 2) {
                    if (apply) placeRepository.writeTourApiMatch(((Number) row[0]).longValue(), null, null);
                    counts[1]++;
                } else {
                    searchable.add(row);
                }
            }
            List<Object[]> targets = limit(searchable, "searchKeyword2", maxSearchCalls);
            if (targets.isEmpty()) {
                if (apply && searchable.isEmpty()) continue;
                return;
            }
            List<Optional<JsonNode>> roots = callAll("searchKeyword2", targets.stream()
                    .map(r -> "numOfRows=20&pageNo=1&keyword="
                            + URLEncoder.encode(TourApiMatcher.keyword((String) r[1]), StandardCharsets.UTF_8)).toList());
            for (int i = 0; i < targets.size(); i++) {
                if (roots.get(i).isEmpty()) return;
                Object[] row = targets.get(i);
                long id = ((Number) row[0]).longValue();
                var match = TourApiMatcher.pick((String) row[1], (String) row[2], ((Number) row[3]).doubleValue(),
                        ((Number) row[4]).doubleValue(), hits(roots.get(i).get()));
                if (match.isPresent()) {
                    TourApiMatcher.Hit hit = match.get().hit();
                    var common = call("detailCommon2", "contentId=" + hit.contentId());
                    if (common.isEmpty()) return;
                    var items = TourApiClient.items(common.get());
                    if (items.size() == 1 && hit.contentId().equals(items.getFirst().path("contentid").asText())) {
                        var source = TourApiIdentity.Source.from(items.getFirst(), items.getFirst());
                        var decision = identity.resolve(source, false, false);
                        if (decision.status() == TourApiIdentity.Status.LINKED && java.util.Objects.equals(decision.placeId(), id)) {
                            if (apply) placeRepository.writeTourApiMatch(id, hit.contentId(), (short) hit.contentType());
                            counts[0]++;
                            continue;
                        }
                    }
                    if (apply) placeRepository.writeTourApiMatch(id, null, null);
                    counts[1]++;
                } else {
                    if (apply) placeRepository.writeTourApiMatch(id, null, null);
                    counts[1]++;
                }
            }
            if (!apply) return;
        }
    }

    /** 아직 잇지 않은 방문 장소. 일정이 쓴 곳, 후보로 나온 곳, 알려진 곳, 관광지 순이다. */
    private List<Object[]> matchTargets(List<String> regions) {
        return jdbc.query("""
                SELECT p.id, p.name, p.category, p.latitude, p.longitude FROM places p
                WHERE p.active AND p.country = 'KR' AND p.merged_into_id IS NULL AND p.region IN (:regions)
                  AND p.source IN ('fsq', 'overture', 'tourapi', 'tourism', 'wikidata')
                  AND (:matchAll OR p.last_candidate_at IS NOT NULL OR p.wikidata_sitelinks > 0
                       OR EXISTS (SELECT 1 FROM itinerary_steps s WHERE s.place_id = p.id))
                  AND p.tourapi_content_id IS NULL AND p.tourapi_checked_at IS NULL
                  AND (p.place_role IS NULL OR p.place_role NOT IN ('NOT_VISITABLE', 'TRANSIT', 'LODGING'))
                  AND p.category NOT ILIKE '%lodging%' AND p.category NOT LIKE 'Travel and Transportation%'
                  AND p.category NOT LIKE 'Event%'
                ORDER BY EXISTS (SELECT 1 FROM itinerary_steps s WHERE s.place_id = p.id) DESC,
                         p.last_candidate_at DESC NULLS LAST, COALESCE(p.wikidata_sitelinks, 0) DESC,
                         CASE WHEN p.place_role IN ('SIGHT', 'ACTIVITY', 'MARKET') THEN 0 ELSE 1 END, p.id
                LIMIT :limit
                """, new MapSqlParameterSource("regions", regions).addValue("limit", PAGE).addValue("matchAll", matchAll),
                (rs, i) -> new Object[]{rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBigDecimal(4),
                        rs.getBigDecimal(5)});
    }

    private void fetchIntros(List<String> regions, int[] counts, boolean apply, List<String> changedIds,
                            Map<String, Integer> facts) throws TourApiClient.Unavailable {
        while (budgetLeft("detailIntro2", maxDetailCalls)) {
            List<Object[]> targets = limit(factTargets(regions, changedIds, false), "detailIntro2",
                    maxDetailCalls);
            if (targets.isEmpty()) return;
            List<Optional<JsonNode>> roots = callAll("detailIntro2", targets.stream()
                    .map(r -> "contentId=" + r[1] + "&contentTypeId=" + ((Number) r[2]).intValue()).toList());
            for (int i = 0; i < targets.size(); i++) {
                if (roots.get(i).isEmpty()) return;
                long id = ((Number) targets.get(i)[0]).longValue();
                String contentId = (String) targets.get(i)[1];
                int type = ((Number) targets.get(i)[2]).intValue();
                List<JsonNode> list = TourApiClient.items(roots.get(i).get());
                JsonNode item = list.isEmpty() ? objectMapper.createObjectNode() : list.get(0);
                var intro = storeIntro(id, contentId, type, item, apply, facts);
                counts[2]++;
                if (intro.hours()) {
                    counts[3]++;
                    facts.merge("opening_hours", 1, Integer::sum);
                }
                if (intro.fee()) counts[4]++;
            }
            if (!apply) return;
        }
    }

    record IntroResult(boolean hours, boolean fee) {}

    IntroResult storeIntro(long id, String contentId, int type, JsonNode item, boolean apply,
                           Map<String, Integer> facts) {
        if ((!item.isEmpty() && !contentId.equals(item.path("contentid").asText())) || !FIELDS.containsKey(type)) {
            return new IntroResult(false, false);
        }
        Map<String, String> official = officialText(item, type);
        String hours = officialHours(official, type);
        Integer fee = officialFee(official, type);
        String[] fields = FIELDS.get(type);
        if (apply) {
            if (official.isEmpty()) {
                jdbc.update("UPDATE places SET tourapi_detail_at = coalesce(tourapi_detail_at, now()) WHERE id = :id",
                        new MapSqlParameterSource("id", id));
            } else {
                writeDetail(id, official, hours, fee);
            }
        }
        List<String[]> claims = new ArrayList<>(introClaims(official));
        String rest = type == 32 ? null : official.get(fields[1]);
        addScheduleClaims(claims, official.get(fields[0]), rest, official.get("spendtime"));
        if (fee != null) claims.add(feeClaim(fee, official.get(fields[2])));
        storeFacts(id, "tourapi:" + contentId, claims, apply, facts);
        return new IntroResult(hours != null, fee != null);
    }

    private void fetchCommons(List<String> regions, int[] counts, boolean apply) throws TourApiClient.Unavailable {
        while (budgetLeft("detailCommon2", maxCommonCalls)) {
            List<Object[]> targets = limit(targets(regions, "tourapi_common_at"), "detailCommon2", maxCommonCalls);
            if (targets.isEmpty()) return;
            List<Optional<JsonNode>> roots = callAll("detailCommon2",
                    targets.stream().map(r -> "contentId=" + r[1]).toList());
            for (int i = 0; i < targets.size(); i++) {
                if (roots.get(i).isEmpty()) return;
                long id = ((Number) targets.get(i)[0]).longValue();
                List<JsonNode> list = TourApiClient.items(roots.get(i).get());
                if (apply && !list.isEmpty()) writeCommon(id, (String) targets.get(i)[1], list.get(0));
                if (apply) jdbc.update("UPDATE places SET tourapi_common_at = now() WHERE id = :id",
                        new MapSqlParameterSource("id", id));
                counts[5]++;
            }
            if (!apply) return;
        }
    }

    private void fetchImages(List<String> regions, int[] counts, boolean apply) throws TourApiClient.Unavailable {
        while (budgetLeft("detailImage2", maxImageCalls)) {
            List<Object[]> targets = limit(targets(regions, "tourapi_images_at"), "detailImage2", maxImageCalls);
            if (targets.isEmpty()) return;
            List<Optional<JsonNode>> roots = callAll("detailImage2",
                    targets.stream().map(r -> "contentId=" + r[1] + "&imageYN=Y&numOfRows=20").toList());
            for (int i = 0; i < targets.size(); i++) {
                if (roots.get(i).isEmpty()) return;
                long id = ((Number) targets.get(i)[0]).longValue();
                int added = 0;
                for (JsonNode img : TourApiClient.items(roots.get(i).get())) {
                    if (!targets.get(i)[1].equals(img.path("contentid").asText())) continue;
                    if (apply) added += addImage(id, img.path("originimgurl").asText(""), img.path("cpyrhtDivCd").asText(""),
                            "tourapi_extra", 0.55);
                }
                if (apply) jdbc.update("UPDATE places SET tourapi_images_at = now() WHERE id = :id",
                        new MapSqlParameterSource("id", id));
                if (added > 0) counts[6]++;
            }
            if (!apply) return;
        }
    }

    /**
     * detailInfo2의 항목(입장료·이용 안내·화장실…)을 출처별 사실로 남긴다. 소개 정보에 요금이 없던 장소는 입장료 항목에서
     * 공식 요금을 읽는다(웹·모델 값이 있던 요금은 writeOfficialFee가 덮지 않는다).
     */
    private void fetchInfos(List<String> regions, int[] counts, boolean apply, List<String> changedIds,
                            Map<String, Integer> facts) throws TourApiClient.Unavailable {
        while (budgetLeft("detailInfo2", maxInfoCalls)) {
            List<Object[]> targets = limit(factTargets(regions, changedIds, true), "detailInfo2", maxInfoCalls);
            if (targets.isEmpty()) return;
            List<Optional<JsonNode>> roots = callAll("detailInfo2", targets.stream()
                    .map(r -> "contentId=" + r[1] + "&contentTypeId=" + ((Number) r[2]).intValue()).toList());
            for (int i = 0; i < targets.size(); i++) {
                if (roots.get(i).isEmpty()) return;
                long id = ((Number) targets.get(i)[0]).longValue();
                String contentId = (String) targets.get(i)[1];
                List<Map<String, String>> items = infoItems(TourApiClient.items(roots.get(i).get()));
                if (!items.isEmpty()) {
                    if (apply) claim(id, contentId, "tourapi_info",
                            objectMapper.valueToTree(Map.of("items", items)).toString(), "detailInfo2");
                    var claims = new ArrayList<String[]>();
                    for (Map<String, String> item : items) {
                        String name = item.get("name");
                        String value = item.get("text");
                        addScheduleClaims(claims, value, name.contains("휴무") ? value : null,
                                name.replace(" ", "").contains("소요시간") ? value : null);
                        if (name.contains("주차")) claims.addAll(introClaims(Map.of("parking", value)));
                        if (name.contains("예약")) claims.addAll(introClaims(Map.of("reservation", value)));
                    }
                    Integer fee = feeOf(items);
                    if (fee != null) {
                        claims.add(feeClaim(fee, "detailInfo2 입장·관람·이용 요금"));
                        if (apply) placeRepository.writeOfficialFee(id, fee);
                        counts[4]++;
                    }
                    storeFacts(id, "tourapi:" + contentId + "/detailInfo2", claims, apply, facts);
                }
                if (apply) jdbc.update("UPDATE places SET tourapi_info_at = now() WHERE id = :id",
                        new MapSqlParameterSource("id", id));
                counts[7]++;
            }
            if (!apply) return;
        }
    }

    private List<Object[]> factTargets(List<String> regions, List<String> changedIds, boolean extra) {
        return jdbc.query("""
                SELECT p.id, p.tourapi_content_id, p.tourapi_content_type
                FROM places p
                WHERE p.active AND p.country = 'KR' AND p.merged_into_id IS NULL
                  AND p.region IN (:regions) AND p.tourapi_content_id IS NOT NULL
                  AND p.tourapi_content_type IN (12, 14, 28, 32, 38, 39)
                  AND (p.%s IS NULL OR p.tourapi_content_id IN (:changed))
                  AND (%s)
                ORDER BY EXISTS (SELECT 1 FROM itinerary_steps s WHERE s.place_id = p.id) DESC,
                         p.tourapi_content_id IN (:changed) DESC,
                         (p.opening_hours_source IS NULL OR p.admission_fee_source IS NULL) DESC,
                         p.last_candidate_at DESC NULLS LAST, COALESCE(p.wikidata_sitelinks, 0) DESC, p.id
                LIMIT :limit
                """.formatted(extra ? "tourapi_info_at" : "tourapi_detail_at", extra ? """
                p.admission_fee_source IS NULL OR NOT EXISTS (
                    SELECT 1 FROM place_fact_claims f WHERE f.place_id = p.id AND f.field = 'last_entry'
                      AND f.superseded_at IS NULL)
                """ : "true"), factParams(regions, changedIds),
                (rs, i) -> new Object[]{rs.getLong(1), rs.getString(2), rs.getInt(3)});
    }

    private MapSqlParameterSource factParams(List<String> regions, List<String> changedIds) {
        return new MapSqlParameterSource("regions", regions).addValue("changed", changedIds.isEmpty() ? List.of("") : changedIds)
                .addValue("limit", PAGE);
    }

    /** 반복 정보 이름·내용. 비어 있거나 판독할 수 없는 항목은 뺀다. */
    static List<Map<String, String>> infoItems(List<JsonNode> items) {
        List<Map<String, String>> out = new ArrayList<>();
        for (JsonNode item : items) {
            String name = OfficialHoursParser.clean(item.path("infoname").asText(null));
            String text = OfficialHoursParser.clean(item.path("infotext").asText(null));
            if (name == null || text == null) continue;
            out.add(Map.of("name", name, "text", text.length() > 800 ? text.substring(0, 800) : text));
        }
        return out;
    }

    /** 입장료·이용요금 항목의 성인 요금. 없거나 판독되지 않으면 null이다. */
    static Integer feeOf(List<Map<String, String>> items) {
        for (Map<String, String> item : items) {
            String name = item.get("name").replace(" ", "");
            if (name.contains("입장료") || name.contains("관람료") || name.contains("이용요금")) {
                Integer fee = OfficialHoursParser.admissionFee(item.get("text"));
                if (fee != null) return fee;
            }
        }
        return null;
    }

    /** 이번 실행 상한·오늘 남은 한도 안으로 대상을 자른다. */
    private List<Object[]> limit(List<Object[]> targets, String operation, int runCap) {
        int left = Math.min(client.remainingToday(operation), runCap - calls.getOrDefault(operation, 0));
        return left <= 0 ? List.of() : targets.subList(0, Math.min(targets.size(), left));
    }

    /**
     * 같은 기능을 동시에 부른다. 결과는 요청 순서이고, 한도를 다 쓴 자리부터는 빈 값이다. 응답을 읽지 못한 호출이 하나라도 있으면
     * 그 오류로 멈춘다(받은 결과는 쓰지 않아 다음 실행이 다시 받는다).
     */
    private List<Optional<JsonNode>> callAll(String operation, List<String> queries) throws TourApiClient.Unavailable {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(Math.max(1, concurrency));
        try {
            Map<String, java.util.concurrent.Future<Optional<JsonNode>>> requested = new LinkedHashMap<>();
            for (String query : queries) {
                requested.computeIfAbsent(query, key -> pool.submit(() -> call(operation, key)));
            }
            List<Optional<JsonNode>> out = new ArrayList<>();
            boolean exhausted = false;
            for (String query : queries) {
                try {
                    Optional<JsonNode> r = requested.get(query).get();
                    exhausted |= r.isEmpty();
                    out.add(exhausted ? Optional.empty() : r);
                } catch (java.util.concurrent.ExecutionException e) {
                    if (e.getCause() instanceof TourApiClient.Unavailable u) throw u;
                    throw new TourApiClient.Unavailable(operation + " " + e.getCause());
                }
            }
            return out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TourApiClient.Unavailable(operation + " 인터럽트");
        } finally {
            pool.shutdownNow();
        }
    }

    /** 관광공사 id가 있고 그 단계 조회 시각이 빈 장소. 일정이 쓴 곳·알려진 곳부터. */
    private List<Object[]> targets(List<String> regions, String column) {
        return jdbc.query("""
                SELECT p.id, p.tourapi_content_id FROM places p
                WHERE p.active AND p.country = 'KR' AND p.merged_into_id IS NULL
                  AND p.region IN (:regions) AND p.tourapi_content_id IS NOT NULL AND p.%s IS NULL
                ORDER BY EXISTS (SELECT 1 FROM itinerary_steps s WHERE s.place_id = p.id) DESC,
                         p.last_candidate_at DESC NULLS LAST, COALESCE(p.wikidata_sitelinks, 0) DESC, p.id
                LIMIT :limit
                """.formatted(column), new MapSqlParameterSource("regions", regions).addValue("limit", PAGE),
                (rs, i) -> new Object[]{rs.getLong(1), rs.getString(2)});
    }

    static Map<String, String> officialText(JsonNode item, int type) {
        Map<String, String> out = new LinkedHashMap<>();
        List<String> names = new ArrayList<>();
        String[] f = FIELDS.get(type);
        if (f != null) for (String name : f) if (name != null) names.add(name);
        names.addAll(EXTRA_FIELDS.getOrDefault(type, List.of()));
        for (String field : names) {
            String text = OfficialHoursParser.clean(item.path(field).asText(null));
            if (text != null) out.put(field, text);
        }
        return out;
    }

    /** 저장된 원문(attributes.official)에서 다시 만든 공식 영업시간. 웹 값이 거둬지면 이 값으로 되돌린다. */
    static String officialHours(Map<String, String> official, Integer type) {
        String[] f = type == null ? null : FIELDS.get(type);
        if (f == null || official == null || type == 32) return null;
        return OfficialHoursParser.toOpeningHours(official.get(f[0]), official.get(f[1]));
    }

    /** 저장된 원문의 공식 입장료(원). 요금 필드가 없는 종류는 null이다. */
    static Integer officialFee(Map<String, String> official, Integer type) {
        String[] f = type == null ? null : FIELDS.get(type);
        if (f == null || f[2] == null || official == null) return null;
        return OfficialHoursParser.admissionFee(official.get(f[2]));
    }

    /** 원문 필드에서 주차·예약·문의 전화를 사실로 남긴다. 판단이 서지 않는 문구는 남기지 않는다. */
    static List<String[]> introClaims(Map<String, String> official) {
        List<String[]> out = new ArrayList<>();
        official.forEach((field, text) -> {
            if (field.startsWith("parking")) {
                boolean no = PARKING_NO.matcher(text.strip()).find();
                if (no || PARKING_YES.matcher(text.strip()).find()) {
                    out.add(new String[]{"parking", "{\"available\": " + !no + "}", text});
                }
            } else if (field.startsWith("reservation")) {
                if (RESERVATION_REQUIRED.matcher(text).find()) {
                    out.add(new String[]{"reservation", "{\"required\": true}", text});
                } else if (RESERVATION_NOT_NEEDED.matcher(text.strip()).find()) {
                    out.add(new String[]{"reservation", "{\"required\": false}", text});
                }
            } else if (field.startsWith("infocenter")) {
                Matcher m = Pattern.compile("(0\\d{1,2}[-)\\s]?\\d{3,4}-\\d{4}|1\\d{3}-\\d{4})").matcher(text);
                if (m.find()) out.add(new String[]{"phone", "{\"number\": \"" + m.group(1) + "\"}", text});
            }
        });
        return out;
    }

    void addScheduleClaims(List<String[]> claims, String hours, String rest, String duration) {
        if (rest != null) {
            boolean none = rest.matches("연중\\s*무휴|휴무일\\s*없음");
            boolean conditional = rest.matches("(?s).*(공휴일|격주|명절|계절|임시|첫째|둘째|셋째|넷째|마지막).*");
            List<String> days = conditional ? List.of()
                    : OfficialHoursParser.closedDays(rest).stream().map(DAYS::get).toList();
            if (none || !days.isEmpty()) {
                var value = objectMapper.valueToTree(Map.of("days", days, "none", none, "irregular", false));
                claims.add(new String[]{"closed_days", value.toString(), rest});
            }
        }
        if (hours != null) {
            if (!hours.matches("(?s).*(계절|동절기|하절기|주말|평일|공휴일|부터|까지.*까지).*")) {
                Matcher last = LAST_ENTRY.matcher(hours);
                Matcher before = BEFORE_CLOSE.matcher(hours);
                if (last.find()) {
                    int minute = Integer.parseInt(last.group(1)) * 60 + Integer.parseInt(last.group(2));
                    if (!last.find()) claims.add(new String[]{"last_entry",
                            objectMapper.createObjectNode().put("minute", minute).toString(), hours});
                } else if (before.find()) {
                    int minutes = Integer.parseInt(before.group(1));
                    if (!before.find()) claims.add(new String[]{"last_entry",
                            objectMapper.createObjectNode().put("before_close", minutes).toString(), hours});
                }
            }
        }
        if (duration != null) claims.add(new String[]{"visit_duration",
                objectMapper.createObjectNode().put("text", duration).toString(), duration});
    }

    private String[] feeClaim(int amount, String evidence) {
        return new String[]{"admission_fee", objectMapper.createObjectNode().put("amount", amount)
                .put("currency", "KRW").put("free", amount == 0).toString(), evidence};
    }

    private void storeFacts(long id, String sourceRef, List<String[]> claims, boolean apply, Map<String, Integer> counts) {
        Map<String, String[]> byField = new LinkedHashMap<>();
        for (String[] value : claims) byField.putIfAbsent(value[0], value);
        byField.forEach((field, value) -> {
            if (apply) claimFrom(id, sourceRef, field, value[1], value[2]);
            counts.merge(field, 1, Integer::sum);
        });
    }

    private void writeCommon(long id, String contentId, JsonNode item) {
        String tel = OfficialHoursParser.clean(item.path("tel").asText(null));
        if (tel != null && tel.length() <= 40 && tel.replaceAll("\\D", "").length() >= 8) {
            ObjectNode v = objectMapper.createObjectNode().put("number", tel);
            claim(id, contentId, "phone", v.toString(), "tel");
        }
        String homepage = item.path("homepage").asText("");
        Matcher m = HREF.matcher(homepage);
        if (m.find()) {
            String url = m.group(1) != null ? m.group(1) : m.group(2);
            claim(id, contentId, "website", objectMapper.createObjectNode().put("url", url).toString(), "homepage");
        }
        String overview = OfficialHoursParser.clean(item.path("overview").asText(null));
        if (overview != null && overview.length() >= 20) {
            claim(id, contentId, "description", objectMapper.createObjectNode()
                    .put("text", overview.length() > 600 ? overview.substring(0, 600) : overview).put("lang", "ko")
                    .toString(), "overview");
        }
        if (contentId.equals(item.path("contentid").asText())) {
            addImage(id, item.path("firstimage").asText(""), item.path("cpyrhtDivCd").asText(""), "tourapi", 0.7);
        }
    }

    private void claim(long id, String contentId, String field, String value, String evidence) {
        claimFrom(id, "tourapi:" + contentId, field, value, evidence);
    }

    private void claimFrom(long id, String sourceRef, String field, String value, String evidence) {
        jdbc.update("""
                INSERT INTO place_fact_claims (place_id, field, value, source_kind, source_ref, method, evidence)
                VALUES (:id, :field, CAST(:value AS jsonb), 'TOURISM', :ref, 'dataset', :evidence)
                ON CONFLICT (place_id, field, source_ref, method) DO UPDATE SET value = EXCLUDED.value,
                    evidence = EXCLUDED.evidence, observed_at = now(), superseded_at = NULL
                WHERE place_fact_claims.value IS DISTINCT FROM EXCLUDED.value
                   OR place_fact_claims.evidence IS DISTINCT FROM EXCLUDED.evidence
                   OR place_fact_claims.superseded_at IS NOT NULL
                """, new MapSqlParameterSource("id", id).addValue("field", field).addValue("value", value)
                .addValue("ref", sourceRef)
                .addValue("evidence", evidence.length() > 500 ? evidence.substring(0, 500) : evidence));
    }

    /**
     * 관광공사 사진은 공공누리 유형(cpyrhtDivCd)을 출처 표시와 함께 그대로 보여 줄 수 있다. 유형이 비어 있으면 보여 주지 않는다.
     *
     * @return 넣은 행 수
     */
    private int addImage(long id, String url, String copyright, String basis, double score) {
        if (url == null || url.isBlank() || !url.startsWith("http")) return 0;
        String secure = TourApiSeeder.secureImageUrl(url);
        if (!secure.startsWith("https://tong.visitkorea.or.kr/") && !secure.startsWith("https://cdn.visitkorea.or.kr/")) return 0;
        String license = switch (copyright) {
            case "Type1" -> "공공누리 제1유형";
            case "Type3" -> "공공누리 제3유형";
            default -> null;
        };
        return jdbc.update("""
                INSERT INTO place_images (place_id, url, source, page_url, usage, license, credit, match_basis, score,
                                          status, checked_at)
                VALUES (:id, :url, 'tourapi', NULL, :usage, :license, '한국관광공사', :basis, :score, 'UNCHECKED', NULL)
                ON CONFLICT (place_id, url) DO UPDATE SET source='tourapi', usage=excluded.usage,
                    license=excluded.license, credit=excluded.credit, match_basis=excluded.match_basis,
                    score=excluded.score, status='UNCHECKED', checked_at=NULL, display_rank=NULL
                WHERE place_images.source IN ('legacy','tourapi') AND (place_images.status='STALE'
                      OR place_images.license IS DISTINCT FROM excluded.license)
                """, new MapSqlParameterSource("id", id).addValue("url", secure)
                .addValue("usage", license == null ? "CANDIDATE" : "SERVE").addValue("license", license)
                .addValue("basis", basis).addValue("score", score));
    }

    private void writeDetail(long id, Map<String, String> official, String hours, Integer fee) {
        try {
            placeRepository.writeTourApiDetail(id, objectMapper.writeValueAsString(official), hours, fee);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<TourApiMatcher.Hit> hits(JsonNode root) {
        List<TourApiMatcher.Hit> hits = new ArrayList<>();
        for (JsonNode i : TourApiClient.items(root)) {
            double lat = i.path("mapy").asDouble(0);
            double lng = i.path("mapx").asDouble(0);
            if (lat == 0 || lng == 0) continue;
            hits.add(new TourApiMatcher.Hit(i.path("title").asText(""), i.path("contentid").asText(),
                    i.path("contenttypeid").asInt(0), lat, lng));
        }
        return hits;
    }
}
