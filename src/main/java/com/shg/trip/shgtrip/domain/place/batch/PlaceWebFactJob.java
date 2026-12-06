package com.shg.trip.shgtrip.domain.place.batch;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.place.web.WebFacts;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 웹 수집(place-pipeline {@code pipeline/web})이 남긴 출처별 사실과 사진 후보를 places에 반영한다. 외부 호출은 없다.
 * 웹에서 쓴 값은 매 실행 지금 남은 사실로 다시 정한다. 출처가 거둬지거나 수준이 내려가면 관광공사 원문(attributes.official)에서
 * 다시 만든 값으로 되돌리고, 원문도 없으면 지운다.
 * <ul>
 *   <li>영업시간·휴무: 웹 출처가 아닌 지금 값보다 수준이 높을 때만 덮는다. 관광공사 원문은 장소 공식 사이트만 덮는다.
 *   휴무는 시간과 같은 수준 이상일 때만 합친다. 안내 사이트 영업시간·휴무·입장료는 두 사이트 이상이 일치할 때만 쓴다.</li>
 *   <li>입장료: 웹 값이 모델 추정을 덮고 admission_fee_source로 보강이 다시 덮지 못하게 한다. 관광공사 요금은 공식 사이트만 덮는다.</li>
 *   <li>홈페이지·전화: 확인된 공식 페이지와 가장 믿을 만한 전화번호. 출처가 없어지면 지운다.</li>
 *   <li>사진: 사진이 없는 장소에만 SERVE·OK 후보 중 점수가 높은 것을 쓴다.</li>
 * </ul>
 */
@Slf4j
@Component
@Profile("batch")
@RequiredArgsConstructor
public class PlaceWebFactJob {

    private static final int PAGE_SIZE = 500;
    /** 같은 이미지 주소를 이만큼의 장소가 쓰면 사이트 공용 이미지(로고·배너)로 본다. */
    private static final int SHARED_IMAGE_PLACES = 3;
    /** place-pipeline images.PREVIEW_LICENSE와 같다. 미리보기 사진인지 이 값으로 가린다. */
    static final String PREVIEW_LICENSE = "공식 사이트 미리보기";
    private static final int TOURAPI_RANK = WebFacts.rankOfStored(WebFacts.SOURCE_TOURAPI);

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    /** 공식·관광기관 페이지의 공유용 대표 이미지(PREVIEW)를 사진이 없는 장소에 쓴다. 끄면 공개 라이선스 사진만 쓴다. */
    @org.springframework.beans.factory.annotation.Value("${batch.web-facts.preview-images:false}")
    private boolean previewImages;

    /**
     * @param officialHours 관광공사 원문으로 다시 만든 영업시간(없으면 null)
     * @param officialFee   관광공사 원문의 입장료(원, 없으면 null)
     */
    record Row(long id, String country, String openingHours, String hoursSource, Integer fee, Integer feeLocal,
               String currency, String feeSource, String officialHours, Integer officialFee, String website,
               String phone) {}

    /** set 플래그가 false인 값은 바꾸지 않는다. set이고 값이 null이면 지운다. */
    record Update(boolean setHours, String hours, String hoursSource, boolean setFee, WebFacts.Fee fee,
                  String feeSource, boolean setWebsite, String website, boolean setPhone, String phone) {
        boolean empty() {
            return !setHours && !setFee && !setWebsite && !setPhone;
        }
    }

    public record Counts(int places, int hours, int hoursRestored, int fees, int websites, int phones, int images) {}

    public Counts run() {
        List<Long> ids = jdbc.queryForList("""
                SELECT place_id FROM place_fact_claims
                UNION SELECT place_id FROM place_web_sources WHERE status = 'CONFIRMED'
                UNION SELECT id FROM places WHERE opening_hours_source IN ('site', 'tourism', 'listing')
                    OR admission_fee_source IS NOT NULL OR website_url IS NOT NULL OR phone IS NOT NULL
                ORDER BY 1
                """, new MapSqlParameterSource(), Long.class);
        int hours = 0, restored = 0, fees = 0, websites = 0, phones = 0;
        for (int i = 0; i < ids.size(); i += PAGE_SIZE) {
            List<Long> page = ids.subList(i, Math.min(ids.size(), i + PAGE_SIZE));
            List<Row> rows = rows(page);
            Map<Long, List<WebFacts.Claim>> claims = claims(page);
            Map<Long, String> pages = officialPages(page);
            for (Row r : rows) {
                Update u = decide(r, claims.getOrDefault(r.id(), List.of()), pages.get(r.id()));
                if (u.empty()) continue;
                write(r.id(), u);
                if (u.setHours()) {
                    if (WebFacts.SOURCE_TOURAPI.equals(u.hoursSource()) || u.hours() == null) restored++;
                    else hours++;
                }
                if (u.setFee()) fees++;
                if (u.setWebsite()) websites++;
                if (u.setPhone()) phones++;
            }
        }
        int images = pickImages();
        log.info("[웹 사실] 대상 {}곳, 영업시간 {}곳(원문 복원·지움 {}), 입장료 {}곳, 홈페이지 {}곳, 전화 {}곳, 사진 {}곳",
                ids.size(), hours, restored, fees, websites, phones, images);
        return new Counts(ids.size(), hours, restored, fees, websites, phones, images);
    }

    static Update decide(Row r, List<WebFacts.Claim> claims, String officialPage) {
        // 한 기간만의 시간은 쓰지 않으니 고를 때도 빼야 다른 페이지의 온전한 시간이 밀리지 않는다.
        List<WebFacts.Claim> regularSchedule = claims.stream().filter(c -> !c.value().path("partial").asBoolean(false)).toList();
        Optional<WebFacts.Claim> hoursClaim = WebFacts.usable(WebFacts.best(regularSchedule, "opening_hours"), regularSchedule);
        Optional<WebFacts.Claim> closedClaim = WebFacts.usable(WebFacts.best(regularSchedule, "closed_days"), regularSchedule);
        // 휴무는 시간과 같은 수준 이상일 때만 합친다. 낮은 출처 휴무가 공식 시간의 수준을 끌어내리지 않게 한다.
        if (hoursClaim.isPresent() && closedClaim.isPresent()
                && WebFacts.rank(closedClaim.get().sourceKind()) < WebFacts.rank(hoursClaim.get().sourceKind())) {
            closedClaim = Optional.empty();
        }
        String webText = WebFacts.openingHoursText(hoursClaim.map(WebFacts.Claim::value).orElse(null),
                closedClaim.map(WebFacts.Claim::value).orElse(null));
        Optional<WebFacts.Claim> closed = closedClaim;
        int webRank = hoursClaim.or(() -> closed).map(c -> WebFacts.rank(c.sourceKind())).orElse(0);
        String webSource = hoursClaim.or(() -> closed).map(c -> WebFacts.storedSource(c.sourceKind())).orElse(null);

        boolean hoursFromWeb = r.hoursSource() != null && WebFacts.WEB_SOURCES.contains(r.hoursSource());
        String hours = r.openingHours(), hoursSource = r.hoursSource();
        if (hoursFromWeb) {
            // 웹이 쓴 값은 지금 남은 웹 사실과 관광공사 원문 중 수준이 높은 쪽으로 다시 정한다.
            if (webText != null && (r.officialHours() == null || webRank > TOURAPI_RANK)) {
                hours = webText;
                hoursSource = webSource;
            } else if (r.officialHours() != null) {
                hours = r.officialHours();
                hoursSource = WebFacts.SOURCE_TOURAPI;
            } else {
                hours = null;
                hoursSource = null;
            }
        } else if (r.openingHours() == null && r.officialHours() != null) {
            // 무효화가 비운 행도 원문이 남아 있으면 원문을 기준으로 본다. 웹 값은 공식 사이트일 때만 원문보다 앞선다.
            boolean web = webText != null && webRank > TOURAPI_RANK;
            hours = web ? webText : r.officialHours();
            hoursSource = web ? webSource : WebFacts.SOURCE_TOURAPI;
        } else if (webText != null && (r.openingHours() == null || webRank > WebFacts.rankOfStored(r.hoursSource()))) {
            hours = webText;
            hoursSource = webSource;
        }
        boolean setHours = !Objects.equals(hours, r.openingHours()) || !Objects.equals(hoursSource, r.hoursSource());

        Optional<WebFacts.Claim> feeClaim = WebFacts.usable(WebFacts.best(claims, "admission_fee"), claims);
        Optional<WebFacts.Fee> webFee = feeClaim.flatMap(c -> WebFacts.fee(c.value(), r.country()))
                .filter(f -> r.officialFee() == null || WebFacts.rank(feeClaim.get().sourceKind()) > TOURAPI_RANK);
        WebFacts.Fee current = new WebFacts.Fee(r.fee(), r.feeLocal(), r.currency());
        WebFacts.Fee fee = current;
        String feeSource = r.feeSource();
        if (webFee.isPresent()) {
            fee = webFee.get();
            feeSource = WebFacts.storedSource(feeClaim.get().sourceKind());
        } else if (r.feeSource() != null) {
            fee = new WebFacts.Fee(r.officialFee(), null, null);
            feeSource = null;
        }
        boolean setFee = !Objects.equals(fee, current) || !Objects.equals(feeSource, r.feeSource());

        String phone = WebFacts.best(claims, "phone").flatMap(c -> WebFacts.phone(c.value())).orElse(null);
        // 확인된 공식 페이지가 없으면 관광기관 원문이 알려 준 홈페이지를 쓴다(안내 사이트 주소는 쓰지 않는다).
        String website = officialPage != null ? officialPage : WebFacts.best(claims, "website")
                .filter(c -> WebFacts.rank(c.sourceKind()) >= TOURAPI_RANK)
                .map(c -> c.value().path("url").asText(null)).filter(u -> u != null && u.startsWith("http"))
                .orElse(null);
        return new Update(setHours, hours, hoursSource, setFee, fee, feeSource,
                !Objects.equals(website, r.website()), website,
                !Objects.equals(phone, r.phone()), phone);
    }

    private void write(long id, Update u) {
        MapSqlParameterSource p = new MapSqlParameterSource("id", id)
                .addValue("setHours", u.setHours()).addValue("hours", u.hours()).addValue("hoursSource", u.hoursSource())
                .addValue("setFee", u.setFee()).addValue("fee", u.fee().krw()).addValue("feeLocal", u.fee().local())
                .addValue("currency", u.fee().currency()).addValue("feeSource", u.feeSource())
                .addValue("setWebsite", u.setWebsite()).addValue("website", u.website())
                .addValue("setPhone", u.setPhone()).addValue("phone", u.phone());
        jdbc.update("""
                UPDATE places SET
                    opening_hours = CASE WHEN :setHours THEN CAST(:hours AS text) ELSE opening_hours END,
                    opening_hours_source = CASE WHEN :setHours THEN CAST(:hoursSource AS varchar)
                                                ELSE opening_hours_source END,
                    admission_fee = CASE WHEN :setFee THEN CAST(:fee AS integer) ELSE admission_fee END,
                    admission_fee_local = CASE WHEN :setFee THEN CAST(:feeLocal AS integer) ELSE admission_fee_local END,
                    admission_currency = CASE WHEN :setFee THEN CAST(:currency AS varchar) ELSE admission_currency END,
                    admission_fee_source = CASE WHEN :setFee THEN CAST(:feeSource AS varchar) ELSE admission_fee_source END,
                    website_url = CASE WHEN :setWebsite THEN CAST(:website AS text) ELSE website_url END,
                    phone = CASE WHEN :setPhone THEN CAST(:phone AS varchar) ELSE phone END,
                    updated_at = now()
                WHERE id = :id
                """, p);
    }

    private List<Row> rows(List<Long> ids) {
        return jdbc.query("""
                SELECT id, country, opening_hours, opening_hours_source, admission_fee, admission_fee_local,
                       admission_currency, admission_fee_source, website_url, phone, tourapi_content_type,
                       CAST(attributes -> 'official' AS text) AS official
                FROM places WHERE id IN (:ids)
                """, new MapSqlParameterSource("ids", ids), (rs, i) -> {
            Map<String, String> official = officialText(rs.getString("official"));
            Integer type = rs.getObject("tourapi_content_type", Integer.class);
            return new Row(rs.getLong("id"), rs.getString("country"), rs.getString("opening_hours"),
                    rs.getString("opening_hours_source"), (Integer) rs.getObject("admission_fee"),
                    (Integer) rs.getObject("admission_fee_local"), rs.getString("admission_currency"),
                    rs.getString("admission_fee_source"), TourApiDetailJob.officialHours(official, type),
                    TourApiDetailJob.officialFee(official, type), rs.getString("website_url"), rs.getString("phone"));
        });
    }

    private Map<Long, List<WebFacts.Claim>> claims(List<Long> ids) {
        Map<Long, List<WebFacts.Claim>> out = new HashMap<>();
        jdbc.query("""
                SELECT place_id, field, value::text AS value, source_kind, method, observed_at, source_ref
                FROM place_fact_claims WHERE place_id IN (:ids) AND superseded_at IS NULL
                """, new MapSqlParameterSource("ids", ids), rs -> {
            out.computeIfAbsent(rs.getLong("place_id"), k -> new ArrayList<>()).add(new WebFacts.Claim(
                    rs.getString("field"), json(rs.getString("value")), rs.getString("source_kind"),
                    rs.getString("method"), rs.getObject("observed_at", OffsetDateTime.class),
                    rs.getString("source_ref")));
        });
        return out;
    }

    /** 장소마다 확인된 공식 페이지 하나(이름이 가장 잘 맞는 것, 같으면 짧은 주소). 리다이렉트 뒤 주소를 쓴다. */
    private Map<Long, String> officialPages(List<Long> ids) {
        Map<Long, String> out = new HashMap<>();
        jdbc.query("""
                SELECT DISTINCT ON (s.place_id) s.place_id, coalesce(w.final_url, w.url) AS url
                FROM place_web_sources s JOIN web_pages w ON w.id = s.page_id
                WHERE s.place_id IN (:ids) AND s.status = 'CONFIRMED' AND s.kind = 'OFFICIAL' AND w.status = 'OK'
                  AND s.discovered_by <> 'link'
                ORDER BY s.place_id, s.match_score DESC NULLS LAST, length(coalesce(w.final_url, w.url))
                """, new MapSqlParameterSource("ids", ids), rs -> {
            out.put(rs.getLong("place_id"), rs.getString("url"));
        });
        return out;
    }

    /** 보여 줄 수 있는 사진 조건. 여러 장소가 함께 쓰는 이미지와 띠 배너는 그 장소 사진이 아니다. */
    private static final String SHOWABLE_IMAGE = """
            i.status = 'OK' AND i.url LIKE 'https://%'
            AND ((i.usage = 'SERVE' AND i.license IS NOT NULL) OR (:preview AND i.usage = 'PREVIEW'))
            AND (i.match_basis !~ '^(depicts|p18):' OR split_part(i.match_basis, ':', 2) = p.wikidata_id)
            AND i.url NOT IN (SELECT url FROM place_images GROUP BY url HAVING count(DISTINCT place_id) >= :sharedPlaces)
            AND (i.width IS NULL OR i.height IS NULL OR i.width <= 3 * i.height)
            """;
    /** 장소 상세에 보여 줄 사진 수. 응답 크기와 원본 사이트로 나가는 요청을 묶는다. */
    private static final int SHOWN_IMAGES = 6;

    /**
     * 사진이 없는 장소에만 쓴다. 공개 라이선스(SERVE)를 먼저, 없으면 공식·관광기관 페이지의 공유용 대표 이미지(PREVIEW)를 쓴다.
     * 그사이 다른 단계가 사진을 채운 행은 덮지 않는다.
     */
    private int pickImages() {
        MapSqlParameterSource params = new MapSqlParameterSource("sharedPlaces", SHARED_IMAGE_PLACES)
                .addValue("preview", previewImages).addValue("shown", SHOWN_IMAGES)
                .addValue("previewLicense", PREVIEW_LICENSE);
        // 후보는 남겨 재확인한다. 검증 실패가 현재 대표 주소와 일치할 때만 교체한다.
        jdbc.update("""
                UPDATE places p SET image_url=NULL, image_credit=NULL, image_license=NULL,
                    image_source_url=NULL, image_wikidata_id=NULL, updated_at=now()
                FROM place_images i WHERE p.active AND p.id=i.place_id AND p.image_url=i.url
                    AND (i.status IN ('BROKEN','NOT_IMAGE','TOO_SMALL','ROBOTS')
                      OR (i.source='tourapi' AND i.usage='CANDIDATE')
                      OR (i.match_basis ~ '^(depicts|p18):' AND split_part(i.match_basis, ':', 2) IS DISTINCT FROM p.wikidata_id))
                """, params);
        jdbc.update("""
                UPDATE places p SET image_credit=left(i.credit,255), image_license=i.license,
                    image_source_url=coalesce(i.page_url,p.image_source_url), updated_at=now()
                FROM place_images i WHERE p.active AND p.id=i.place_id AND p.image_url=i.url
                    AND p.image_license IS NULL AND i.usage='SERVE' AND i.status='OK' AND i.license IS NOT NULL
                """, params);
        int upgraded = jdbc.update("""
                WITH best AS (
                    SELECT DISTINCT ON (i.place_id) i.place_id, i.url, i.credit, i.license, i.page_url
                    FROM place_images i JOIN places p ON p.id = i.place_id
                    WHERE p.active AND p.image_license = :previewLicense AND i.usage = 'SERVE' AND\s""" + SHOWABLE_IMAGE + """
                    ORDER BY i.place_id, i.score DESC NULLS LAST, i.width DESC NULLS LAST, i.id
                )
                UPDATE places p SET image_url = b.url, image_credit = left(b.credit, 255), image_license = b.license,
                    image_source_url = b.page_url, updated_at = now()
                FROM best b WHERE p.id = b.place_id AND p.image_license = :previewLicense
                """, params);
        int picked = jdbc.update("""
                WITH best AS (
                    SELECT DISTINCT ON (i.place_id) i.place_id, i.url, i.credit, i.license, i.page_url
                    FROM place_images i JOIN places p ON p.id = i.place_id
                    WHERE p.image_url IS NULL AND p.active AND\s""" + SHOWABLE_IMAGE + """
                    ORDER BY i.place_id, CASE i.usage WHEN 'SERVE' THEN 0 ELSE 1 END, i.score DESC NULLS LAST,
                             i.width DESC NULLS LAST, i.id
                )
                UPDATE places p SET image_url = b.url, image_credit = left(b.credit, 255), image_license = b.license,
                    image_source_url = b.page_url, updated_at = now()
                FROM best b WHERE p.id = b.place_id AND p.image_url IS NULL
                """, params);
        rankShownImages(params);
        return upgraded + picked;
    }

    /** 대표 사진을 1번으로, 공개 라이선스·점수·크기 순으로 보여 줄 순서를 다시 정한다. 조건에서 빠진 사진은 순서를 지운다. */
    private void rankShownImages(MapSqlParameterSource params) {
        jdbc.update("""
                WITH ranked AS (
                    SELECT i.id, row_number() OVER (PARTITION BY i.place_id
                               ORDER BY (i.url = p.image_url) DESC, CASE i.usage WHEN 'SERVE' THEN 0 ELSE 1 END,
                                        i.score DESC NULLS LAST, i.width DESC NULLS LAST, i.id) AS rank
                    FROM place_images i JOIN places p ON p.id = i.place_id
                    WHERE p.active AND\s""" + SHOWABLE_IMAGE + """
                ),
                target AS (
                    SELECT i.id, CASE WHEN r.rank <= :shown THEN r.rank END AS rank
                    FROM place_images i LEFT JOIN ranked r ON r.id = i.id
                )
                UPDATE place_images i SET display_rank = t.rank
                FROM target t WHERE t.id = i.id AND i.display_rank IS DISTINCT FROM t.rank
                """, params);
    }

    private Map<String, String> officialText(String text) {
        if (text == null) return null;
        try {
            return objectMapper.readValue(text, new TypeReference<Map<String, String>>() {});
        } catch (Exception e) {
            return null;
        }
    }

    private JsonNode json(String text) {
        try {
            return objectMapper.readTree(text);
        } catch (Exception e) {
            return objectMapper.nullNode();
        }
    }
}
