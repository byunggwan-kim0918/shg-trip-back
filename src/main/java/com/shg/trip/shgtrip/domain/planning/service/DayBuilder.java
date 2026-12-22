package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.VisitReservation;

import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.domain.place.entity.PlaceAttributes.SessionWindow;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.domain.planning.dto.TripConditions;
import com.shg.trip.shgtrip.domain.planning.dto.AlternativeData;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.SelectionOutput;
import com.shg.trip.shgtrip.domain.planning.dto.TripCities;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import com.shg.trip.shgtrip.domain.planning.service.DraftItineraryPlanner.MissCause;
import com.shg.trip.shgtrip.global.util.GeoUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.shg.trip.shgtrip.domain.planning.service.CandidateGeo.coordsOf;

/**
 * 하루를 시간표 한 번으로 짓는다. 장소마다 도착 시각을 실제 이동으로 계산하고, 그 시각에 갈 수 있는지
 * (영업·휴관일·입장 마감·해 지기 전 야외·숙소 도착 기한)를 그 자리에서 판단한다. 갈 수 없으면 그날 예비 장소로 바꾸고,
 * 바꿀 곳이 없으면 뺀다. 고르는 쪽과 확정하는 쪽이 다른 시간 모델을 쓰면 한쪽이 넣은 장소를 다른 쪽이 뺀다.
 */
@lombok.extern.slf4j.Slf4j
final class DayBuilder {

    static final int LUNCH_EARLIEST = 11 * 60;
    static final int DINNER_EARLIEST = ScheduleTuning.DINNER_START;
    static final int LUNCH_LATEST_START = ScheduleTuning.LUNCH_END;
    /** 점심이 이보다 더 늦어지면 점심이 아니라 저녁 앞의 한 끼가 되어 끼니가 겹친다. */
    static final int LUNCH_GRACE = 60;
    private static final int BREAKFAST_END = 11 * 60;
    private static final int MIN_BREAKFAST_TO_LUNCH = 120;
    static final int DINNER_LATEST_START = ScheduleTuning.DINNER_END;
    /** 일반 저녁 방문은 해 지기 직전부터 허용한다. 야경은 일몰 전으로 당기지 않는다. */
    static final int NIGHT_AFTER_SUNSET = -10;
    /** 해 진 뒤 이만큼 지나도록 야외에 있으면 어둠 속이다. */
    static final int OUTDOOR_AFTER_SUNSET = 15;
    /** 문 열기를 이만큼까지는 기다린다. 더 길면 다른 장소로 바꾼다. */
    static final int MAX_OPENING_WAIT = 40;
    /** 끼니·저녁 일정 앞 빈 시간이 이보다 길면 예비 장소를 넣는다. */
    static final int GAP_TO_FILL = 75;
    /** 입장 마감 직전이라도 이만큼은 볼 수 있어야 넣는다. */
    static final int MIN_VISIT = 40;
    static final int MEAL_MINUTES = ScheduleTuning.DINING_VISIT_MINUTES;
    static final int MIN_MEAL_MINUTES = 45;
    /** 출발일에 긴 방문과 식사를 함께 할 수 있는지 비교할 때 쓰는 짧은 관람안. */
    private static final int SHORT_VISIT_MINUTES = 90;
    static final int CAFE_MINUTES = 50;
    static final int NIGHT_MINUTES = 60;
    static final int LODGING_MINUTES = 30;
    static final int HUB_MINUTES = 30;
    /** 하루 끝까지 이만큼 넘게 남으면 예비 장소로 채운다. */
    static final int FILL_TAIL = 90;
    static final int SUNRISE_LEAD = 30;
    static final int SUNRISE_MINUTES = 60;
    /** 부모님·어린아이와 걷는 한 구간의 상한. 더 멀면 대중교통·택시다. */
    static final double SLOW_WALK_KM = 0.8;
    /** 같은 장소로 보는 거리. 이름이 서로를 담거나 앞 두 글자가 같을 때만 쓴다. */
    static final double SAME_SPOT_KM = 0.3;
    /** 이름과 상관없이 같은 곳으로 보는 거리(용두산공원과 부산타워, 이월드와 83타워). */
    static final double SAME_GROUNDS_KM = 0.12;
    /** 대중교통 여행에서 이 거리까지는 택시로 본다. 버스를 기다리면 걷는 것보다 늦는 거리다. */
    static final double TAXI_KM = 3.0;
    /** 시내버스 속도로 보는 거리. 그보다 먼 구간은 급행·간선 속도로 본다. */
    static final double BUS_CITY_KM = 10.0;
    /** 이 시각 뒤에 여는 볼거리는 저녁 일정이다. 낮 볼거리를 먼저 돌고 간다. */
    static final int LATE_OPENING = 16 * 60;
    /** 영업시간을 모르는 박물관·궁의 관람 시간. 겨울(11~2월)은 한 시간 일찍 닫고, 입장은 닫기 한 시간 전까지다. */
    static final int OPENS = 9 * 60;
    static final int CLOSES = 18 * 60;
    static final int WINTER_CLOSES = 17 * 60;
    static final int LAST_ENTRY = 60;
    /** 여유로운 여행에서 한 곳에 머무는 상한. */
    static final int MAX_STAY = 180;

    static final String DEPARTURE_TOO_SOON = "출발 허브까지 시간 부족";
    static final String CLOSED_DAY = "휴무일";
    static final String HOLIDAY_CLOSED = "명절 휴관";
    static final String BREAKFAST_HOURS_UNKNOWN = "아침 식사 영업시간 미확인";
    static final String BREAKFAST_WINDOW_MISSED = "오전에 온전한 식사 시간을 확보할 수 없음";
    static final String OUTSIDE_HOURS = "영업시간 밖";
    static final String LONG_OPENING_WAIT = "개점까지 오래 기다림";
    static final String LUNCH_PASSED = "점심 시간 지남";
    static final String SUNRISE_PASSED = "일출 시각 지남";
    static final String PAST_DAY_END = "하루 끝 시각 초과";
    static final String LATE_FOR_LODGING = "숙소 도착 늦음";
    /**
     * 덜 장소가 요청 장소뿐이면 숙소 도착을 이만큼까지 늦춰 요청 장소를 지킨다. 도시를 옮기는 날 숙소 기한(23:00)과 같은 폭이다.
     * 더 늦으면 요청 장소를 빼고 넣지 못한 까닭을 남긴다.
     */
    static final int LATE_LODGING_TOLERANCE_MINUTES = 60;
    static final String YIELDED = "요청 장소에 자리 양보";
    static final String AFTER_DARK = "해 진 뒤 야외";
    static final String NO_ROUTE = "갈 수 없는 구간";
    static final String NO_TRANSIT = "그 시각 대중교통 없음";
    static final String NO_COORDS = "위치 모름";

    private static final Map<String, Integer> SLOT_ORDER = Map.of(
            "morning", 0, "lunch", 1, "afternoon", 2, "dinner", 3, "evening", 4, "sunset", 4);

    private DayBuilder() {
    }

    /**
     * 그날 들를 곳.
     *
     * @param kind    초안의 종류(sight·meal·cafe·night…)
     * @param protect 요청한 장소. 시간이 모자라면 요청하지 않은 장소를 먼저 뺀다
     * @param plain   요청 음식을 내는 식당(place·alternatives)이 모두 그 칸에 맞지 않을 때 끼니를 지킬 일반 식당. 없으면 null
     */
    record Stop(PlaceCandidate place, String kind, String slot, List<PlaceCandidate> alternatives, boolean protect,
                PlaceCandidate plain, Integer durationLimit, VisitReservation reservation, Integer requestedMinutes,
                TripConditions.VisitScope window, Integer preferredMinutes, List<SessionWindow> sessions) {

        Stop {
            sessions = List.copyOf(sessions);
        }

        Stop(PlaceCandidate place, String kind, String slot, List<PlaceCandidate> alternatives, boolean protect,
             PlaceCandidate plain, Integer durationLimit, VisitReservation reservation, Integer requestedMinutes,
             TripConditions.VisitScope window, Integer preferredMinutes) {
            this(place, kind, slot, alternatives, protect, plain, durationLimit, reservation, requestedMinutes,
                    window, preferredMinutes, List.of());
        }

        Stop(PlaceCandidate place, String kind, String slot, List<PlaceCandidate> alternatives, boolean protect,
             PlaceCandidate plain, Integer durationLimit, VisitReservation reservation, Integer requestedMinutes,
             TripConditions.VisitScope window) {
            this(place, kind, slot, alternatives, protect, plain, durationLimit, reservation, requestedMinutes, window, null);
        }

        Stop(PlaceCandidate place, String kind, String slot, List<PlaceCandidate> alternatives, boolean protect,
             PlaceCandidate plain, Integer durationLimit, VisitReservation reservation, Integer requestedMinutes) {
            this(place, kind, slot, alternatives, protect, plain, durationLimit, reservation, requestedMinutes, null);
        }

        boolean requiredOn(int day) {
            return protect && !meal() && window != null && window.requiresDay(day);
        }

        Stop withSlot(String newSlot) {
            return new Stop(place, kind, newSlot, alternatives, protect, plain, durationLimit, reservation,
                    requestedMinutes, window, preferredMinutes, sessions);
        }

        Stop(PlaceCandidate place, String kind, String slot, List<PlaceCandidate> alternatives, boolean protect,
             PlaceCandidate plain, Integer durationLimit, VisitReservation reservation) {
            this(place, kind, slot, alternatives, protect, plain, durationLimit, reservation, null);
        }

        boolean hotelBreak() {
            return "checkIn".equals(kind) && reservation == null && requestedMinutes != null;
        }

        Stop forStay(int minutes) {
            return new Stop(place, kind, slot, alternatives, true, plain, durationLimit, reservation, minutes, window, preferredMinutes, sessions);
        }

        boolean parkDay() {
            return requestedMinutes != null && requestedMinutes >= ScheduleTuning.FULL_PARK_MINUTES
                    && CandidateTraits.isThemePark(place);
        }

        Stop(PlaceCandidate place, String kind, String slot, List<PlaceCandidate> alternatives, boolean protect,
             PlaceCandidate plain, Integer durationLimit) {
            this(place, kind, slot, alternatives, protect, plain, durationLimit, null);
        }

        Stop(PlaceCandidate place, String kind, String slot, List<PlaceCandidate> alternatives, boolean protect,
             PlaceCandidate plain) {
            this(place, kind, slot, alternatives, protect, plain, null);
        }

        Stop(PlaceCandidate place, String kind, String slot, List<PlaceCandidate> alternatives) {
            this(place, kind, slot, alternatives, false, null);
        }

        Stop(PlaceCandidate place, String kind, String slot, List<PlaceCandidate> alternatives, boolean protect) {
            this(place, kind, slot, alternatives, protect, null);
        }

        boolean meal() {
            return "meal".equals(kind);
        }

        boolean fullVisit() {
            return requestedMinutes != null || CandidateTraits.isLongHike(place) || CandidateTraits.isThemePark(place);
        }

        boolean evening() {
            return "evening".equals(slot) || "sunset".equals(slot) || "night".equals(kind);
        }

        boolean sunrise() {
            return "sunrise".equals(kind);
        }
    }

    /**
     * @param startMin   첫 장소로 출발하는 시각(분)
     * @param endMin     마지막 활동이 끝나야 하는 시각. 출발일은 출발 허브로 떠나야 하는 시각이다
     * @param lodgingBy  숙소에 들어가야 하는 시각. 숙소가 없는 날은 무시한다
     * @param startAt    출발 위치(전날 숙소·도착 허브). 스텝으로 넣지 않는다
     * @param arrivalHub 도착 허브. 있으면 첫 스텝으로 넣는다
     * @param endAt      그날 밤 숙소 또는 출발 허브. 마지막 스텝으로 넣는다
     * @param hardEnd    endMin을 끼니도 넘을 수 없는 날(출발일)
     * @param firstLeg   새 도시 쪽으로 넘어가는 구간을 정해 둔 경우(아침 도시 간 이동). null이면 거리로 계산한다
     * @param slowWalk   걷기 힘든 동행. 걷는 구간을 짧게 잡는다
     * @param earlier    앞선 날에 넣은 장소. 같은 곳을 다시 넣지 않는다
     * @param maxSights  빈 시간을 채워 넣을 수 있는 하루 관광 수 상한. 페이스가 정한다
     * @param stayFactor 체류 시간 배수. 여유롭게는 한 곳에 오래, 빡빡하게는 짧게 머문다
     * @param lastLeg    숙소까지의 이동을 정해 둔 경우(저녁에 하는 도시 간 이동). null이면 거리로 계산한다
     * @param country    여행 나라. 명절 휴관과 입국 시간을 정한다
     * @param hubDeadline 출발 허브에 닿아야 하는 시각. endIsHub인 날만 쓴다
     * @param routes     경로 엔진에 물어 본 구간({@link #hopKey}). 있으면 거리 추정과 정해 둔 도시 간 구간보다 먼저 쓴다
     */
    record Frame(int dayNumber, LocalDate date, int startMin, int endMin, int lodgingBy, Integer sunset, Integer sunrise,
                 PlaceCandidate startAt, PlaceCandidate arrivalHub, PlaceCandidate endAt, boolean endIsHub,
                 boolean hardEnd, TransportLeg firstLeg, boolean slowWalk, String transportPref,
                 List<Stop> spares, List<PlaceCandidate> earlier, int maxSights, double stayFactor,
                 TransportLeg lastLeg, String country, int hubDeadline, DraftItineraryPlanner.Layout layout,
                 Map<String, TransportLeg> routes, Map<String, DeadlineLeg> deadlineRoutes, VisitReservation checkIn) {

        Frame(int dayNumber, LocalDate date, int startMin, int endMin, int lodgingBy, Integer sunset, Integer sunrise,
              PlaceCandidate startAt, PlaceCandidate arrivalHub, PlaceCandidate endAt, boolean endIsHub,
              boolean hardEnd, TransportLeg firstLeg, boolean slowWalk, String transportPref, List<Stop> spares,
              List<PlaceCandidate> earlier, int maxSights, double stayFactor, TransportLeg lastLeg, String country,
              int hubDeadline, DraftItineraryPlanner.Layout layout, Map<String, TransportLeg> routes,
              Map<String, DeadlineLeg> deadlineRoutes) {
            this(dayNumber, date, startMin, endMin, lodgingBy, sunset, sunrise, startAt, arrivalHub, endAt, endIsHub,
                    hardEnd, firstLeg, slowWalk, transportPref, spares, earlier, maxSights, stayFactor, lastLeg,
                    country, hubDeadline, layout, routes, deadlineRoutes, null);
        }

        Frame {
            layout = layout == null ? DraftItineraryPlanner.Layout.NONE : layout;
            routes = routes == null ? Map.of() : Map.copyOf(routes);
            deadlineRoutes = deadlineRoutes == null ? Map.of() : Map.copyOf(deadlineRoutes);
        }

        Frame(int dayNumber, LocalDate date, int startMin, int endMin, int lodgingBy, Integer sunset, Integer sunrise,
              PlaceCandidate startAt, PlaceCandidate arrivalHub, PlaceCandidate endAt, boolean endIsHub,
              boolean hardEnd, TransportLeg firstLeg, boolean slowWalk, String transportPref,
              List<Stop> spares, List<PlaceCandidate> earlier, int maxSights, double stayFactor,
              TransportLeg lastLeg, String country, int hubDeadline, DraftItineraryPlanner.Layout layout) {
            this(dayNumber, date, startMin, endMin, lodgingBy, sunset, sunrise, startAt, arrivalHub, endAt, endIsHub,
                    hardEnd, firstLeg, slowWalk, transportPref, spares, earlier, maxSights, stayFactor, lastLeg,
                    country, hubDeadline, layout, Map.of(), Map.of());
        }

        Frame(int dayNumber, LocalDate date, int startMin, int endMin, int lodgingBy, Integer sunset, Integer sunrise,
              PlaceCandidate startAt, PlaceCandidate arrivalHub, PlaceCandidate endAt, boolean endIsHub,
              boolean hardEnd, TransportLeg firstLeg, boolean slowWalk, String transportPref,
              List<Stop> spares, List<PlaceCandidate> earlier, int maxSights, double stayFactor,
              TransportLeg lastLeg, String country, int hubDeadline) {
            this(dayNumber, date, startMin, endMin, lodgingBy, sunset, sunrise, startAt, arrivalHub, endAt, endIsHub,
                    hardEnd, firstLeg, slowWalk, transportPref, spares, earlier, maxSights, stayFactor, lastLeg,
                    country, hubDeadline, DraftItineraryPlanner.Layout.NONE);
        }

        Frame withLodging(PlaceCandidate newStartAt, PlaceCandidate newEndAt) {
            return new Frame(dayNumber, date, startMin, endMin, lodgingBy, sunset, sunrise, newStartAt, arrivalHub,
                    newEndAt, endIsHub, hardEnd, firstLeg, slowWalk, transportPref, spares, earlier, maxSights,
                    stayFactor, lastLeg, country, hubDeadline, layout, routes, deadlineRoutes, checkIn);
        }

        Frame withSpares(List<Stop> newSpares, List<PlaceCandidate> newEarlier) {
            return new Frame(dayNumber, date, startMin, endMin, lodgingBy, sunset, sunrise, startAt, arrivalHub,
                    endAt, endIsHub, hardEnd, firstLeg, slowWalk, transportPref, newSpares, newEarlier, maxSights,
                    stayFactor, lastLeg, country, hubDeadline, layout, routes, deadlineRoutes, checkIn);
        }

        Frame withRoutes(Map<String, TransportLeg> newRoutes) {
            return withRoutes(newRoutes, deadlineRoutes);
        }

        Frame withRoutes(Map<String, TransportLeg> newRoutes, Map<String, DeadlineLeg> deadlines) {
            return new Frame(dayNumber, date, startMin, endMin, lodgingBy, sunset, sunrise, startAt, arrivalHub,
                    endAt, endIsHub, hardEnd, firstLeg, slowWalk, transportPref, spares, earlier, maxSights,
                    stayFactor, lastLeg, country, hubDeadline, layout, newRoutes, deadlines, checkIn);
        }

        Frame withStart(int newStart) {
            return new Frame(dayNumber, date, newStart, endMin, lodgingBy, sunset, sunrise, startAt, arrivalHub,
                    endAt, endIsHub, hardEnd, firstLeg, slowWalk, transportPref, spares, earlier, maxSights,
                    stayFactor, lastLeg, country, hubDeadline, layout, routes, deadlineRoutes, checkIn);
        }

        Frame withTransportPreference(String preference) {
            return new Frame(dayNumber, date, startMin, endMin, lodgingBy, sunset, sunrise, startAt, arrivalHub,
                    endAt, endIsHub, hardEnd, firstLeg, slowWalk, preference, spares, earlier, maxSights,
                    stayFactor, lastLeg, country, hubDeadline, layout, Map.of(), Map.of(), checkIn);
        }

        Frame withCheckIn(VisitReservation booking) {
            return new Frame(dayNumber, date, startMin, endMin, lodgingBy, sunset, sunrise, startAt, arrivalHub,
                    endAt, endIsHub, hardEnd, firstLeg, slowWalk, transportPref, spares, earlier, maxSights,
                    stayFactor, lastLeg, country, hubDeadline, layout, routes, deadlineRoutes, booking);
        }

        DeadlineLeg deadlineLeg(PlaceCandidate from, PlaceCandidate to) {
            String key = hopKey(from, to);
            return key == null || !endIsHub ? null : deadlineRoutes.get(key);
        }

        /** 경로 엔진에 물어 본 구간. 묻지 않았으면 null이다. */
        TransportLeg routed(PlaceCandidate from, PlaceCandidate to) {
            if (routes.isEmpty()) return null;
            String key = hopKey(from, to);
            return key == null ? null : routes.get(key);
        }

        /**
         * 이 시각에 떠나면 고른 수단으로 갈 수 없는 구간. 갈 수 없다는 답은 물어 본 시각 둘레에만 맞아, 그보다 벗어나 떠나면
         * 추정으로 짓고 그 시각으로 다시 묻는다.
         */
        boolean unreachableAt(TransportLeg leg, int departMin) {
            if (leg == null || !leg.unreachable() || leg.route().departAt() == null) return false;
            java.time.OffsetDateTime at = java.time.OffsetDateTime.parse(leg.route().departAt());
            long asked = java.time.temporal.ChronoUnit.DAYS.between(date, at.toLocalDate()) * 1440
                    + at.getHour() * 60L + at.getMinute();
            return Math.abs(asked - departMin) <= UNREACHABLE_WINDOW_MINUTES;
        }

        /** 구간을 떠나는 곳이 든 지역의 이동 방법. 같은 날에도 렌터카 지역과 대중교통 지역이 섞인다. */
        String modeFrom(PlaceCandidate origin) {
            return origin == null ? transportPref : layout.modeAt(coordsOf(origin), transportPref);
        }

        /**
         * 두 곳 사이 구간. 말한 지역 둘 사이를 차 없이 오가면 도시 간 이동으로 잰다. 시내 버스 속도로 재면 당일치기
         * (삿포로에서 오타루)가 실제의 두 배 가까이 걸린다.
         */
        TransportLeg leg(PlaceCandidate from, PlaceCandidate to) {
            TransportLeg routed = routed(from, to);
            if (routed != null) return routed;
            return layoutLeg(layout, from, to, modeFrom(from), slowWalk);
        }

        /**
         * 그날 일정이 끝나는 시각. 출발 허브로 끝나는 날의 endMin은 숙소에서 허브로 떠날 시각이라, 검사처럼 허브에 닿는
         * 시각을 그날 끝으로 봐야 끼니를 기대하는 날이 맞는다.
         */
        int dayEnd() {
            return endIsHub ? hubDeadline : endMin;
        }

        /** 도착 허브에서 빠져나오는 시간. 국제선은 입국 심사와 짐 찾기가 더 걸린다. */
        int arrivalHubMinutes() {
            return TripHubs.arrivalMinutes(arrivalHub, country);
        }
    }

    /**
     * @param placed 그날 넣은 장소(숙소·허브 제외). stops는 같은 순서의 정류지다
     * @param hops   일정에 들어간 이동. 경로 엔진에는 이 구간만 묻는다
     */
    record Built(List<StepData> steps, List<Drop> drops, List<PlaceCandidate> placed, List<Stop> stops,
                 List<Hop> hops) {

        Built(List<StepData> steps, List<Drop> drops, List<PlaceCandidate> placed, List<Stop> stops) {
            this(steps, drops, placed, stops, List.of());
        }

        List<String> dropped() {
            return drops.stream().map(Drop::toString).toList();
        }

        /** 넣지 못한 요청 장소(끼니 제외)와 이유. 같은 장소가 여러 번 빠졌으면 마지막 이유다. */
        List<Drop> missed() {
            Set<Long> kept = new HashSet<>();
            placed.forEach(p -> kept.add(p.placeId()));
            Map<Long, Drop> out = new java.util.LinkedHashMap<>();
            for (Drop d : drops) {
                Long id = d.stop().place().placeId();
                if (d.stop().protect() && !d.stop().meal() && id != null && !kept.contains(id)) out.put(id, d);
            }
            return List.copyOf(out.values());
        }
    }

    /**
     * 일정에 들어간 이동 한 번.
     *
     * @param departMin 앞 장소를 떠나는 시각(분)
     * @param leg       이 일정을 지을 때 쓴 구간
     * @param step      이 구간으로 도착하는 스텝의 순번(그날 steps 안)
     */
    record Hop(PlaceCandidate from, PlaceCandidate to, int departMin, TransportLeg leg, int step) {}

    /** 구간 열쇠. 숙소·허브는 id가 없을 수 있어 좌표로 잇는다. 좌표가 없으면 null이다. */
    static String hopKey(PlaceCandidate from, PlaceCandidate to) {
        double[] a = from == null ? null : coordsOf(from);
        double[] b = to == null ? null : coordsOf(to);
        if (a == null || b == null) return null;
        // 같은 좌표의 시설과 내부 식당도 경로 응답에 기록하는 출발·도착 장소 ID는 다르다.
        return String.format(java.util.Locale.ROOT, "%s@%.5f,%.5f>%s@%.5f,%.5f",
                from.placeId(), a[0], a[1], to.placeId(), b[0], b[1]);
    }

    /** 그날 넣지 못한 곳과 이유. */
    record Drop(Stop stop, String reason) {
        @Override
        public String toString() {
            return stop.place().name() + "(" + reason + ")";
        }

        MissCause cause() {
            return switch (reason) {
                case DEPARTURE_TOO_SOON -> MissCause.DEPARTURE;
                case CLOSED_DAY, HOLIDAY_CLOSED -> MissCause.CLOSED;
                case OUTSIDE_HOURS, LONG_OPENING_WAIT, LUNCH_PASSED, SUNRISE_PASSED, BREAKFAST_WINDOW_MISSED -> MissCause.HOURS;
                case PAST_DAY_END, LATE_FOR_LODGING, YIELDED -> MissCause.TIME;
                case NO_TRANSIT -> MissCause.TRANSIT;
                case AFTER_DARK -> MissCause.DAYLIGHT;
                case NO_ROUTE, NO_COORDS -> MissCause.ROUTE;
                default -> MissCause.OTHER;
            };
        }
    }

    /** 요청 장소를 살리려고 다른 장소를 빼며 다시 짓는 횟수 상한. */
    private static final int MAX_REBUILDS = 8;
    /** 편이 없는 마지막 구간을 풀려고 덜어 내는 장소 수 상한. */
    static final int MAX_UNREACHABLE_DROPS = 3;
    /** 갈 수 없다는 답을 그대로 보는 출발 시각 폭(분). 장소 하나를 덜면 출발이 이보다 크게 당겨진다. */
    static final int UNREACHABLE_WINDOW_MINUTES = 30;

    /**
     * 도는 순서와 덜 좋은 배치를 빼는 기준을 바꿔 하루를 여러 번 짓고, 요청 장소를 가장 덜 잃고 숙소에 늦지 않는 안 가운데
     * {@link DayScore} 감점이 가장 작은 안을 고른다.
     */
    static Built build(Frame f, List<Stop> stops) {
        List<Stop> meals = lunchAsDinner(f, stops);
        List<List<Stop>> orders = new ArrayList<>();
        orders.add(ordered(meals, f.startAt() != null ? f.startAt() : f.arrivalHub()));
        orders.add(bySlot(meals));
        if (f.endAt() != null) orders.add(ordered(meals, f.endAt()));
        orders.add(protectedFirst(meals));
        // 고정 입장 전의 긴 공백을 피할 수 있으면 자유 방문을 뒤로 둔 안도 같은 기준으로 채점한다.
        if (meals.stream().anyMatch(DayBuilder::fixedEntry)) {
            orders.add(meals.stream().sorted(Comparator.comparingInt(stop -> fixedEntry(stop)
                    ? stop.window().earliest() : stop.meal() || stop.reservation() != null || stop.sunrise()
                    ? preferredStart(stop) : Integer.MAX_VALUE)).toList());
        }
        if (meals.stream().anyMatch(stop -> stop.reservation() != null)) {
            orders.add(meals.stream().sorted(Comparator.comparingInt(DayBuilder::preferredStart)).toList());
            // 긴 오전 관광이 예약 전 점심과 함께 들어가지 않으면 예약 뒤에 관광하는 안도 비교한다.
            orders.add(meals.stream().sorted(Comparator.comparingInt(stop -> stop.reservation() != null
                    || stop.meal() || stop.sunrise() ? preferredStart(stop)
                    : Math.max(15 * 60, preferredStart(stop)))).toList());
        }
        List<Stop> lateLast = lateOpenersLast(f, bySlot(meals));
        if (lateLast != null) {
            orders.add(lateLast);
            // 늦게 여는 주간 방문은 점심·오후 관광 뒤, 저녁 식사와 야경 전에도 배치할 수 있다.
            List<Stop> beforeDinner = lateLast.stream().sorted(Comparator.comparing(s -> slotRank(s) >= 3)).toList();
            if (!beforeDinner.equals(lateLast)) orders.add(beforeDinner);
        }
        Variant best = bestOf(f, meals, orders, null);
        if (f.lastLeg() != null && f.endAt() != null && !f.endIsHub() && !best.built().steps().isEmpty()) {
            best = cafeBeforeTransfer(f, meals, best);
        }
        // 여는 시각·출발 기한 때문에 요청 장소 순서가 어긋나면(열 시각을 기다리는 시장 뒤의 먼 해변) 요청 장소끼리 순서를 다 견준다.
        if (best.lostProtected() > 0) best = bestOf(f, meals, protectedOrders(meals), best);
        if (f.endIsHub() && !hasLunch(best.built()) && meals.stream().anyMatch(DayBuilder::isLunch)) {
            List<Stop> lunchFirst = meals.stream().sorted(Comparator.comparing(s -> !isLunch(s))).toList();
            List<List<Stop>> withLunch = new ArrayList<>();
            withLunch.add(lunchFirst);
            // 출발일의 긴 방문은 점심 뒤로 두고, 이동이 짧은 다른 필수 방문을 오전에 할 수 있다.
            meals.stream().filter(s -> s.protect() && !s.meal() && !s.evening() && s.reservation() == null)
                    .limit(MAX_PERMUTED_PROTECTED).forEach(first -> {
                        List<Stop> order = new ArrayList<>(lunchFirst);
                        order.remove(first);
                        order.addFirst(first);
                        withLunch.add(order);
                    });
            Variant atRestaurant = bestOf(f, meals, withLunch, null, true);
            if (atRestaurant != null) {
                return atRestaurant.built();
            }
            List<Stop> compact = bySlot(meals).stream().map(s -> shorterVisit(f, s)).toList();
            if (!compact.equals(bySlot(meals))) {
                Variant retry = bestOf(f, compact, List.of(compact, protectedFirst(compact)), null, true);
                if (retry != null) return retry.built();
            }
        }
        return best.built();
    }

    /** 도시를 옮기는 저녁, 모델이 저녁 뒤에 둔 자유 카페 방문을 점심과 저녁 사이에도 비교한다. */
    private static Variant cafeBeforeTransfer(Frame frame, List<Stop> planned, Variant original) {
        List<Stop> order = bySlot(planned);
        Stop cafe = order.stream().filter(s -> "cafe".equals(s.kind()) && "evening".equals(s.slot())
                && !s.protect() && !s.place().userSelected() && s.reservation() == null).findFirst().orElse(null);
        if (cafe == null) return original;
        int lunch = -1;
        int dinner = -1;
        for (int i = 0; i < order.size(); i++) {
            if (isLunch(order.get(i))) lunch = i;
            if (order.get(i).meal() && "dinner".equals(order.get(i).slot())) dinner = i;
        }
        if (lunch < 0 || dinner <= lunch || order.indexOf(cafe) < dinner) return original;
        Stop afternoon = new Stop(cafe.place(), cafe.kind(), "afternoon", cafe.alternatives(), false,
                cafe.plain(), cafe.durationLimit());
        Variant best = original;
        for (int i = lunch + 1; i <= dinner; i++) {
            List<Stop> rearranged = new ArrayList<>(order);
            rearranged.remove(cafe);
            rearranged.add(i, afternoon);
            Variant trial = bestOf(frame, planned, List.of(rearranged), null);
            if (trial.betterThan(best, false) && trial.built().placed().containsAll(original.built().placed())
                    && !missesAnchor(frame, trial.built()) && trial.built().steps().getLast().startTime()
                    .compareTo(best.built().steps().getLast().startTime()) < 0) best = trial;
        }
        return best;
    }

    // 출발 시각이 없는 날의 기본 종료 시각은 확정된 방문을 마칠 만큼만 늦춘다.
    static int defaultDayEnd(List<Stop> stops, int day, double stayFactor, int fallback) {
        int end = fallback;
        for (Stop stop : stops) {
            var window = stop.window();
            if (!stop.protect() || window == null || window.invalidTime() || !window.permitsDay(day)) continue;
            if (window.earliestEnd() != null) end = Math.max(end, window.earliestEnd());
            Integer start = window.choicesOn(day).stream().max(Integer::compareTo).orElse(window.earliest());
            if (start == null) continue;
            int duration = visitMinutes(stop, start, minutesOf(stop, stayFactor));
            if (duration > 0 && window.includes(day, start, start + duration)) {
                end = Math.max(end, start + duration);
            }
        }
        return Math.min(end, 24 * 60 - 1);
    }

    private static boolean fixedEntry(Stop stop) {
        var window = stop.window();
        return window != null && window.earliest() != null && window.earliest().equals(window.latest());
    }

    private static int preferredStart(Stop stop) {
        if (stop.reservation() != null) return minuteOf(stop.reservation().earliestStart());
        return switch (slotRank(stop)) {
            case -1 -> 0;
            case 0 -> 10 * 60;
            case 1 -> 12 * 60;
            case 3 -> 18 * 60;
            case 4 -> 20 * 60;
            default -> 14 * 60;
        };
    }

    private static int minuteOf(java.time.LocalTime time) {
        return time.getHour() * 60 + time.getMinute();
    }

    static boolean isLunch(Stop stop) {
        return stop.meal() && "lunch".equals(stop.slot());
    }

    static boolean hasLunch(Built built) {
        return built.stops().stream().anyMatch(DayBuilder::isLunch);
    }

    static boolean recoveryImproves(Frame frame, List<Stop> intended, Built before, Built after) {
        if (missesAnchor(frame, after) || after.steps().stream().anyMatch(DayBuilder::unreachableStep)) return false;
        if (!after.placed().containsAll(before.stops().stream().filter(s -> s.protect() || s.place().userSelected())
                .map(Stop::place).toList())) return false;
        Set<String> meals = mealSlots(after);
        if (!meals.containsAll(mealSlots(before))) return false;
        long beforeRequired = before.stops().stream().filter(Stop::protect).count();
        long afterRequired = after.stops().stream().filter(Stop::protect).count();
        if (afterRequired > beforeRequired || meals.size() > mealSlots(before).size()) return true;
        if (missesAnchor(frame, before) || before.steps().stream().anyMatch(DayBuilder::unreachableStep)) return true;
        return DayScore.penalty(frame, intended, after) + 1 < DayScore.penalty(frame, intended, before);
    }

    /** 일몰을 놓치는 순서일 때만 바로 앞 저녁과 한 번 바꿔 본다. 고정 식사나 예약은 옮기지 않는다. */
    static Built beforeDinnerAtSunset(Frame frame, List<Stop> intended, Built before) {
        if (before.stops().stream().noneMatch(s -> "sunset".equals(s.slot()))
                || frame.endIsHub() || frame.checkIn() != null || frame.lastLeg() != null
                || before.stops().stream().anyMatch(s -> s.reservation() != null || s.hotelBreak())
                || needsRecovery(frame, intended, before)) return before;
        for (int i = 1; i < before.stops().size(); i++) {
            Stop view = before.stops().get(i);
            Stop dinner = before.stops().get(i - 1);
            if (!"sunset".equals(view.slot()) || !dinner.meal() || !"dinner".equals(dinner.slot())
                    || dinner.protect() || dinner.place().userSelected() || dinner.place().intentProtected()) continue;
            var point = CandidateGeo.coordsOf(view.place());
            if (point == null || frame.country() == null) continue;
            Integer sunset = SolarClock.sunset(frame.date(), point[0], point[1], frame.country());
            var old = visitStep(before, view);
            if (sunset == null || old == null || ScheduleTimes.toMinutesOrZero(old.startTime()) <= sunset) continue;
            var trial = new ArrayList<>(before.stops());
            java.util.Collections.swap(trial, i - 1, i);
            var after = build(frame.withSpares(List.of(), frame.earlier()), trial, true);
            if (!after.stops().equals(trial) || needsRecovery(frame, intended, after)
                    || after.steps().stream().anyMatch(DayBuilder::unreachableStep)) return before;
            var timed = visitStep(after, view);
            var meal = visitStep(after, dinner);
            if (timed == null || meal == null || ScheduleTimes.toMinutesOrZero(timed.startTime()) > sunset
                    || ScheduleTimes.toMinutesOrZero(timed.endTime()) < sunset
                    || ScheduleTimes.toMinutesOrZero(meal.startTime()) > DINNER_LATEST_START) return before;
            return after;
        }
        return before;
    }

    private static StepData visitStep(Built built, Stop stop) {
        return built.steps().stream().filter(s -> s.place() != null
                && Objects.equals(s.place().placeId(), stop.place().placeId())).findFirst().orElse(null);
    }

    /** 시작 시각이 고정된 다음 방문 전, 이동을 빼고도 오래 기다리는 구간만 찾는다. */
    private static int longWaitStartsAt(Built day) {
        List<StepData> steps = day.steps();
        for (int i = 1; i < steps.size(); i++) {
            var next = steps.get(i);
            int end = ScheduleTimes.toMinutesOrZero(steps.get(i - 1).endTime());
            if (next.transportationDuration() != null && ScheduleTimes.toMinutesOrZero(next.startTime())
                    - end - next.transportationDuration() >= TripConditionChecks.LONG_GAP) return end;
        }
        return -1;
    }

    /** 짧게 잡힌 핵심 관람은 저녁 전 휴식과 이후 일정을 지킬 수 있을 때만 본래 체류시간으로 돌린다. */
    static Built restoreCoreStay(Frame frame, List<Stop> intended, Built before) {
        if (frame.stayFactor() >= 1 || frame.endIsHub() || frame.checkIn() != null
                || frame.firstLeg() != null || frame.lastLeg() != null
                || intended.stream().anyMatch(s -> s.reservation() != null)
                || needsRecovery(frame, intended, before)) return before;
        boolean hotelRest = frame.endAt() != null && before.stops().stream().anyMatch(Stop::hotelBreak);
        int beforeWait = hotelRest ? Integer.MAX_VALUE : longWaitStartsAt(before);
        if (beforeWait < 0) return before;
        var trial = new ArrayList<>(before.stops());
        boolean changed = false;
        for (int i = 0; i < trial.size(); i++) {
            Stop stop = trial.get(i);
            if (stop.hotelBreak()) break;
            if (stop.fullVisit() || stop.durationLimit() != null || stop.sunrise() || stop.evening() || stop.meal()) continue;
            var place = stop.place();
            var role = CandidatePolicy.roleOf(place);
            if (!role.isVisit() || !(stop.protect() || place.intentProtected() || place.userSelected()
                    || role == CandidatePolicy.Role.ACTIVITY || isMuseum(place)
                    || Objects.toString(place.category(), "").toLowerCase(java.util.Locale.ROOT).contains("aquarium"))) continue;
            if (!hotelRest) {
                var visit = visitStep(before, stop);
                if (visit == null || ScheduleTimes.toMinutesOrZero(visit.endTime()) > beforeWait) continue;
            }
            int normal = minutesOf(stop, 1);
            if (normal <= minutesOf(stop, frame.stayFactor())) continue;
            trial.set(i, new Stop(place, stop.kind(), stop.slot(), stop.alternatives(), stop.protect(),
                    stop.plain(), null, null, normal, stop.window(), stop.preferredMinutes(), stop.sessions()));
            changed = true;
        }
        if (!changed) return before;
        var after = build(frame, trial, true);
        if (!after.placed().equals(before.placed()) || after.steps().size() != before.steps().size()
                || after.steps().stream().anyMatch(DayBuilder::unreachableStep)
                || needsRecovery(frame, trial, after)) return before;
        for (int i = 0; i < before.steps().size(); i++) {
            var prev = before.steps().get(i);
            var next = after.steps().get(i);
            if (!Objects.equals(prev.place().placeId(), next.place().placeId())) return before;
            if (hotelRest && Objects.equals(prev.place().placeId(), frame.endAt().placeId())) {
                // 숙소 복귀 시각부터 저녁 외출까지에는 명시한 휴식 외에 식당을 기다리는 시간도 있다.
                // fitInDay가 휴식 하한을 지킨다. 외출을 늦추지 않고 남는 대기만 관람에 돌린다.
                if (!next.endTime().equals(prev.endTime())) return before;
                continue;
            }
            if (!hotelRest && ScheduleTimes.toMinutesOrZero(prev.startTime()) >= beforeWait
                    && !prev.startTime().equals(next.startTime())) return before;
            if (ScheduleTimes.toMinutesOrZero(next.endTime()) - ScheduleTimes.toMinutesOrZero(next.startTime())
                    < ScheduleTimes.toMinutesOrZero(prev.endTime()) - ScheduleTimes.toMinutesOrZero(prev.startTime())) {
                return before;
            }
        }
        if (!hotelRest && !recoveryImproves(frame, intended, before, after)) return before;
        return after;
    }

    static boolean needsRecovery(Frame frame, List<Stop> intended, Built built) {
        if (missesAnchor(frame, built) || !built.missed().isEmpty()) return true;
        Set<String> meals = mealSlots(built);
        return lunchAsDinner(frame, intended).stream().anyMatch(s -> s.meal() && !meals.contains(s.slot()));
    }

    /** 배정한 끼니가 빠졌을 때만 이미 찾은 식당 대안으로 다시 짓는다. 예약 및 다른 필수 방문은 보존한다. */
    static Built recoverMealSlots(Frame frame, List<Stop> intended, Built built) {
        Set<String> kept = mealSlots(built);
        List<Stop> meals = lunchAsDinner(frame, intended);
        if (meals.stream().noneMatch(s -> mayReplaceMissingMeal(s, kept))) return built;
        Set<Long> used = new HashSet<>();
        meals.forEach(stop -> used.add(stop.place().placeId()));
        built.placed().forEach(place -> used.add(place.placeId()));
        if (frame.earlier() != null) frame.earlier().forEach(place -> used.add(place.placeId()));
        List<Stop> alternate = meals.stream().map(stop -> {
            if (!mayReplaceMissingMeal(stop, kept)) return stop;
            return stop.alternatives().stream().filter(PlaceCandidate::mealEligible)
                    .filter(place -> used.add(place.placeId())).findFirst()
                    .map(place -> replacementMeal(stop, place))
                    .orElse(stop);
        }).toList();
        if (alternate.equals(meals)) return built;
        Built retry = build(frame, alternate);
        if (recoveryImproves(frame, meals, built, retry)) return retry;
        // 첫 대안도 시간표에 맞지 않으면 이미 조회한 다음 대안까지만 비교한다.
        List<Stop> second = new ArrayList<>(alternate);
        for (int i = 0; i < meals.size(); i++) {
            Stop source = meals.get(i);
            if (!mayReplaceMissingMeal(source, kept)) continue;
            var candidate = source.alternatives().stream().filter(PlaceCandidate::mealEligible)
                    .filter(place -> used.add(place.placeId())).findFirst();
            if (candidate.isPresent()) {
                second.set(i, replacementMeal(source, candidate.get()));
            }
        }
        if (second.equals(alternate)) return built;
        Built next = build(frame, second);
        return recoveryImproves(frame, meals, built, next) ? next : built;
    }

    /** 첫 야경의 시작은 그대로 두고, 두 야경 사이에서 누락된 일반 저녁을 한 번 복구한다. */
    static Built dinnerBetweenVisits(Frame frame, Built before, Stop dinner) {
        if (frame.endAt() == null || frame.endIsHub() || frame.hardEnd() || frame.checkIn() != null
                || frame.lastLeg() != null || dinner.protect() || dinner.place().userSelected()
                || dinner.place().intentProtected() || dinner.fullVisit() || dinner.reservation() != null
                || before.stops().stream().anyMatch(s -> s.reservation() != null || s.hotelBreak())) return before;
        var trial = new ArrayList<>(before.stops());
        for (int i = 1; i < trial.size(); i++) {
            Stop first = trial.get(i - 1);
            Stop second = trial.get(i);
            if (!first.evening() || !second.evening() || "sunset".equals(second.slot())) continue;
            trial.add(i, dinner);
            Frame fixed = frame.withSpares(List.of(), frame.earlier());
            // 온전한 관람과 식사를 먼저 시도하고, 마지막에만 일반 식사의 최소 체류를 쓴다.
            for (int pass = 0; pass < 3; pass++) {
                if (pass == 1) {
                    trial.set(i - 1, shorterNight(first));
                    trial.set(i + 1, shorterNight(second));
                    if (trial.get(i - 1) == first && trial.get(i + 1) == second) continue;
                }
                if (pass == 2) trial.set(i, limitedStay(dinner, MIN_MEAL_MINUTES));
                Built after = build(fixed, List.copyOf(trial), true);
                if (!after.stops().equals(trial) || !recoveryImproves(frame, trial, before, after)) continue;
                StepData meal = visitStep(after, dinner);
                if (meal != null && ScheduleTimes.toMinutesOrZero(meal.startTime()) <= DINNER_LATEST_START
                        && ScheduleTimes.toMinutesOrZero(after.steps().getLast().startTime()) <= frame.lodgingBy()) {
                    return after;
                }
            }
            break;
        }
        return before;
    }

    private static Stop shorterNight(Stop stop) {
        if (!"night".equals(stop.kind()) || "sunset".equals(stop.slot()) || stop.fullVisit()
                || stop.place().userSelected() || stop.place().intentProtected()) return stop;
        return limitedStay(stop, MIN_VISIT);
    }

    private static Stop limitedStay(Stop stop, int minutes) {
        if (stop.durationLimit() != null && stop.durationLimit() <= minutes) return stop;
        return new Stop(stop.place(), stop.kind(), stop.slot(), stop.alternatives(), stop.protect(),
                stop.plain(), minutes, stop.reservation(), stop.requestedMinutes(), stop.window(), stop.preferredMinutes(), stop.sessions());
    }

    private static Stop replacementMeal(Stop source, PlaceCandidate place) {
        return new Stop(place, source.kind(), source.slot(), List.of(source.place()), source.protect(),
                source.plain(), source.durationLimit(), source.reservation(), source.requestedMinutes(), source.window(), source.preferredMinutes());
    }

    private static boolean mayReplaceMissingMeal(Stop stop, Set<String> kept) {
        return stop.meal() && !kept.contains(stop.slot()) && !stop.protect() && stop.reservation() == null
                && !stop.place().userSelected() && !stop.alternatives().isEmpty();
    }

    private static Set<String> mealSlots(Built built) {
        Set<String> meals = new HashSet<>();
        for (Stop s : built.stops()) if (s.meal()) meals.add(s.slot());
        return meals;
    }

    private static boolean unreachableStep(StepData step) {
        return step.transportationRoute() != null && step.transportationRoute().unreachable();
    }

    private static boolean missesAnchor(Frame frame, Built built) {
        if (frame.endAt() == null) return false;
        if (built.steps().isEmpty()) return true;
        StepData last = built.steps().getLast();
        if (last.place() == null || !Objects.equals(last.place().placeId(), frame.endAt().placeId())) return true;
        int arrival = ScheduleTimes.toMinutesOrZero(last.startTime());
        if (frame.checkIn() != null) return arrival > minuteOf(frame.checkIn().lastStart());
        return frame.endIsHub()
                ? TripHubs.arrivalDelay(arrival, frame.hubDeadline(), last.transportationDuration(),
                        last.transportationRoute()) > 0
                : arrival > frame.lodgingBy() + LATE_LODGING_TOLERANCE_MINUTES;
    }

    private static Stop shorterVisit(Frame frame, Stop stop) {
        if (stop.reservation() != null || stop.place().userSelected() || stop.sunrise() || stop.evening() || stop.meal()
                || stop.fullVisit() || minutesOf(stop, frame.stayFactor()) <= SHORT_VISIT_MINUTES) {
            return stop;
        }
        return new Stop(stop.place(), stop.kind(), stop.slot(), stop.alternatives(), stop.protect(), stop.plain(),
                SHORT_VISIT_MINUTES, stop.reservation(), null, stop.window(), stop.preferredMinutes(), stop.sessions());
    }

    private static Variant bestOf(Frame f, List<Stop> meals, List<List<Stop>> orders, Variant best) {
        return bestOf(f, meals, orders, best, false);
    }

    private static Variant bestOf(Frame f, List<Stop> meals, List<List<Stop>> orders, Variant best,
                                  boolean requireDepartureLunch) {
        // 기준점이나 보호 순서가 달라도 같은 방문 순서라면 한 번만 배치한다.
        List<List<Stop>> seen = new ArrayList<>();
        for (List<Stop> order : orders) {
            if (seen.contains(order)) continue;
            seen.add(order);
            for (boolean strictSoft : new boolean[]{true, false}) {
                Variant v = buildOrder(f, order, true, strictSoft);
                if (requireDepartureLunch && (v.late() || v.lostProtected() > 0 || !hasLunch(v.built()))) continue;
                v = new Variant(v.built(), v.lostProtected(), v.late(), DayScore.penalty(f, meals, v.built()));
                if (best == null || v.betterThan(best, f.endIsHub())) best = v;
            }
        }
        return best;
    }

    /** 순서를 모두 견줄 요청 장소 수 상한. 순서 수가 곱으로 늘어 하루 짓기 시간을 묶는다. */
    static final int MAX_PERMUTED_PROTECTED = 4;

    /** 요청 장소(끼니 제외)의 모든 순서 뒤에 나머지를 끼니 칸 순서로 둔 안들. 요청 장소가 많으면 견주지 않는다. */
    static List<List<Stop>> protectedOrders(List<Stop> stops) {
        List<Stop> wanted = stops.stream().filter(s -> s.protect() && !s.meal()).toList();
        if (wanted.size() < 2 || wanted.size() > MAX_PERMUTED_PROTECTED) return List.of();
        List<Stop> rest = bySlot(stops.stream().filter(s -> !(s.protect() && !s.meal())).toList());
        List<List<Stop>> out = new ArrayList<>();
        permute(new ArrayList<>(wanted), 0, perm -> {
            List<Stop> order = new ArrayList<>(perm);
            order.addAll(rest);
            out.add(order);
        });
        return out;
    }

    private static void permute(List<Stop> xs, int k, java.util.function.Consumer<List<Stop>> sink) {
        if (k == xs.size()) {
            sink.accept(List.copyOf(xs));
            return;
        }
        for (int i = k; i < xs.size(); i++) {
            java.util.Collections.swap(xs, k, i);
            permute(xs, k + 1, sink);
            java.util.Collections.swap(xs, k, i);
        }
    }

    /**
     * @param keepOrder 주어진 순서대로 돈다. 다 지은 일정을 고친 뒤 시각만 다시 맞출 때 쓴다. 그 순서로는 요청 장소가
     *                  빠지면 요청 장소를 앞으로 옮긴 안과 견준다
     */
    static Built build(Frame f, List<Stop> stops, boolean keepOrder) {
        List<Stop> meals = lunchAsDinner(f, stops);
        Variant kept = buildOrder(f, meals, keepOrder, true);
        if (!keepOrder || kept.lostProtected() == 0) return kept.built();
        Variant moved = buildOrder(f, protectedFirst(meals), true, true);
        return moved.betterThan(kept, f.endIsHub()) ? moved.built() : kept.built();
    }

    /**
     * 고른 장소와 순서는 두고 실제 이동 시간으로 시각만 다시 맞춘다. 늦어진 도착 때문에 영업시간을 넘기는 곳은 이때 빠지고,
     * 먼저 지을 때 빠진 곳의 이유는 그대로 남긴다. 그 순서로 요청 장소가 빠지면 요청 장소를 앞으로 옮긴 안과 견준다.
     */
    static Built retimed(Frame f, Built prior) {
        Variant best = null;
        for (boolean strictSoft : new boolean[]{true, false}) {
            Variant v = buildOrder(f, prior.stops(), true, strictSoft);
            v = new Variant(v.built(), v.lostProtected(), v.late(), DayScore.penalty(f, prior.stops(), v.built()));
            if (best == null || v.betterThan(best, f.endIsHub())) best = v;
        }
        if (best.lostProtected() > 0) {
            Variant moved = buildOrder(f, protectedFirst(prior.stops()), true, true);
            moved = new Variant(moved.built(), moved.lostProtected(), moved.late(),
                    DayScore.penalty(f, prior.stops(), moved.built()));
            if (moved.betterThan(best, f.endIsHub())) best = moved;
        }
        Built b = best.built();
        java.util.LinkedHashSet<Drop> drops = new java.util.LinkedHashSet<>(prior.drops());
        drops.addAll(b.drops());
        return new Built(b.steps(), List.copyOf(drops), b.placed(), b.stops(), b.hops());
    }

    /** @param penalty 덜 좋은 정도. 지을 때만 매긴다 */
    private record Variant(Built built, int lostProtected, boolean late, double penalty) {
        /** @param toHub 출발 허브로 끝나는 날. 늦으면 떠나지 못해 요청 장소보다 먼저 본다 */
        boolean betterThan(Variant o, boolean toHub) {
            if (toHub && late != o.late) return !late;
            if (lostProtected != o.lostProtected) return lostProtected < o.lostProtected;
            if (late != o.late) return !late;
            return penalty < o.penalty;
        }
    }

    /**
     * 요청 장소를 끼니보다 먼저 돈다. 끼니 칸 순서를 따르면 출발이 이른 날 점심 뒤에 둔 요청 장소가 그날 끝을 넘겨 빠진다.
     */
    private static List<Stop> protectedFirst(List<Stop> stops) {
        List<Stop> out = new ArrayList<>(stops.stream().filter(s -> s.protect() && !s.meal()).toList());
        stops.stream().filter(s -> !(s.protect() && !s.meal())).forEach(out::add);
        return out;
    }

    /**
     * 저녁에야 여는 장소(야간 개장·야시장)를 그날 끝으로 미룬다. 초안이 아침 칸에 적었어도 앞에 두면 열 때까지 하루가 빈다.
     *
     * @return 늦게 여는 장소가 없으면 null
     */
    private static List<Stop> lateOpenersLast(Frame f, List<Stop> stops) {
        LocalDate date = f.date();
        List<Stop> late = stops.stream().filter(s -> !s.meal() && opensAt(s, date) >= LATE_OPENING).toList();
        if (late.isEmpty()) return null;
        List<Stop> out = new ArrayList<>(stops);
        out.removeAll(late);
        late.stream().sorted(Comparator.comparingInt(s -> opensAt(s, date))).forEach(out::add);
        return out;
    }

    private static int opensAt(Stop s, LocalDate date) {
        List<int[]> ranges = OpeningHoursText.rangesFor(DayTiming.openingHoursOn(s.place(), date), date.getDayOfWeek());
        return ranges == null ? 0 : ranges.stream().mapToInt(r -> r[0]).min().orElse(0);
    }

    /** 끼니 칸 순서만 지키고 같은 칸 안에서는 초안이 적은 순서대로 돈다. */
    private static List<Stop> bySlot(List<Stop> stops) {
        List<Stop> sorted = new ArrayList<>(stops);
        sorted.sort(Comparator.comparingInt(DayBuilder::slotRank));
        return sorted;
    }

    /**
     * @param strictSoft 끼니 시간을 밀어내거나 개점을 오래 기다리는 장소를 바로 뺀다. 끄면 넣어 두고 점수로 견준다
     */
    private static Variant buildOrder(Frame f, List<Stop> stops, boolean keepOrder, boolean strictSoft) {
        Set<Long> excluded = new HashSet<>();
        List<Drop> finalDropped = new ArrayList<>();
        Attempt best = null;
        List<Drop> bestDropped = null;
        int bestLost = 0;
        int unreachableDrops = 0;
        Attempt lastUnreachable = null;
        List<Drop> lastUnreachableDropped = null;
        int lastUnreachableLost = 0;
        int restores = 0;
        for (int round = 0; ; round++) {
            List<Drop> dropped = new ArrayList<>(finalDropped);
            // 늦어서 빼낸 요청 장소도 잃은 것으로 센다. 세지 않으면 자리를 양보시킨 뒤 그 요청 장소마저 뺀 안이 더 나아 보인다.
            int lostAsVictims = (int) finalDropped.stream().filter(d -> d.stop().protect()).count();
            Attempt a = attempt(f, stops, excluded, dropped, keepOrder, strictSoft);
            int lost = a.lostProtected.size() + lostAsVictims;
            // 덜어도 마지막 구간을 떠나는 시각이 당겨지지 않으면(저녁 식당 뒤) 뺀 것을 되돌리고 충돌로 남긴다.
            if (a.endUnreachable && lastUnreachable != null && a.endDepartMin >= lastUnreachable.endDepartMin
                    && best == null) {
                return new Variant(new Built(lastUnreachable.steps, lastUnreachableDropped,
                        lastUnreachable.placed.stream().map(Stop::place).toList(), lastUnreachable.placed,
                        lastUnreachable.hops), lastUnreachableLost, true, 0);
            }
            if (a.endUnreachable) {
                lastUnreachable = a;
                lastUnreachableDropped = dropped;
                lastUnreachableLost = lost;
            }
            // 자리를 양보해도 요청 장소가 들어가지 않으면(마지막 날 저녁에 둔 야경) 양보 전 일정을 쓴다.
            if (a.lateBy <= 0 && (best == null || lost < bestLost)) {
                best = a;
                bestDropped = dropped;
                bestLost = lost;
            }
            Stop victim = null;
            String reason = null;
            if (a.lateBy > 0 && !a.placed.isEmpty()) {
                victim = lastUnprotected(a.placed);
                // 마지막 구간에 편이 없는 것은 시간이 모자란 것과 달라 요청 장소를 빼서 풀지 않는다.
                if (victim == null && !a.endUnreachable) {
                    Stop last = a.placed.get(a.placed.size() - 1);
                    // 저녁에 도시를 옮기는 날은 늦추면 탈 편을 놓친다.
                    boolean keepRequest = last.protect() && !f.endIsHub() && f.lastLeg() == null
                            && a.lateBy <= LATE_LODGING_TOLERANCE_MINUTES;
                    victim = keepRequest ? null : last;
                }
                // 덜어도 마지막 구간이 풀리지 않으면 더 빼지 않고 충돌로 남긴다.
                if (a.endUnreachable && ++unreachableDrops > MAX_UNREACHABLE_DROPS) victim = null;
                reason = a.endUnreachable ? NO_TRANSIT : LATE_FOR_LODGING;
            } else if (!a.lostProtected.isEmpty() && round < MAX_REBUILDS) {
                victim = lastUnprotected(a.placed.subList(0, a.firstLossAt));
                reason = YIELDED;
            }
            if (victim == null || round >= MAX_REBUILDS + 2 + restores) {
                if (a.lateBy <= 0 && best != null) {
                    a = best;
                    dropped = bestDropped;
                    lost = bestLost;
                }
                return new Variant(new Built(a.steps, dropped, a.placed.stream().map(Stop::place).toList(), a.placed,
                        a.hops), lost, a.lateBy > 0, 0);
            }
            excluded.add(victim.place().placeId());
            finalDropped.add(new Drop(victim, reason));
            // 늦어서 요청 장소까지 빼면 그 요청 장소 때문에 먼저 빠진 곳은 빠질 이유가 없어진다.
            if (victim.protect() && LATE_FOR_LODGING.equals(reason) && restoreYielded(excluded, finalDropped)) {
                restores++;
            }
        }
    }

    /**
     * 점심 칸에 닿았는데 이 장소를 먼저 넣으면 점심 시각을 넘겨 끝나는 날의 점심 자리. 점심을 미루면 긴 관광 뒤에 점심
     * 시간이 지나 끼니가 빠진다. 출발일에는 점심 후 이 방문과 공항 도착이 모두 가능한 안만 견준다. 기다림 한도가 빈 시간
     * 채우기 기준(GAP_TO_FILL)보다 짧아야 점심 당기기와 빈 시간 채우기가 서로 되돌리지 않는다.
     *
     * @return 먼저 할 점심의 queue 자리. 없으면 -1
     */
    private static int lunchDueBefore(Frame f, DayOfWeek dow, PlaceCandidate prev, Stop stop, List<Stop> queue, int i,
                                      int t, TransportLeg override, boolean strictSoft) {
        int at = -1;
        for (int j = i + 1; j < queue.size() && at < 0; j++) {
            if (queue.get(j).meal() && "lunch".equals(queue.get(j).slot())) at = j;
        }
        if (at < 0) return -1;
        Slot here = fit(f, dow, prev, stop, t, override, strictSoft);
        if (here == null || here.end() <= LUNCH_LATEST_START) return -1;
        Slot lunch = fit(f, dow, prev, queue.get(at), t, override, strictSoft);
        if (lunch == null || lunch.start() - lunch.arrive() > MAX_OPENING_WAIT) return -1;
        if (f.endIsHub() && fit(f, dow, queue.get(at).place(), stop, lunch.end(), null, strictSoft) == null) return -1;
        return at;
    }

    private static boolean restoreYielded(Set<Long> excluded, List<Drop> dropped) {
        List<Drop> yielded = dropped.stream().filter(d -> !d.stop().protect()
                && (LATE_FOR_LODGING.equals(d.reason()) || YIELDED.equals(d.reason()))).toList();
        yielded.forEach(d -> excluded.remove(d.stop().place().placeId()));
        dropped.removeAll(yielded);
        return !yielded.isEmpty();
    }

    /**
     * 점심 뒤에 시작하는 하루(오후 도착)는 점심 칸 끼니를 저녁으로 옮긴다. 저녁이 이미 있으면 요청한 끼니를 남긴다.
     */
    private static List<Stop> lunchAsDinner(Frame f, List<Stop> stops) {
        int begin = f.startMin() + f.arrivalHubMinutes();
        if (begin <= LUNCH_LATEST_START) return stops;
        List<Stop> out = new ArrayList<>();
        for (Stop s : stops) {
            out.add(s.meal() && "lunch".equals(s.slot())
                    && s.reservation() == null
                    ? s.withSlot("dinner") : s);
        }
        boolean askedDinner = out.stream().anyMatch(s -> s.meal() && "dinner".equals(s.slot()) && s.protect());
        Set<String> seen = new HashSet<>();
        out.removeIf(s -> s.reservation() == null && s.meal() && "dinner".equals(s.slot())
                && (askedDinner && !s.protect() || !seen.add("dinner")));
        return out;
    }

    private static Stop lastUnprotected(List<Stop> placed) {
        for (int i = placed.size() - 1; i >= 0; i--) {
            Stop s = placed.get(i);
            if (!s.protect() && !s.meal()) return s;
        }
        return null;
    }

    /**
     * @param lostProtected  시간이 모자라 빠진 요청 장소
     * @param endUnreachable 숙소·출발 허브로 가는 마지막 구간에 그 시각 편이 없다
     * @param endDepartMin   마지막 구간을 떠나는 시각. 마지막 구간이 없으면 -1
     */
    private record Attempt(List<StepData> steps, List<Stop> placed, int lateBy, List<Stop> lostProtected,
                           int firstLossAt, List<Hop> hops, boolean endUnreachable, int endDepartMin) {
    }

    private static Attempt attempt(Frame f, List<Stop> stops, Set<Long> excluded, List<Drop> dropped,
                                   boolean keepOrder, boolean strictSoft) {
        DayState day = new DayState(new SelectionOutput.DayPlan(f.dayNumber(), null, List.of(), null, null));
        DayOfWeek dow = f.date().getDayOfWeek();
        LinkedList<Stop> spares = new LinkedList<>(f.spares() == null ? List.of() : f.spares());
        spares.removeIf(s -> excluded.contains(s.place().placeId()));
        List<Stop> queue = keepOrder ? new ArrayList<>(stops)
                : ordered(stops, f.startAt() != null ? f.startAt() : f.arrivalHub());
        // 휴식은 당일 주간 방문과 저녁 외출 사이에만 둔다. 보호 방문 순서 탐색도 같은 제약을 따른다.
        if (queue.stream().anyMatch(Stop::hotelBreak)) {
            // 숙소를 교체한 날의 중간 휴식도 그날 밤 묵을 곳으로 이동한다. 예약은 바꾸지 않는다.
            if (!f.endIsHub() && f.endAt() != null) {
                queue.replaceAll(s -> s.hotelBreak() && !Objects.equals(s.place().placeId(), f.endAt().placeId())
                        ? new Stop(f.endAt(), s.kind(), s.slot(), List.of(), true, null, null, null, s.requestedMinutes())
                        : s);
            }
            queue.sort(Comparator.comparingInt(s -> s.hotelBreak() ? 1 : slotRank(s) >= 3 ? 2 : 0));
        }
        queue.removeIf(s -> excluded.contains(s.place().placeId()));
        // 좌표가 없는 곳은 오가는 시간을 알 수 없어, 넣으면 그 앞뒤 구간이 모두 이동 없이 이어진다.
        for (Stop s : queue) if (coordsOf(s.place()) == null) dropped.add(new Drop(s, NO_COORDS));
        queue.removeIf(s -> coordsOf(s.place()) == null);
        spares.removeIf(s -> coordsOf(s.place()) == null);
        List<PlaceCandidate> seen = new ArrayList<>(f.earlier() == null ? List.of() : f.earlier());
        Set<Long> used = new HashSet<>();
        seen.forEach(c -> used.add(c.placeId()));

        List<StepData> steps = new ArrayList<>();
        List<Hop> hops = new ArrayList<>();
        List<Stop> placed = new ArrayList<>();
        int breakfastEnd = -MIN_BREAKFAST_TO_LUNCH;
        List<Stop> lostProtected = new ArrayList<>();
        int firstLossAt = -1;
        int t = f.startMin();
        PlaceCandidate prev = f.startAt();
        boolean crossed = f.firstLeg() == null || f.arrivalHub() != null;
        if (f.arrivalHub() != null) {
            steps.add(DayTiming.buildStep(day, f.arrivalHub(), t, t + f.arrivalHubMinutes(), null, List.of()));
            t += f.arrivalHubMinutes();
            prev = f.arrivalHub();
        }
        for (int i = 0; i < queue.size(); i++) {
            Stop stop = queue.get(i);
            TransportLeg override = crossed ? null : f.firstLeg();
            Long id = stop.place().placeId();
            // 날짜별 방문을 지정한 경우에도 같은 날의 중복이나 식당 중복은 허용하지 않는다.
            if (!stop.hotelBreak() && id != null && used.contains(id)
                    && (!stop.requiredOn(f.dayNumber()) || placed.stream().anyMatch(prior -> id.equals(prior.place().placeId())))) {
                // 앞 끼니의 대안이나 앞날에 쓴 식당이 다시 끼니로 오면 대안으로 바꾼다. 그냥 넘기면 끼니가 기록 없이 빠진다.
                Stop alt = stop.meal() || !stop.alternatives().isEmpty() ? eligibleAlternative(f, dow, prev, stop, t, used, excluded, override) : null;
                if (alt == null) {
                    if (stop.meal()) {
                        dropped.add(new Drop(stop, "이미 쓴 식당"));
                        if (stop.protect()) {
                            if (lostProtected.isEmpty()) firstLossAt = placed.size();
                            lostProtected.add(stop);
                        }
                    }
                    continue;
                }
                if (stop.protect() && !alt.protect()) {
                    if (lostProtected.isEmpty()) firstLossAt = placed.size();
                    lostProtected.add(stop);
                }
                queue.set(i, alt);
                stop = alt;
            }
            if (stop.place().placeId() != null) used.add(stop.place().placeId());
            // 가까운 별도 시설을 초안에서 각각 골랐다면 관람과 야외 활동을 한 방문으로 합치지 않는다.
            if (!stop.meal() && !stop.protect()
                    && sameSpotAsAny(stop.place(), seen, f.spares() == null || !f.spares().contains(stop))) {
                dropped.add(new Drop(stop, "이미 간 곳"));
                continue;
            }
            int lunchAt = stop.meal() || stop.reservation() != null || f.endIsHub() && !strictSoft ? -1
                    : lunchDueBefore(f, dow, prev, stop, queue, i, t, override, strictSoft);
            if (lunchAt > i) {
                used.remove(stop.place().placeId());
                queue.add(i, queue.remove(lunchAt));
                i--;
                continue;
            }
            int notBefore = isLunch(stop) ? breakfastEnd + MIN_BREAKFAST_TO_LUNCH : 0;
            Slot slot = fit(f, dow, prev, stop, t, override, strictSoft, notBefore);
            if (slot != null && (stop.meal() || stop.evening()) && slot.start() - slot.arrive() > GAP_TO_FILL
                    && sights(placed) + sights(queue.subList(i, queue.size())) < f.maxSights()) {
                Stop filler = pickSpare(f, dow, prev, t, spares, used, seen, slot.start(), override);
                if (filler != null) {
                    queue.add(i, filler);
                    used.remove(stop.place().placeId());
                    i--;
                    continue;
                }
            }
            if (slot == null) {
                String why = whyNot(f, dow, prev, stop, t);
                log.debug("day={} 못 넣음 {} at {} ({})", f.dayNumber(), stop.place().name(),
                        ScheduleTimes.formatMinutes(t), why);
                dropped.add(new Drop(stop, why));
                Stop sub = eligibleAlternative(f, dow, prev, stop, t, used, excluded, override);
                boolean kept = sub != null && sub.protect() == stop.protect();
                if (sub == null && !stop.meal()) {
                    sub = pickSpare(f, dow, prev, t, spares, used, seen, Integer.MAX_VALUE, override);
                }
                if (stop.protect() && !kept && !CLOSED_DAY.equals(why) && !HOLIDAY_CLOSED.equals(why)) {
                    if (lostProtected.isEmpty()) firstLossAt = placed.size();
                    lostProtected.add(stop);
                }
                if (sub != null) {
                    queue.add(i + 1, sub);
                }
                continue;
            }
            if (strictSoft && !stop.meal() && !stop.protect() && pushesMealOut(f, queue, i, slot)) {
                dropped.add(new Drop(stop, "끼니 시간 침범"));
                continue;
            }
            if (slot.end() > endLimit(f, stop.place())
                    && (f.hardEnd() || !(stop.meal() && slot.start() <= DINNER_EARLIEST + 60))) {
                dropped.add(new Drop(stop, PAST_DAY_END));
                log.debug("day={} 끝 초과 {} {}~{} end={}", f.dayNumber(), stop.place().name(),
                        ScheduleTimes.formatMinutes(slot.start()), ScheduleTimes.formatMinutes(slot.end()),
                        ScheduleTimes.formatMinutes(endLimit(f, stop.place())));
                if (stop.protect()) {
                    if (lostProtected.isEmpty()) firstLossAt = placed.size();
                    lostProtected.add(stop);
                }
                continue;
            }
            log.debug("day={} 배치 {} {}~{} (도착 {})", f.dayNumber(), stop.place().name(),
                    ScheduleTimes.formatMinutes(slot.start()), ScheduleTimes.formatMinutes(slot.end()),
                    ScheduleTimes.formatMinutes(slot.arrive()));
            if (stop.meal() && "morning".equals(stop.slot())) breakfastEnd = slot.end();
            StepData step = DayTiming.buildStep(day, stop.place(), slot.start(), slot.end(), slot.leg(),
                    alternativesOf(stop));
            if ("checkIn".equals(stop.kind())) step = step.withPlaceCost(null, null);
            steps.add(step);
            if (prev != null && slot.leg() != null) {
                hops.add(new Hop(prev, stop.place(), t, slot.leg(), steps.size() - 1));
            }
            placed.add(stop);
            seen.add(stop.place());
            t = slot.end();
            prev = stop.place();
            crossed |= towardNewCity(f, stop.place());
        }

        // 마지막 장소 뒤로 하루 끝까지 시간이 남으면 예비 장소로 채운다. 출발일 오후가 통째로 비는 일정이 된다.
        while (endLimit(f, prev) - t >= FILL_TAIL && t <= DINNER_LATEST_START && sights(placed) < f.maxSights()) {
            TransportLeg override = crossed ? null : f.firstLeg();
            Stop filler = pickSpare(f, dow, prev, t, spares, used, seen,
                    f.endIsHub() ? Integer.MAX_VALUE : f.endMin(), override);
            if (filler == null) break;
            Slot slot = fit(f, dow, prev, filler, t, override);
            if (slot == null || slot.end() > endLimit(f, filler.place())) break;
            used.add(filler.place().placeId());
            steps.add(DayTiming.buildStep(day, filler.place(), slot.start(), slot.end(), slot.leg(), List.of()));
            if (prev != null && slot.leg() != null) {
                hops.add(new Hop(prev, filler.place(), t, slot.leg(), steps.size() - 1));
            }
            placed.add(filler);
            seen.add(filler.place());
            t = slot.end();
            prev = filler.place();
            crossed |= towardNewCity(f, filler.place());
        }

        int lateBy = 0;
        boolean endUnreachable = false;
        int endDepartMin = f.endAt() == null ? -1 : t;
        if (f.endAt() != null) {
            TransportLeg routed = f.routed(prev, f.endAt());
            TransportLeg leg = routed != null ? routed
                    : f.lastLeg() != null && !alreadyInNewCity(f, prev) ? f.lastLeg()
                    : f.lastLeg() == null && !crossed ? f.firstLeg()
                    : f.leg(prev, f.endAt());
            DeadlineLeg deadlineLeg = f.deadlineLeg(prev, f.endAt());
            Integer legMinutes = leg == null ? null : leg.durationMin();
            if (deadlineLeg != null && (leg == null || leg.unreachable() || leg.route() == null || leg.route().estimated()
                    || !departsAt(leg.route(), f.date(), t)
                    || TripHubs.arrivalDelay(t + legMinutes, f.hubDeadline(), legMinutes, leg.route()) > 0)) {
                TransportLeg onTime = deadlineLeg.fromReady(t);
                if (onTime != null) {
                    leg = onTime;
                    legMinutes = leg.durationMin();
                }
            }
            // 허브까지 구간을 모르면 0분이 아니라 기본 몫으로 본다. 0분이면 출발 허브에 바로 닿는 일정이 된다.
            int arrive = t + (legMinutes != null ? legMinutes : f.endIsHub() ? TripHubs.HUB_TRAVEL_MINUTES : 0);
            lateBy = f.endIsHub()
                    ? TripHubs.arrivalDelay(arrive, f.hubDeadline(), legMinutes, leg == null ? null : leg.route())
                    : arrive - f.lodgingBy();
            // 편이 없는 마지막 구간은 늦은 것으로 보아 앞 장소를 덜어 더 이른 시각에 떠나게 한다.
            endUnreachable = f.unreachableAt(leg, t);
            if (endUnreachable) lateBy = Math.max(lateBy, 1);
            int stay = f.endIsHub() ? HUB_MINUTES : LODGING_MINUTES;
            if (f.checkIn() != null) {
                arrive = Math.max(arrive, minuteOf(f.checkIn().earliestStart()));
                lateBy = Math.max(endUnreachable ? 1 : 0, arrive - minuteOf(f.checkIn().lastStart()));
                if (f.checkIn().durationMinutes() != null) stay = f.checkIn().durationMinutes();
            }
            steps.add(DayTiming.buildStep(day, f.endAt(), arrive, arrive + stay, leg, List.of()));
            if (prev != null && leg != null) hops.add(new Hop(prev, f.endAt(), t, leg, steps.size() - 1));
        }
        // 떠나기 전에 쓸 시간이 없는 출발일은 전날 숙소에서 나서는 것으로 둔다. 스텝이 없는 날은 저장 관문이 거부한다.
        if (steps.isEmpty() && f.startAt() != null) {
            steps.add(DayTiming.buildStep(day, f.startAt(), f.startMin(), f.startMin() + LODGING_MINUTES, null,
                    List.of()));
        }
        return new Attempt(steps, placed, lateBy, lostProtected, Math.max(0, firstLossAt), hops, endUnreachable,
                endDepartMin);
    }

    private record Slot(int arrive, int start, int end, TransportLeg leg) {
    }

    /**
     * 뒤에 점심·저녁이 남았는데 이 장소가 끼니 시간 끝을 넘겨 끝나면 이 장소를 뺀다. 관광을 다 넣고 끼니를 빼면
     * 점심 없이 오후를 보내거나 저녁 없이 숙소로 들어간다.
     */
    private static boolean pushesMealOut(Frame f, List<Stop> queue, int index, Slot slot) {
        for (int j = index + 1; j < queue.size(); j++) {
            Stop next = queue.get(j);
            if (!next.meal()) continue;
            // 출발일은 끼니도 그 식당에서 허브로 떠날 시각 전에 끝나야 한다.
            int mealBy = endLimit(f, next.place()) - MEAL_MINUTES;
            // 바로 다음이 식당이면 식당까지 가는 시간까지 넣어야 끼니 시작이 검사 기준(LUNCH_END)을 넘는지 맞게 본다.
            TransportLeg toMeal = j == index + 1 ? f.leg(queue.get(index).place(), next.place()) : null;
            int mealAt = slot.end() + (toMeal == null ? 0 : toMeal.durationMin());
            if ("lunch".equals(next.slot()) && mealAt > Math.min(LUNCH_LATEST_START, mealBy)) return true;
            if ("dinner".equals(next.slot()) && mealAt > Math.min(DINNER_LATEST_START, mealBy)) return true;
            return false;
        }
        return false;
    }

    private static Slot fit(Frame f, DayOfWeek dow, PlaceCandidate prev, Stop stop, int t, TransportLeg override) {
        return fit(f, dow, prev, stop, t, override, true);
    }

    /**
     * 그 시각에 갈 수 있으면 도착·시작·끝 시각, 아니면 null. 출발 허브로 끝나는 날은 그곳에서 허브로 떠나 기한에 닿을
     * 때만 넣는다.
     *
     * @param strictSoft 개점을 오래 기다려야 하는 장소를 넣지 않는다
     */
    private static Slot fit(Frame f, DayOfWeek dow, PlaceCandidate prev, Stop stop, int t, TransportLeg override,
                            boolean strictSoft) {
        return fit(f, dow, prev, stop, t, override, strictSoft, 0);
    }

    private static Slot fit(Frame f, DayOfWeek dow, PlaceCandidate prev, Stop stop, int t, TransportLeg override,
                            boolean strictSoft, int notBefore) {
        var window = stop.window();
        if (window != null) {
            if (window.invalidTime() || !window.permitsDay(f.dayNumber())) return null;
            if (window.earliest() != null) notBefore = Math.max(notBefore, window.earliest());
            if (window.earliestEnd() != null) {
                int duration = stop.reservation() != null && stop.reservation().durationMinutes() != null
                        ? stop.reservation().durationMinutes() : minutesOf(stop, f.stayFactor());
                int target = window.earliestEnd() - duration;
                if (window.latest() != null) target = Math.min(target, window.latest());
                notBefore = Math.max(notBefore, target);
            }
        }
        var choices = window == null ? Set.<Integer>of() : window.choicesOn(f.dayNumber());
        Slot slot = null;
        if (choices.isEmpty() && !stop.sessions().isEmpty()) {
            // 도착과 영업시간을 반영한 실제 시작이 해당 구간을 벗어나면 다음 회차를 시도한다.
            for (var session : stop.sessions()) {
                if (session.last() < Math.max(t, notBefore)) continue;
                var option = fitInDay(f, dow, prev, stop, t, override, strictSoft, Math.max(notBefore, session.first()));
                if (option != null && session.fits(option.start(), option.end())) {
                    slot = option;
                    break;
                }
            }
        } else if (choices.isEmpty()) {
            slot = fitInDay(f, dow, prev, stop, t, override, strictSoft, notBefore);
        } else {
            for (int choice : choices.stream().sorted().toList()) {
                if (choice < notBefore) continue;
                var option = fitInDay(f, dow, prev, stop, t, override, strictSoft, choice);
                if (option != null && option.start() == choice) {
                    slot = option;
                    break;
                }
            }
        }
        if (slot != null && window != null && (!window.includes(f.dayNumber(), slot.start(), slot.end())
                || !withinDuration(stop, slot.end() - slot.start()))) return null;
        if (slot == null || !f.endIsHub()) return slot;
        return slot.end() <= endLimit(f, stop.place()) ? slot : null;
    }

    /**
     * 저녁에 도시를 옮기는 날 앞 장소(새 도시 쪽 저녁)가 이미 숙소 도시에 있는지. 그 장소까지 가는 구간이 도시 간 이동을 했으니
     * 숙소까지 또 도시 간 이동을 붙이면 같은 길을 두 번 간다.
     */
    private static boolean alreadyInNewCity(Frame f, PlaceCandidate prev) {
        double[] a = coordsOf(prev);
        double[] b = coordsOf(f.endAt());
        if (a == null || b == null || f.lastLeg().distanceKm() == null) return false;
        return GeoUtils.haversine(a, b) * GeoUtils.ROAD_DISTANCE_FACTOR < f.lastLeg().distanceKm().doubleValue() / 2;
    }

    /**
     * 그곳에서 활동을 마쳐야 하는 시각. 출발 허브로 끝나는 날은 그곳에서 허브까지의 구간으로 잰다. 허브까지 기본 몫으로
     * 잡으면 공항이 먼 곳의 마지막 장소가 출발편을 놓친다.
     */
    static int endLimit(Frame f, PlaceCandidate at) {
        if (!f.endIsHub()) {
            if (f.checkIn() != null) {
                TransportLeg toHotel = f.leg(at, f.endAt());
                return minuteOf(f.checkIn().lastStart()) - (toHotel == null ? 0 : toHotel.durationMin());
            }
            if (f.endAt() != null && f.lastLeg() == null && f.lodgingBy() <= ScheduleTuning.AFTERNOON_RETURN) {
                TransportLeg ride = f.leg(at, f.endAt());
                if (ride != null) return Math.min(f.endMin(), f.lodgingBy() - ride.durationMin());
            }
            // 저녁에 도시를 옮기는 날은 하루 끝을 도시 간 이동 추정으로 잡아 두었다. 실제 경로를 받으면 그 시간으로 다시 잡는다.
            TransportLeg routed = f.lastLeg() == null ? null : f.routed(at, f.endAt());
            if (routed == null || routed.unreachable()) return f.endMin();
            return f.endMin() + f.lastLeg().durationMin() - routed.durationMin();
        }
        TransportLeg leg = f.leg(at, f.endAt());
        int estimated = TripHubs.latestLeaveOn(f.hubDeadline(), leg);
        DeadlineLeg deadline = f.deadlineLeg(at, f.endAt());
        return deadline == null ? estimated : Math.max(estimated, deadline.departureMinute());
    }

    private static boolean departsAt(TransportRoute route, LocalDate date, int minute) {
        if (route.departAt() == null) return false;
        OffsetDateTime at = OffsetDateTime.parse(route.departAt());
        return date.equals(at.toLocalDate()) && minute == at.getHour() * 60 + at.getMinute();
    }

    /** 마감 전에 도착하는 편을 앞서 확보했다면 그 편까지의 대기도 이동에 포함한다. */
    record DeadlineLeg(int departureMinute, TransportLeg leg) {
        TransportLeg fromReady(int readyMinute) {
            if (readyMinute > departureMinute) return null;
            if (readyMinute == departureMinute) return leg;
            int wait = departureMinute - readyMinute;
            var route = leg.route();
            String ready = OffsetDateTime.parse(route.departAt()).minusMinutes(wait).toString();
            return new TransportLeg(leg.mode(), leg.durationMin() + wait, leg.distanceKm(), leg.cost(),
                    route.waitingFrom(ready, wait));
        }
    }

    /**
     * 아침에 도시를 옮기는 날 그곳이 새 도시 쪽인지. 옛 도시 쪽 장소(가는 길의 명소·점심)까지는 하루 구간으로 가고, 새 도시
     * 쪽으로 넘어가는 첫 구간이 도시 간 이동이다. 첫 장소에 도시 간 이동을 붙이면 옛 도시 쪽 장소가 빠진다.
     */
    static boolean towardNewCity(Frame f, PlaceCandidate c) {
        if (f.startAt() == null || f.endAt() == null) return true;
        return distanceKm(c, f.endAt()) <= distanceKm(c, f.startAt());
    }

    private static Slot fitInDay(Frame f, DayOfWeek dow, PlaceCandidate prev, Stop stop, int t,
                                 TransportLeg override, boolean strictSoft, int notBefore) {
        PlaceCandidate c = stop.place();
        if (DayTiming.unavailable(c, f.date(), stop.reservation() != null) != null) return null;
        TransportLeg routed = f.routed(prev, c);
        if (f.unreachableAt(routed, t)) return null;
        TransportLeg leg = routed != null ? routed
                : override != null && towardNewCity(f, c) ? override
                : f.leg(prev, c);
        if (leg == null && prev != null) return null;
        int arrive = t + (leg == null ? 0 : leg.durationMin());
        int start = Math.max(arrive, notBefore);
        if (stop.reservation() != null) return reservationSlot(f, dow, stop, arrive, start, leg);
        if (stop.hotelBreak()) {
            int back = Math.max(start, 14 * 60);
            // 저녁 외출 전 숙소에서 기다리는 시간도 실제 휴식 구간에 포함한다.
            int leave = Math.max(back + stop.requestedMinutes(), DINNER_EARLIEST - 15);
            return back > ScheduleTuning.AFTERNOON_RETURN ? null : new Slot(arrive, back, leave, leg);
        }
        if (stop.sunrise()) {
            if (f.sunrise() == null) return null;
            int s = Math.max(arrive, f.sunrise() - SUNRISE_LEAD);
            if (s > f.sunrise() + SUNRISE_LEAD) return null;
            // 이름에 '일출'이 든 시설(일출랜드)은 일출 전에 문을 열지 않는다.
            List<int[]> open = OpeningHoursText.rangesFor(DayTiming.openingHoursOn(c, f.date()), dow);
            if (open != null && open.stream().noneMatch(r -> r[0] <= s && s + SUNRISE_MINUTES <= r[1])) return null;
            return new Slot(arrive, s, s + SUNRISE_MINUTES, leg);
        }
        if (!stop.evening() && !stop.protect() && isBridge(c)) return null;
        boolean lunch = stop.meal() && "lunch".equals(stop.slot());
        if (lunch) start = Math.max(start, LUNCH_EARLIEST);
        int latestLunch = LUNCH_LATEST_START + LUNCH_GRACE;
        if (lunch && start > latestLunch) return null;
        if ("dinner".equals(stop.slot()) && stop.meal()) start = Math.max(start, DINNER_EARLIEST);
        if (!stop.meal() && "lunch".equals(c.intentTime())) {
            start = Math.max(start, ScheduleTuning.LUNCH_START);
            if (start > ScheduleTuning.LUNCH_END) return null;
        }
        if (!stop.meal() && "dinner".equals(c.intentTime())) {
            start = Math.max(start, DINNER_EARLIEST);
        } else if (stop.evening() && !stop.meal()) {
            Integer sunset = f.sunset();
            boolean dusk = "sunset".equals(stop.slot());
            // 일반 상점도 모델이 저녁 칸에 넣으면 night가 된다. 일몰을 기다리는 것은 시간 의도가 있을 때만이다.
            boolean nightView = "evening".equals(stop.place().intentTime());
            double[] point = CandidateGeo.coordsOf(c);
            if ((dusk || nightView) && point != null && f.date() != null && f.country() != null) {
                sunset = SolarClock.sunset(f.date(), point[0], point[1], f.country());
            }
            if (sunset == null) return null;
            int offset = dusk ? -ScheduleTuning.SUNSET_WINDOW_MINUTES : nightView ? 0 : NIGHT_AFTER_SUNSET;
            start = Math.max(start, sunset + offset);
        }
        int duration = visitMinutes(stop, start, minutesOf(stop, f.stayFactor()));
        if (duration <= 0) return null;

        if (TripCalendar.museumsClosed(f.country(), f.date()) && isMuseum(c)) {
            return null;
        }
        String hours = DayTiming.openingHoursOn(c, f.date());
        List<int[]> ranges = OpeningHoursText.rangesFor(hours, dow);
        Integer lastEntry = DayTiming.lastEntryOn(c, f.date());
        Integer lastOrder = stop.meal() && c.visit() != null ? c.visit().lastOrderOn(stop.slot(), dow) : null;
        boolean breakfast = stop.meal() && "morning".equals(stop.slot());
        if (breakfast && ranges == null) return null;
        if (ranges == null && isMuseumOrPalace(c)) {
            // 입장 마감은 시작에만 적용한다. 관람은 폐관까지 이어질 수 있다.
            int close = closesAt(f.date());
            if (lastEntry == null) lastEntry = close - LAST_ENTRY;
            ranges = List.of(new int[]{OPENS, close});
        }
        if (ranges != null) {
            if (ranges.isEmpty()) return null;
            int earliest = start;
            int minimum = minimumOpenMinutes(stop, duration);
            int[] open = ranges.stream()
                    .filter(r -> (!lunch || r[0] <= latestLunch) && Math.max(earliest, r[0]) + minimum <= r[1])
                    .min(Comparator.comparingInt(r -> r[0])).orElse(null);
            if (open == null) return null;
            int s = Math.max(start, open[0]);
            if ((lastEntry != null && s > lastEntry) || (lastOrder != null && s > lastOrder)) return null;
            if (strictSoft && s - start > MAX_OPENING_WAIT && !stop.meal()) return null;
            int e = Math.min(s + duration, open[1]);
            if (breakfast && (e > BREAKFAST_END || e - s < duration)) return null;
            if (e - s < minimum) return null;
            return daylight(f, stop, new Slot(arrive, s, e, leg));
        }
        if ((lastEntry != null && start > lastEntry) || (lastOrder != null && start > lastOrder)) return null;
        return daylight(f, stop, new Slot(arrive, start, start + duration, leg));
    }

    private static int minimumOpenMinutes(Stop stop, int duration) {
        if (stop.meal()) return Math.min(duration, MIN_MEAL_MINUTES);
        if (stop.fullVisit()) return duration;
        if (stop.protect() && duration >= 90 && !DayTiming.isOpenSpace(stop.place().name(), stop.place().category())) {
            return (int) Math.ceil(duration * 0.8);
        }
        return Math.min(duration, MIN_VISIT);
    }

    private static boolean withinDuration(Stop stop, int duration) {
        return (stop.requestedMinutes() == null || duration >= stop.requestedMinutes())
                && (stop.durationLimit() == null || duration <= stop.durationLimit());
    }

    private static int visitMinutes(Stop stop, int start, int duration) {
        var window = stop.window();
        if (window == null || stop.meal()) return duration;
        if (window.earliestEnd() != null) duration = Math.max(duration, window.earliestEnd() - start);
        if (window.latestEnd() != null) {
            int available = window.latestEnd() - start;
            // 일반 관람보다 짧은 시간은 사용자가 시작과 마감을 함께 지정한 경우에만 허용한다.
            boolean fixedStart = window.earliest() != null && window.earliest().equals(window.latest());
            if (available < duration && (CandidateTraits.isLongHike(stop.place()) || CandidateTraits.isThemePark(stop.place())
                    || available < MIN_VISIT && !fixedStart)) return 0;
            duration = Math.min(duration, available);
        }
        return withinDuration(stop, duration) ? duration : 0;
    }

    private static Slot reservationSlot(Frame frame, DayOfWeek day, Stop stop, int arrive, int notBefore,
                                        TransportLeg leg) {
        VisitReservation reservation = stop.reservation();
        if (!frame.date().equals(reservation.date())) return null;
        PlaceCandidate place = stop.place();
        if (TripCalendar.museumsClosed(frame.country(), frame.date()) && isMuseum(place)) return null;
        int start = Math.max(stop.window() == null ? arrive : notBefore, minuteOf(reservation.earliestStart()));
        int last = minuteOf(reservation.lastStart());
        int defaultDuration = "checkIn".equals(stop.kind()) ? LODGING_MINUTES : minutesOf(stop, frame.stayFactor());
        int duration = reservation.durationMinutes() == null ? visitMinutes(stop, start, defaultDuration)
                : reservation.durationMinutes();
        if (duration <= 0) return null;
        if ("checkIn".equals(stop.kind())) return start <= last ? new Slot(arrive, start, start + duration, leg) : null;
        String hours = DayTiming.openingHoursOn(place, frame.date());
        List<int[]> ranges = OpeningHoursText.rangesFor(hours, day);
        Integer lastEntry = DayTiming.lastEntryOn(place, frame.date());
        if (lastEntry != null) last = Math.min(last, lastEntry);
        if (ranges != null) {
            for (int[] range : ranges) {
                int at = Math.max(start, range[0]);
                Integer order = DayTiming.orderCutoff(place.visit(), day, at, ranges);
                if (at <= last && (order == null || at <= order) && at + duration <= range[1]) {
                    return new Slot(arrive, at, at + duration, leg);
                }
            }
            return null;
        }
        Integer order = DayTiming.orderCutoff(place.visit(), day, start, null);
        return start <= last && (order == null || start <= order) ? new Slot(arrive, start, start + duration, leg) : null;
    }

    /** 야외 낮 명소는 해 진 뒤까지 머무르지 않는다. 시작이 이미 늦었으면 넣지 않는다. */
    private static Slot daylight(Frame f, Stop stop, Slot slot) {
        if ("morning".equals(stop.place().intentTime()) && slot.start() >= ScheduleTuning.LOCAL_NOON) return null;
        if ("lunch".equals(stop.place().intentTime()) && slot.start() > ScheduleTuning.LUNCH_END) return null;
        // 저녁에 가겠다는 요청만으로 야외 주간 시설의 야간 이용 근거가 생기지는 않는다.
        if (stop.meal() || stop.evening() && !"dinner".equals(stop.place().intentTime())) return slot;
        if (f.sunset() == null) return stop.evening() ? null : slot;
        if (CandidateTraits.isLongHike(stop.place())) return slot.end() <= f.sunset() ? slot : null;
        // 늦게만 여는 시설에는 야간 방문 근거가 있다. 필수 방문 여부는 야경 의도가 아니다.
        PlaceCandidate place = stop.place();
        if (!DayTiming.requiresDaylight(place) && opensAt(stop, f.date()) >= LATE_OPENING
                && (place.visit() == null || !place.visit().unresolvedSeasonalHours(place.openingHours(), f.date()))) return slot;
        if (!DayTiming.requiresDaylight(stop.place()) && DayTiming.timePreference(stop.place()) != TimePreference.DAYTIME) return slot;
        int darkAt = f.sunset() + OUTDOOR_AFTER_SUNSET;
        if (slot.start() + minimumOpenMinutes(stop, slot.end() - slot.start()) > darkAt) return null;
        return slot.end() > darkAt ? new Slot(slot.arrive(), slot.start(), darkAt, slot.leg()) : slot;
    }

    private static String whyNot(Frame f, DayOfWeek dow, PlaceCandidate prev, Stop stop, int t) {
        if (stop.window() != null && !stop.window().permitsDay(f.dayNumber())) return "지정한 방문일과 다름";
        PlaceCandidate c = stop.place();
        var unavailable = DayTiming.unavailable(c, f.date(), stop.reservation() != null);
        if (unavailable != null) return unavailable == com.shg.trip.shgtrip.domain.place.dto.VisitFacts.Unavailable.CLOSED ? CLOSED_DAY : unavailable.reason();
        if (prev != null && f.unreachableAt(f.routed(prev, c), t)) return NO_TRANSIT;
        if (prev != null && f.leg(prev, c) == null) return NO_ROUTE;
        Slot inDay = f.endIsHub() ? fitInDay(f, dow, prev, stop, t, null, false, 0) : null;
        if (inDay != null && inDay.end() > endLimit(f, c)) return DEPARTURE_TOO_SOON;
        if (stop.reservation() != null) return "예약 시각에 도착해 필요한 체류시간을 확보할 수 없음";
        if (stop.sunrise()) return f.sunrise() == null ? "일출 시각 미확인" : SUNRISE_PASSED;
        if (stop.evening() && !stop.meal() && f.sunset() == null) return "일몰 시각 미확인";
        if (stop.meal() && "lunch".equals(stop.slot())) return LUNCH_PASSED;
        if (!stop.evening() && !stop.protect() && isBridge(c)) return "낮에는 다리를 넣지 않음";
        if (TripCalendar.museumsClosed(f.country(), f.date()) && isMuseum(c)) {
            return HOLIDAY_CLOSED;
        }
        List<int[]> ranges = OpeningHoursText.rangesFor(DayTiming.openingHoursOn(c, f.date()), dow);
        if (ranges != null && ranges.isEmpty()) return CLOSED_DAY;
        if (stop.meal() && "morning".equals(stop.slot())) {
            return ranges == null ? BREAKFAST_HOURS_UNKNOWN : BREAKFAST_WINDOW_MISSED;
        }
        if (ranges != null && ranges.stream().anyMatch(r -> r[0] > t + MAX_OPENING_WAIT)) return LONG_OPENING_WAIT;
        if (ranges != null) return OUTSIDE_HOURS;
        if (stop.window() != null && stop.window().timed()) return "요청 시간에 배치할 수 없음";
        return AFTER_DARK;
    }

    /** 기존 요청을 이행하는 대안부터 검토한다. 일반 식당으로 바꾸면 끼니만 보존한다. */
    private static Stop eligibleAlternative(Frame f, DayOfWeek dow, PlaceCandidate prev, Stop stop, int t, Set<Long> used,
                                        Set<Long> excluded, TransportLeg override) {
        for (PlaceCandidate c : stop.alternatives() == null ? List.<PlaceCandidate>of() : stop.alternatives()) {
            if (c.placeId() != null && (used.contains(c.placeId()) || excluded.contains(c.placeId()))) continue;
            Stop alt = new Stop(c, stop.kind(), stop.slot(), List.of(), stop.protect(), null,
                    stop.durationLimit(), stop.reservation(), stop.requestedMinutes(), stop.window(), stop.preferredMinutes());
            if (fit(f, dow, prev, alt, t, override) != null) return alt;
        }
        PlaceCandidate plain = stop.plain();
        if (plain == null || plain.placeId() != null && (used.contains(plain.placeId())
                || excluded.contains(plain.placeId()))) return null;
        Stop alt = new Stop(plain, stop.kind(), stop.slot(), List.of(), false);
        return fit(f, dow, prev, alt, t, override) != null ? alt : null;
    }

    private static Stop pickSpare(Frame f, DayOfWeek dow, PlaceCandidate prev, int t, List<Stop> spares,
                                  Set<Long> used, List<PlaceCandidate> seen, int mustEndBy, TransportLeg override) {
        Stop best = null;
        double bestKm = Double.MAX_VALUE;
        for (Stop s : spares) {
            if (s.place().placeId() != null && used.contains(s.place().placeId())) continue;
            if (CandidateTraits.isLongHike(s.place()) || sameSpotAsAny(s.place(), seen)) continue;
            Slot slot = fit(f, dow, prev, s, t, override);
            if (slot == null || slot.end() > mustEndBy || slot.start() - slot.arrive() > MAX_OPENING_WAIT) continue;
            // 닫힌 관광지를 대신할 저녁 방문으로, 열었는지 모르는 일반 상점을 넣지 않는다.
            if (f.sunset() != null && slot.start() >= f.sunset() && CandidatePolicy.roleOf(s.place()) == CandidatePolicy.Role.SHOPPING
                    && OpeningHoursText.rangesFor(OpeningHoursText.onDate(s.place().openingHours(), f.date()), dow) == null) continue;
            double km = distanceKm(prev, s.place());
            if (best == null || km < bestKm) {
                bestKm = km;
                best = s;
            }
        }
        if (best != null) spares.remove(best);
        return best;
    }

    /** 끼니 칸 순서를 지키고, 같은 칸 안에서는 가까운 곳부터 돈다. */
    static List<Stop> ordered(List<Stop> stops, PlaceCandidate from) {
        List<Stop> sorted = new ArrayList<>(stops);
        sorted.sort(Comparator.comparingInt(DayBuilder::slotRank));
        List<Stop> out = new ArrayList<>();
        PlaceCandidate cursor = from;
        int i = 0;
        while (i < sorted.size()) {
            int slot = slotRank(sorted.get(i));
            List<Stop> group = new ArrayList<>();
            while (i < sorted.size() && slotRank(sorted.get(i)) == slot) {
                group.add(sorted.get(i++));
            }
            while (!group.isEmpty()) {
                PlaceCandidate c = cursor;
                Stop next = c == null ? group.get(0)
                        : group.stream().min(Comparator.comparingDouble(s -> distanceKm(c, s.place()))).orElseThrow();
                group.remove(next);
                out.add(next);
                cursor = next.place();
            }
        }
        return out;
    }

    private static int slotRank(Stop s) {
        return s.sunrise() ? -1 : s.slot() == null ? 2 : SLOT_ORDER.getOrDefault(s.slot(), 2);
    }

    static int minutesOf(Stop stop, double stayFactor) {
        if (stop.preferredMinutes() != null && !stop.meal() && !CandidateTraits.isLongHike(stop.place())
                && !CandidateTraits.isThemePark(stop.place())) {
            int preferred = Math.max(MIN_VISIT, Math.min(MAX_STAY, stop.preferredMinutes()));
            if (stop.durationLimit() != null) preferred = Math.min(preferred, stop.durationLimit());
            return stop.requestedMinutes() == null ? preferred : Math.max(preferred, stop.requestedMinutes());
        }
        if (stop.requestedMinutes() != null) {
            int requested = stop.requestedMinutes();
            if (stop.window() == null || stop.meal()) return requested;
            // 명시한 하한은 긴 관람을 줄이라는 뜻이 아니다.
            int normal = DayTiming.resolveVisitMinutes(stop.place());
            if (stop.durationLimit() != null) normal = Math.min(normal, stop.durationLimit());
            return Math.max(requested, normal);
        }
        if (stop.fullVisit() && !stop.meal()) return DayTiming.resolveVisitMinutes(stop.place());
        int minutes = switch (stop.kind() == null ? "" : stop.kind()) {
            case "meal" -> MEAL_MINUTES;
            case "cafe" -> CAFE_MINUTES;
            case "night" -> NIGHT_MINUTES;
            case "market", "shop" -> (int) Math.round(60 * stayFactor);
            default -> Math.max(45, Math.min(MAX_STAY,
                    (int) Math.round(Math.min(150, DayTiming.resolveVisitMinutes(stop.place())) * stayFactor)));
        };
        return stop.durationLimit() == null ? minutes : Math.min(minutes, stop.durationLimit());
    }

    /** 낮 관광 수. 페이스의 하루 관광 수는 저녁 일정(야경·야시장)을 따로 센다. */
    private static int sights(List<Stop> stops) {
        int n = 0;
        for (Stop s : stops) if (!s.meal() && !"cafe".equals(s.kind()) && !"checkIn".equals(s.kind()) && !s.evening()) n++;
        return n;
    }

    private static List<AlternativeData> alternativesOf(Stop stop) {
        if (stop.alternatives() == null) return List.of();
        return stop.alternatives().stream().limit(2).map(DayBuilder::alternativeOf).toList();
    }

    static AlternativeData alternativeOf(PlaceCandidate c) {
        CostEstimator.Estimate cost = CostEstimator.estimate(c);
        return new AlternativeData(c.name(), c.address(), CostEstimator.categoryForItinerary(c), c.region(), c.country(), null,
                cost.won(), c.placeId(), c.nameKo(), cost.basis());
    }

    /**
     * 이동수단마다 걷는 한계를 따로 둔다. 도보 여행자의 먼 구간을 차 속도로 잡으면 하루 도보가 비현실적으로 길어진다.
     *
     * @return 좌표가 없거나 하루 안에 오갈 거리가 아니면 null. 도시를 옮기는 구간은 {@link IntercityLegs}가 잰다
     */
    /**
     * 말한 지역 둘 사이를 차 없이 오가는 구간은 도시 간 이동으로 잰다. 시내 버스 속도로 재면 당일치기(삿포로에서 오타루)가
     * 실제의 두 배 가까이 걸린다. 도시 안 구역(스스키노)이 낀 구간은 시내 구간이다.
     */
    static TransportLeg layoutLeg(DraftItineraryPlanner.Layout layout, PlaceCandidate from, PlaceCandidate to,
                                  String mode, boolean slowWalk) {
        TransportLeg local = legOf(from, to, mode, slowWalk);
        if (local == null || !"BUS".equals(local.mode())) return local;
        double[] a = coordsOf(from);
        double[] b = coordsOf(to);
        Destination fromArea = layout.areaAt(a);
        Destination toArea = layout.areaAt(b);
        if (fromArea == null || toArea == null || fromArea.equals(toArea)
                || DraftRequestFactory.isDistrict(fromArea) || DraftRequestFactory.isDistrict(toArea)) return local;
        IntercityLegs.IntercityLeg between = IntercityLegs.legBetween(
                new TripCities.City(fromArea.name(), fromArea.nameKo(), fromArea.country(), a[0], a[1]),
                new TripCities.City(toArea.name(), toArea.nameKo(), toArea.country(), b[0], b[1]), mode);
        return between.minutes() >= local.durationMin() ? local
                : new TransportLeg(between.mode(), between.minutes(), local.distanceKm(), between.costWon());
    }

    static TransportLeg legOf(PlaceCandidate from, PlaceCandidate to, String transportPref, boolean slowWalk) {
        if (from == null || to == null) return null;
        boolean hubTransfer = PlaceCategoryConstants.isOverseasHub(from.country(), from.category())
                || PlaceCategoryConstants.isOverseasHub(to.country(), to.category());
        return legOf(coordsOf(from), coordsOf(to), hubTransfer, transportPref, slowWalk);
    }

    static TransportLeg legOf(double[] a, double[] b, boolean hubTransfer, String transportPref, boolean slowWalk) {
        if (a == null || b == null) return null;
        if (GeoUtils.haversine(a, b) > ScheduleTuning.maxLegKm(hubTransfer)) return null;
        double km = GeoUtils.haversine(a, b) * GeoUtils.ROAD_DISTANCE_FACTOR;
        String pref = transportPref == null ? "any" : transportPref;
        double walkLimit = switch (pref) {
            case "walk" -> slowWalk ? SLOW_WALK_KM : 2.0;
            case "car", "taxi" -> 0.8;
            default -> slowWalk ? SLOW_WALK_KM : 1.2;
        };
        BigDecimal distance = BigDecimal.valueOf(km).setScale(2, RoundingMode.HALF_UP);
        if (km <= walkLimit) {
            return new TransportLeg("WALK", Math.max(3, (int) Math.ceil(km * 15)), distance, BigDecimal.ZERO);
        }
        if ("car".equals(pref)) {
            double hours = km <= 20 ? km / 35 : 20.0 / 35 + (km - 20) / 70;
            return new TransportLeg("CAR", (int) Math.ceil(10 + hours * 60), distance,
                    BigDecimal.valueOf(Math.round(km * 300)));
        }
        if ("taxi".equals(pref) || "any".equals(pref) && km <= TAXI_KM) return taxiLeg(km, distance);
        return busLeg(km, distance);
    }

    /** 도로 km로 낸 시내 대중교통 구간 추정. 먼 구간은 정류장이 드문 급행·간선이라 시내 구간보다 빠르다. */
    static TransportLeg busLeg(double km, BigDecimal shownKm) {
        double hours = km <= BUS_CITY_KM ? km / 20 : BUS_CITY_KM / 20 + (km - BUS_CITY_KM) / 35;
        int minutes = (int) Math.ceil(12 + hours * 60);
        return new TransportLeg("BUS", minutes, shownKm, BigDecimal.valueOf(1500));
    }

    /** 도로 km로 낸 택시 구간 추정. */
    static TransportLeg taxiLeg(BigDecimal roadKm) {
        return taxiLeg(roadKm == null ? 0 : roadKm.doubleValue(), roadKm);
    }

    private static TransportLeg taxiLeg(double km, BigDecimal shownKm) {
        return new TransportLeg("TAXI", (int) Math.ceil(5 + km / 25 * 60), shownKm,
                BigDecimal.valueOf(4800 + Math.round(Math.max(0, km - 1.6) * 800)));
    }

    static int closesAt(LocalDate date) {
        int m = date.getMonthValue();
        return m >= 11 || m <= 2 ? WINTER_CLOSES : CLOSES;
    }

    /** 밤 일정이 시작하는 가장 이른 시각. 해가 가장 일찍 지는 겨울에도 이 전에 닫는 곳은 저녁에 갈 수 없다. */
    static final int EVENING_FROM = 18 * 60;

    /** 영업시간이 모든 날 저녁 전에 닫는 곳. 영업시간을 모르는 박물관·궁도 평소 닫는 시각을 따른다. */
    static boolean closedInEvening(PlaceCandidate c) {
        String hours = DayTiming.openingHoursOf(c);
        boolean known = false;
        for (DayOfWeek dow : DayOfWeek.values()) {
            List<int[]> ranges = OpeningHoursText.rangesFor(hours, dow);
            if (ranges == null) continue;
            known = true;
            if (ranges.stream().anyMatch(r -> r[1] > EVENING_FROM)) return false;
        }
        return known || isMuseumOrPalace(c);
    }

    static boolean isMuseumOrPalace(PlaceCandidate c) {
        String name = java.util.Objects.toString(c.displayName(), "");
        return isMuseum(c) || name.endsWith("궁") || name.contains("궁 (") || name.contains("고궁") || name.contains("향교")
                || name.contains("서원");
    }

    /** 다리는 야경으로만 본다. 낮에 다리를 관광지로 한 시간 넘게 두면 볼 것이 없다. */
    static boolean isBridge(PlaceCandidate c) {
        String name = java.util.Objects.toString(c.displayName(), "");
        String category = c.category() == null ? "" : c.category().toLowerCase(java.util.Locale.ROOT);
        return name.endsWith("대교") || category.contains("bridge");
    }

    /** 이름만 다른 같은 장소(첨성대/경주 첨성대, 경포호/경포호(철새도래지)). */
    static boolean sameSpotAsAny(PlaceCandidate c, List<PlaceCandidate> seen) {
        return sameSpotAsAny(c, seen, false);
    }

    private static boolean sameSpotAsAny(PlaceCandidate c, List<PlaceCandidate> seen, boolean planned) {
        String k = PlaceNames.exactKey(c.displayName());
        for (PlaceCandidate s : seen) {
            if (c.placeId() != null && c.placeId().equals(s.placeId())) return true;
            if (distanceKm(c, s) > SAME_SPOT_KM) continue;
            if (CandidatePolicy.roleOf(s) == CandidatePolicy.Role.MEAL) continue;
            String o = PlaceNames.exactKey(s.displayName());
            if (planned && differentVisits(c, s, k, o)) continue;
            if (distanceKm(c, s) <= SAME_GROUNDS_KM) return true;
            if (k.isEmpty() || o.isEmpty()) continue;
            if (k.contains(o) || o.contains(k) || (k.length() >= 2 && o.length() >= 2 && k.substring(0, 2).equals(o.substring(0, 2)))) {
                return true;
            }
        }
        return false;
    }

    /** 같은 ID, 별칭·지점명, 분류가 모호한 장소는 기존 중복 방지를 유지한다. */
    private static boolean differentVisits(PlaceCandidate a, PlaceCandidate b, String ka, String kb) {
        if (a.placeId() == null || b.placeId() == null || ka.contains(kb) || kb.contains(ka)
                || !CandidatePolicy.roleOf(a).isVisit() || !CandidatePolicy.roleOf(b).isVisit()) return false;
        String left = PlaceNames.bareKey(a.name());
        String right = PlaceNames.bareKey(b.name());
        if (left.contains(right) || right.contains(left)) return false;
        String first = PlaceCategoryConstants.leafCategory(a.category());
        String second = PlaceCategoryConstants.leafCategory(b.category());
        if (PlaceCategoryConstants.isGenericLeaf(first) || PlaceCategoryConstants.isGenericLeaf(second)) return false;
        return isMuseum(a) != isMuseum(b) && !first.equals(second)
                && (PlaceCategoryConstants.isDaytimeSubType(first) || PlaceCategoryConstants.isDaytimeSubType(second)
                || Set.of("viewpoint", "tower").contains(first) || Set.of("viewpoint", "tower").contains(second));
    }

    /** 명절 당일 휴관이 흔한 박물관·미술관·과학관·기념관. */
    static boolean isMuseum(PlaceCandidate c) {
        String category = c.category() == null ? "" : c.category().toLowerCase(java.util.Locale.ROOT);
        String name = java.util.Objects.toString(c.displayName(), "");
        return category.contains("museum") || category.contains("gallery")
                || name.contains("박물관") || name.contains("미술관") || name.contains("과학관") || name.contains("기념관");
    }

    /** 좌표를 모르면 아주 먼 곳으로 본다. 0으로 보면 좌표 없는 곳이 아무 곳과 같은 자리가 된다. */
    static double distanceKm(PlaceCandidate a, PlaceCandidate b) {
        double[] x = coordsOf(a);
        double[] y = coordsOf(b);
        return x == null || y == null ? Double.MAX_VALUE : GeoUtils.haversine(x, y);
    }
}
