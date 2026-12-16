package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep;
import com.shg.trip.shgtrip.domain.place.destination.KrwRates;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader;
import com.shg.trip.shgtrip.domain.planning.dto.CostBasis;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceData;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import com.shg.trip.shgtrip.global.util.GeoUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 저장된 일정(스텝·장소 엔티티)을 판정 입력으로 바꾼다. 저장 관문·편집 재판정·재채점이 같은 변환을 써야
 * 생성 직후와 편집 뒤의 판정이 갈리지 않는다.
 */
public final class SavedItineraryFacts {

    private SavedItineraryFacts() {}

    /** 같은 장소의 폐기된 행은 다시 선택하지 않는다. 내부 식당 등 PART 관계는 대표 시설과 별개다. */
    public static boolean available(Place place) {
        return place != null && Boolean.TRUE.equals(place.getActive()) && place.samePlaceRepresentativeId() == null;
    }

    public static List<StepData> steps(Itinerary itinerary) {
        return steps(itinerary, null, null, null, null, null, Map.of());
    }

    private static List<StepData> steps(Itinerary itinerary, ItineraryStep target, Place replacement,
                                        GeoUtils.TransportLeg incoming, ItineraryStep next,
                                        GeoUtils.TransportLeg outgoing, Map<ItineraryStep, ItineraryStep> times) {
        return itinerary.getSteps().stream()
                .sorted(Comparator.comparingInt(ItineraryStep::getDayNumber)
                        .thenComparingInt(ItineraryStep::getStepOrder))
                .map(s -> {
                    ItineraryStep timed = times.getOrDefault(s, s);
                    Place p = s == target ? replacement : s.getPlace();
                    GeoUtils.TransportLeg leg = s == target ? incoming : s == next ? outgoing : null;
                    PlaceData place = p == null ? null
                            : new PlaceData(p.getName(), p.getAddress(), p.getCategory(), p.getRegion(), p.getCountry(),
                                    null, null, p.getId(), p.getNameKo());
                    return leg == null
                            ? new StepData(s.getStepOrder(), s.getDayNumber(), timed.getStartTime(), timed.getEndTime(), place,
                                    List.of(), s.getTransportationMode(), s.getTransportationDuration(),
                                    s.getTransportationDistance(), s.getTransportationCost(), s.getNotes(),
                                    s.getEstimatedCost(), s == target || s == next ? null
                                            : TransportRoute.fromJson(s.getTransportationRoute()), costBasis(s.getCostBasis()))
                            : new StepData(s.getStepOrder(), s.getDayNumber(), timed.getStartTime(), timed.getEndTime(), place,
                                    List.of(), leg.mode(), leg.durationMin(), leg.distanceKm(), leg.cost(), s.getNotes(),
                                    s.getEstimatedCost());
                })
                .toList();
    }

    private static CostBasis costBasis(String stored) {
        if ("CONFIRMED".equals(stored)) return CostBasis.CONFIRMED;
        if ("ESTIMATED".equals(stored)) return CostBasis.ESTIMATED;
        return "UNKNOWN".equals(stored) ? CostBasis.UNKNOWN : null;
    }

    /**
     * 저장된 두 장소 사이 이동 추정. 편집과 저장 변환이 같은 식을 써야 같은 구간이 화면마다 다르게 보이지 않는다.
     *
     * @return 좌표가 없거나(0,0 포함) 하루 안에 오갈 거리가 아니면 null
     */
    public static GeoUtils.TransportLeg legBetween(Place from, Place to) {
        if (from == null || to == null) return null;
        if (from.getLatitude() == null || from.getLongitude() == null
                || to.getLatitude() == null || to.getLongitude() == null) return null;
        if (GeoUtils.isZeroCoord(from.getLatitude(), from.getLongitude())
                || GeoUtils.isZeroCoord(to.getLatitude(), to.getLongitude())) return null;
        boolean hubTransfer = PlaceCategoryConstants.isOverseasHub(from.getCountry(), from.getCategory())
                || PlaceCategoryConstants.isOverseasHub(to.getCountry(), to.getCategory());
        return GeoUtils.estimateLeg(
                new double[]{from.getLatitude().doubleValue(), from.getLongitude().doubleValue()},
                new double[]{to.getLatitude().doubleValue(), to.getLongitude().doubleValue()},
                "any", ScheduleTuning.maxLegKm(hubTransfer), hubTransfer);
    }

    public static GeoUtils.TransportLeg legBetween(Place from, Place to, String preference) {
        if (preference == null) return legBetween(from, to);
        if (from == null || to == null || from.getLatitude() == null || from.getLongitude() == null
                || to.getLatitude() == null || to.getLongitude() == null || GeoUtils.isZeroCoord(from.getLatitude(), from.getLongitude())
                || GeoUtils.isZeroCoord(to.getLatitude(), to.getLongitude())) return null;
        var leg = DayBuilder.legOf(candidate(from), candidate(to), preference, false);
        return leg == null ? null : new GeoUtils.TransportLeg(leg.mode(), leg.durationMin(), leg.distanceKm(), leg.cost());
    }

    /** 스텝 장소의 현재 DB 사실. 생성 때 후보도 같은 DB 값이라 스텝 판정은 생성 직후와 같다. */
    public static List<PlaceCandidate> candidates(Itinerary itinerary) {
        return candidates(itinerary, null);
    }

    private static List<PlaceCandidate> candidates(Itinerary itinerary, Place extra) {
        List<PlaceCandidate> out = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (ItineraryStep s : itinerary.getSteps()) {
            Place p = s.getPlace();
            if (p != null && seen.add(p.getId())) out.add(toCandidate(p, out.size() + 1));
        }
        if (extra != null && seen.add(extra.getId())) out.add(toCandidate(extra, out.size() + 1));
        return out;
    }

    /** 저장된 대안의 한 줄 설명. 교체로 스텝 장소가 바뀌어도 지금 스텝 장소를 기준으로 다시 만든다. */
    public static String alternativeNote(Place alternative, Place current) {
        if (alternative == null) return null;
        return AlternativeNotes.describe(toCandidate(alternative, 0), current == null ? null : toCandidate(current, 0));
    }

    /** 스텝 장소의 한 줄 설명. 숙소·교통 거점은 종류로 설명할 것이 없어 null이다. */
    public static String placeNote(Place place) {
        if (place == null) return null;
        String major = PlaceCategoryConstants.majorCategory(place.getCategory());
        if ("LODGING".equals(major) || "TRANSIT_HUB".equals(major)) return null;
        return AlternativeNotes.summary(toCandidate(place, 0));
    }

    static PlaceCandidate candidateOf(Place p) {
        return toCandidate(p, 0);
    }

    /** 저장된 장소를 생성기 후보로. 트랜잭션 밖에서 쓸 값만 옮긴다. */
    public static PlaceCandidate candidate(Place p) {
        return toCandidate(p, 0);
    }

    private static PlaceCandidate toCandidate(Place p, int index) {
        return new PlaceCandidate(index, p.getId(), p.getName(), p.getAddress(), p.getCategory(), p.getTags(),
                p.getRegion(), p.getCountry(), p.getLatitude(), p.getLongitude(), p.getDescription(),
                p.getRating(), 0, p.getPriceLevel(), p.getOpeningHours(), p.getRecommendedTimeSlots(),
                p.getRecommendedDurationMinutes(), false, KrwRates.admissionWon(p), null, p.getUserRatingCount(),
                p.getWikidataSitelinks(), p.getPlaceRole(), p.getCuisine(), false, null, p.getAttributes(),
                p.getNameKo(), p.getTravelerFame());
    }

    /** @param facts 스텝 장소의 사실. 저장 관문과 생성 중 판정이 같은 사실을 봐야 판정이 갈리지 않는다 */
    public static ItineraryRules.Verdict evaluate(Itinerary itinerary, ItineraryRules.Context ctx,
                                                  Map<Long, PlaceFactsReader.PlaceFact> facts) {
        return new ItineraryRules().evaluate(steps(itinerary), candidates(itinerary), ctx, facts);
    }

    /**
     * 스텝 하나의 장소를 바꾼 일정의 판정. 교체가 다시 재는 두 구간은 넘긴 값으로 둔다.
     *
     * @param incoming 바뀐 스텝으로 오는 구간. null이면 저장된 값
     * @param next     바뀐 스텝 다음의 같은 날 스텝. 없으면 null
     * @param outgoing {@code next}로 가는 구간. null이면 저장된 값
     */
    public static ItineraryRules.Verdict evaluateSwap(Itinerary itinerary, ItineraryStep target, Place replacement,
                                                      GeoUtils.TransportLeg incoming, ItineraryStep next,
                                                      GeoUtils.TransportLeg outgoing, ItineraryRules.Context ctx,
                                                      Map<Long, PlaceFactsReader.PlaceFact> facts) {
        return projectSwap(itinerary, target, replacement, incoming, next, outgoing, ctx, facts).verdict();
    }

    record ProjectedSwap(ItineraryRules.Verdict verdict, String start, String end, boolean overflow,
                         List<String> mealNotices) {}

    /** 편집 전과 같은 출발·체류·대기 조건으로 그날의 복사본만 다시 잰다. 저장 엔티티는 건드리지 않는다. */
    static ProjectedSwap projectSwap(Itinerary itinerary, ItineraryStep target, Place replacement,
                                     GeoUtils.TransportLeg incoming, ItineraryStep next, GeoUtils.TransportLeg outgoing,
                                     ItineraryRules.Context ctx, Map<Long, PlaceFactsReader.PlaceFact> facts) {
        Map<ItineraryStep, ItineraryStep> copies = new java.util.IdentityHashMap<>();
        Map<Long, String> starts = new HashMap<>();
        Map<Long, VisitFacts> visits = new HashMap<>();
        facts.forEach((id, fact) -> visits.put(id, fact.visit()));
        var day = itinerary.getSteps().stream().filter(s -> s.getDayNumber().equals(target.getDayNumber()))
                .sorted(Comparator.comparingInt(ItineraryStep::getStepOrder)).map(s -> {
                    var leg = s == target ? incoming : s == next ? outgoing : null;
                    var copy = ItineraryStep.builder().id(s.getId()).dayNumber(s.getDayNumber()).stepOrder(s.getStepOrder())
                            .startTime(s.getStartTime()).endTime(s.getEndTime()).place(s == target ? replacement : s.getPlace())
                            .transportationDuration(leg == null ? s.getTransportationDuration() : Integer.valueOf(leg.durationMin()))
                            .build();
                    copies.put(s, copy);
                    starts.put(s.getId(), s.getStartTime());
                    return copy;
                }).toList();
        var date = ctx.startDate() == null ? null : ctx.startDate().plusDays(target.getDayNumber() - 1L);
        var retimed = SavedDayEdits.retimeBeforeRoute(day, date, day.getFirst().getStartTime(),
                ctx.reservations(), visits, starts);
        var steps = steps(itinerary, target, replacement, incoming, next, outgoing, copies);
        var candidates = candidates(itinerary, replacement);
        var verdict = new ItineraryRules().evaluate(steps, candidates, ctx, facts);
        var timed = copies.get(target);
        return new ProjectedSwap(verdict, timed.getStartTime(), timed.getEndTime(),
                retimed == SavedDayEdits.Retimed.PAST_MIDNIGHT, QualityNotices.mealWindows(steps, candidates, ctx));
    }
}
