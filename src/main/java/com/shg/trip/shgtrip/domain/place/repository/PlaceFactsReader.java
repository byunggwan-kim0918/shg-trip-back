package com.shg.trip.shgtrip.domain.place.repository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.place.batch.OfficialHoursParser;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 장소마다 일정 짜기·검사가 보는 사실 한 벌. {@code place_facts}(보강 배치의 방문 가치·상위 장소·휴무 요일)와
 * {@code place_fact_claims}(웹·관광기관에서 모은 입장료·마지막 입장·휴무·식사 가격·메뉴)를 함께 읽는다. 둘 다 없는 장소는 결과에 없다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PlaceFactsReader {

    private final NamedParameterJdbcTemplate named;
    private final ObjectMapper objectMapper;

    /**
     * @param value     방문 가치 0~3. 0은 여행자가 일부러 갈 곳이 아니다
     * @param partOf    대표 장소 이름. 다른 관광지 안의 시설이거나 같은 곳의 다른 이름일 때만 있다
     * @param reachable 일반 관광객이 들어갈 수 있는지
     * @param closedDays 정기 휴무 요일. 모르면 빈 집합이다. 확인된 웹 사실이 있으면 그 값이 보강 배치 값보다 앞선다
     * @param visit      웹 사실. 없으면 {@link VisitFacts#NONE}
     */
    public record PlaceFact(Integer value, String partOf, Boolean reachable, Set<DayOfWeek> closedDays,
                            VisitFacts visit) {

        public PlaceFact {
            closedDays = closedDays == null || closedDays.isEmpty() ? Set.of() : Set.copyOf(closedDays);
            visit = visit == null ? VisitFacts.NONE : visit;
        }

        public PlaceFact(Integer value, String partOf, Boolean reachable, Set<DayOfWeek> closedDays) {
            this(value, partOf, reachable, closedDays, VisitFacts.NONE);
        }

        PlaceFact withVisit(VisitFacts web) {
            return new PlaceFact(value, partOf, reachable, mergedClosedDays(closedDays, web), web);
        }

        public boolean notWorthVisiting() {
            return Boolean.FALSE.equals(reachable) || (value != null && value == 0);
        }
    }

    public Map<Long, PlaceFact> find(Collection<Long> placeIds) {
        Map<Long, PlaceFact> out = new HashMap<>();
        if (placeIds == null || placeIds.isEmpty()) return out;
        try {
            named.query("select place_id, facts::text from place_facts where place_id in (:ids)",
                    Map.of("ids", placeIds), rs -> {
                        out.put(rs.getLong(1), parse(rs.getString(2)));
                    });
        } catch (DataAccessException e) {
            // 사실이 없으면 생성은 사실 없이 진행한다(테이블을 아직 채우지 않은 환경).
            log.warn("장소 사실 조회 실패: {}", e.getMessage());
        }
        findWebFacts(placeIds).forEach((id, web) -> out.merge(id,
                new PlaceFact(null, null, null, null).withVisit(web), (batch, ignored) -> batch.withVisit(web)));
        return out;
    }

    /**
     * 대체된 사실·추정 모델 출처는 읽지 않는다. Hot Pepper 원문은 가공·일정 사용이 막혀 있어 그 주소의 사실도 거른다.
     * places의 입장료도 같은 규칙으로 고르도록 출처 수준을 붙여 함께 읽는다.
     */
    private Map<Long, VisitFacts> findWebFacts(Collection<Long> placeIds) {
        Map<Long, List<VisitFactsParser.Claim>> byPlace = new HashMap<>();
        try {
            named.query("""
                    select c.place_id, c.field, c.value::text, c.source_kind, c.source_ref, c.observed_at
                    from place_fact_claims c join places p on p.id = c.place_id
                    where c.place_id in (:ids) and c.superseded_at is null
                      and c.field in ('admission_fee', 'last_entry', 'last_order', 'closed_days', 'price_range', 'menu', 'meal_service', 'reservation',
                                    'opening_hours', 'description', 'closure_period', 'seasonal_hours', 'transport_access', 'venue_membership',
                                    'listing_status', 'access_requirements', 'lodging_type')
                      and (c.field <> 'lodging_type' or p.place_role = 'LODGING')
                      and c.source_kind <> 'MODEL' and c.source_ref not like '%hotpepper.jp%'
                      and (c.field <> 'description' or exists (
                        select 1 from unnest(array[p.name, p.name_ko]) n(name)
                        where length(place_name_key(n.name)) >= 2
                          and strpos(place_name_key(c.value ->> 'text'), place_name_key(n.name)) > 0
                      ))
                    union all
                    select id, 'admission_fee',
                           json_build_object('free', coalesce(admission_fee, admission_fee_local) = 0,
                                             'amount', coalesce(admission_fee, admission_fee_local),
                                             'currency', case when admission_fee is not null then 'KRW'
                                                              else admission_currency end,
                                             'officialText', coalesce(attributes -> 'official' ->> 'usefee',
                                                                      attributes -> 'official' ->> 'usefeeleports'))::text,
                           case admission_fee_source when 'site' then 'OFFICIAL' when 'official' then 'OFFICIAL'
                                when 'tourism' then 'TOURISM' when 'reference' then 'REFERENCE'
                                when 'listing' then 'LISTING' else 'ENRICHED' end,
                           'places.admission_fee', null::timestamptz
                    from places
                    where id in (:ids) and coalesce(admission_fee, admission_fee_local) is not null
                    """, Map.of("ids", placeIds), rs -> {
                try {
                    JsonNode value = objectMapper.readTree(rs.getString(3));
                    byPlace.computeIfAbsent(rs.getLong(1), k -> new java.util.ArrayList<>())
                            .add(new VisitFactsParser.Claim(rs.getString(2), value,
                                    sourceKindOf(rs.getString(4), value), rs.getString(5),
                                    rs.getObject(6, java.time.OffsetDateTime.class)));
                } catch (Exception e) {
                    log.debug("장소 사실 값 해석 실패 place={}: {}", rs.getLong(1), e.getMessage());
                }
            });
        } catch (DataAccessException e) {
            log.warn("장소 웹 사실 조회 실패: {}", e.getMessage());
        }
        Map<Long, VisitFacts> out = new HashMap<>();
        byPlace.forEach((id, claims) -> {
            VisitFacts facts = VisitFactsParser.parse(claims);
            if (facts != VisitFacts.NONE) out.put(id, facts);
        });
        return out;
    }

    /**
     * 관광공사 상세 반영은 출처 없이 입장료를 적는다. 저장된 금액이 관광공사 원문을 다시 읽은 값과 같으면
     * 보강 추정이 아니라 관광기관 값이다.
     */
    static String sourceKindOf(String kind, JsonNode value) {
        if (!VisitFactsParser.ENRICHED.equals(kind) || !value.hasNonNull("officialText")) return kind;
        Integer official = OfficialHoursParser.admissionFee(value.get("officialText").asText());
        return official != null && official == value.path("amount").asInt(-1) ? "TOURISM" : kind;
    }

    /** 확인된 웹 휴무만 보강 배치 값보다 앞선다. 추정 웹 휴무는 짓기·검사에 쓰지 않고 화면 안내로만 남긴다. */
    static Set<DayOfWeek> mergedClosedDays(Set<DayOfWeek> batch, VisitFacts web) {
        if (web.confirmedClosedDays()) return web.closedDays();
        return batch == null ? Set.of() : batch;
    }

    private PlaceFact parse(String json) {
        try {
            JsonNode n = objectMapper.readTree(json);
            Set<DayOfWeek> closed = EnumSet.noneOf(DayOfWeek.class);
            if (n.has("c")) n.get("c").forEach(d -> {
                int i = KO_DAYS.indexOf(d.asText());
                if (i >= 0) closed.add(DayOfWeek.of(i + 1));
            });
            return new PlaceFact(n.hasNonNull("v") ? n.get("v").asInt() : null,
                    n.hasNonNull("p") ? n.get("p").asText() : null,
                    n.hasNonNull("r") ? n.get("r").asBoolean() : null, closed);
        } catch (Exception e) {
            return new PlaceFact(null, null, null, null);
        }
    }

    private static final List<String> KO_DAYS = List.of("월", "화", "수", "목", "금", "토", "일");
}
