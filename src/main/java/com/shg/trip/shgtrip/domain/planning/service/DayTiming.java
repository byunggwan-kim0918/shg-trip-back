package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.place.repository.PlaceFactsReader;
import com.shg.trip.shgtrip.domain.planning.dto.AlternativeData;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceData;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import lombok.extern.slf4j.Slf4j;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.*;

import static com.shg.trip.shgtrip.domain.planning.service.CandidateGeo.coordsOf;
import static com.shg.trip.shgtrip.domain.planning.service.CandidateTraits.isHikeOfAtLeast;
import static com.shg.trip.shgtrip.domain.planning.service.CandidateTraits.isLongHike;
import static com.shg.trip.shgtrip.domain.planning.service.CandidateTraits.subTypeOf;
import static com.shg.trip.shgtrip.domain.planning.service.ScheduleTimes.formatMinutes;
import static com.shg.trip.shgtrip.domain.planning.service.ScheduleTuning.*;

/** 하루 안의 시각 계산과 스텝 조립(이동 구간, 체류 시간, 시간대 선호, 시간대 예산, 영업시간). */
@Slf4j
final class DayTiming {

    private DayTiming() {
    }

    /**
     * 그 요일이 휴무인지. 고신뢰 신호("휴무"/"closed")에만 true이고 데이터 없음·요일 미매칭·판독 실패는 false(열림 가정).
     *
     * <p>여는/닫는 시각 판정과 같은 파서({@link OpeningHoursText})를 써야 "휴무는 아닌데 그 시각엔 닫혀 있다"를 일관되게 판단한다.
     */
    static VisitFacts.Unavailable unavailable(
            PlaceCandidate candidate, LocalDate date, boolean booked) {
        return candidate.visit() == null ? null : candidate.visit().unavailableOn(date, booked);
    }

    static boolean isClosedOnDay(String openingHours, java.time.DayOfWeek dow) {
        return OpeningHoursText.isClosedOnDay(openingHours, dow);
    }

    /**
     * {@code [startMin, endMin]} 동안 영업하는지. 요일을 모르거나 판독할 수 없으면 true(열림 가정).
     *
     * <p>{@link #isClosedOnDay}가 요일 단위라면 이쪽은 <b>시각 단위</b>다. 늦게 여는 식당이 점심에 배정되는 것은 요일 판정으로 걸리지 않는다.
     */
    static boolean isOpenDuring(PlaceCandidate c, LocalDate date, int startMin, int endMin) {
        if (c == null || date == null) return true;
        return OpeningHoursText.isOpenDuring(openingHoursOn(c, date), date.getDayOfWeek(), startMin, endMin);
    }

    /**
     * 하루 확정과 검사가 보는 영업시간. 백화점·쇼핑몰·아울렛은 영업시간이 거의 비어 있어 이 업종의 흔한 시간으로 본다.
     */
    static String openingHoursOf(PlaceCandidate c) {
        return openingHoursOn(c, null);
    }

    static String openingHoursOn(PlaceCandidate c, LocalDate date) {
        return openingHoursOn(c.name(), c.category(), c.openingHours(), c.visit(), date);
    }

    static String openingHoursOn(String name, String category, String stored, VisitFacts facts, LocalDate date) {
        String hours = OpeningHoursText.onDate(openingHoursOf(name, category,
                facts == null ? stored : facts.regularHours(stored)), date);
        var window = facts == null ? null : facts.seasonalHoursOn(date);
        if (window == null) return hours;
        if (facts.confirmedClosedDays() && facts.closedDays().contains(date.getDayOfWeek())) {
            return OpeningHoursText.withClosedDays(null, facts.closedDays());
        }
        if (OpeningHoursText.isClosedOnDay(hours, date.getDayOfWeek())) return hours;
        String close = window.closes() == 24 * 60 ? "24:00" : ScheduleTimes.formatMinutes(window.closes());
        return date.getDayOfWeek().name() + ": " + ScheduleTimes.formatMinutes(window.opens()) + " ~ " + close;
    }

    /** 업종 기본 시간은 배치에만 사용한다. 방문 시각 확인에는 출처에 있는 시간만 쓴다. */
    static String statedHoursOn(String name, String category, String stored, VisitFacts facts, LocalDate date) {
        if (facts == null || facts.seasonalHoursOn(date) == null) {
            if (facts != null && facts.weeklyHoursStatus(stored) == VisitFacts.Status.ESTIMATED) return null;
            String regular = facts == null ? stored : facts.regularHours(stored);
            if (regular == null || regular.isBlank()) return null;
        }
        return openingHoursOn(name, category, stored, facts, date);
    }

    /** 짓기·검사·대안 미리보기·대화가 같은 영업시간을 봐야 한 곳만 영업 밖으로 판정하지 않는다. */
    static String openingHoursOf(String name, String category, String hours) {
        if (isOpenBeach(name, category)) return null;
        if (hours != null && !hours.isBlank()) return hours;
        String lower = category == null ? "" : category.toLowerCase(java.util.Locale.ROOT);
        return RETAIL_COMPLEX.stream().anyMatch(lower::contains) ? ScheduleTuning.RETAIL_COMPLEX_HOURS : hours;
    }

    private static final List<String> RETAIL_COMPLEX = List.of("department store", "shopping mall", "outlet");
    /** 문을 여닫지 않는 야외 장소. 영업시간이 없는 것이 확인하지 못한 것이 아니다. */
    private static final List<String> OPEN_SPACES = List.of("beach", "park", "plaza", "street", "bridge",
            "scenic lookout", "mountain", "trail", "lake", "river", "island", "neighborhood", "harbor", "canal");

    /** 영업시간도 휴무 요일도 모르는 곳. 열려 있다고 보고 지었지만 확인한 것이 아니다. */
    static boolean hoursUnknown(PlaceCandidate c, PlaceFactsReader.PlaceFact fact, LocalDate date) {
        if (c == null) return false;
        if (fact != null) c = c.withVisit(fact.visit());
        if (c.visit() != null && c.visit().seasonalHoursOn(date) != null) return false;
        if (estimatedCorrection(c, fact)) return true;
        // 다른 요일의 영업이나 정기 휴무만으로 방문일의 개점·폐점을 알 수 없다.
        String hours = statedHoursOn(c.name(), c.category(), c.openingHours(), c.visit(), date);
        if (date != null && OpeningHoursText.rangesFor(hours, date.getDayOfWeek()) != null) {
            return false;
        }
        return !isOpenSpace(c.name(), c.category());
    }

    static boolean estimatedCorrection(PlaceCandidate c, PlaceFactsReader.PlaceFact fact) {
        var facts = fact == null ? c.visit() : fact.visit();
        return facts != null && facts.weeklyHoursStatus(c.openingHours()) == VisitFacts.Status.ESTIMATED;
    }

    /**
     * 그날 지켜야 하는 마지막 입장(자정부터 분). 확인된 값만 쓰고, 그날 영업이 마지막 입장보다 늦게 시작하면
     * 두 사실이 서로 맞지 않아(행사 시간을 정기 영업으로 읽은 경우 등) 쓰지 않는다.
     */
    static Integer lastEntryOn(PlaceCandidate c, LocalDate date) {
        if (c == null || date == null || c.visit() == null
                || (c.visit().confirmedLastEntry() == null && c.visit().lastEntryBeforeClose() == null)) return null;
        String hours = statedHoursOn(c.name(), c.category(), c.openingHours(), c.visit(), date);
        return admissionCutoff(c.visit(), hours, date.getDayOfWeek());
    }

    static Integer admissionCutoff(VisitFacts facts, String openingHours, DayOfWeek dow) {
        Integer lastEntry = facts == null ? null : facts.confirmedLastEntry();
        if (lastEntry == null && (facts == null || facts.lastEntryBeforeClose() == null)) return null;
        List<int[]> ranges = OpeningHoursText.rangesFor(openingHours, dow);
        if (lastEntry != null) {
            if (ranges != null && !ranges.isEmpty() && ranges.stream().allMatch(r -> r[0] >= lastEntry)) return null;
            return lastEntry;
        }
        // 중간 휴게시간이 아니라 방문일의 마지막 영업 구간을 기준으로 한다.
        if (ranges == null || ranges.isEmpty()) return null;
        int close = ranges.stream().mapToInt(r -> r[1]).max().orElseThrow();
        return close - facts.lastEntryBeforeClose();
    }

    static String mealPeriod(int start, List<int[]> windows) {
        if (windows != null) {
            for (int[] window : windows) {
                if (start < window[0] || start >= window[1]) continue;
                boolean lunch = window[0] <= LUNCH_END && window[1] > LUNCH_START;
                boolean dinner = window[0] <= DINNER_END && window[1] > DINNER_START;
                if (lunch != dinner) return lunch ? "lunch" : "dinner";
            }
        }
        if (InvariantChecker.inMealWindow(start, LUNCH_START, LUNCH_END)) return "lunch";
        if (InvariantChecker.inMealWindow(start, DINNER_START, DINNER_END)) return "dinner";
        return "";
    }

    /** 저장·편집은 초안의 끼니 칸이 사라지므로 실제 도착 시각과 영업 구간을 쓴다. */
    static Integer orderCutoff(VisitFacts facts, DayOfWeek day, int at, List<int[]> windows) {
        if (facts == null || facts.lastOrders().isEmpty()) return null;
        String period = mealPeriod(at, windows);
        if (period.isEmpty() && at >= DayBuilder.LUNCH_EARLIEST
                && at <= DayBuilder.LUNCH_LATEST_START + DayBuilder.LUNCH_GRACE) period = "lunch";
        if (period.isEmpty() && at >= DayBuilder.DINNER_EARLIEST) period = "dinner";
        return facts.lastOrderOn(period, day);
    }

    /** 문을 여닫지 않고 입장료가 없는 야외 장소(해변·공원·거리 등). */
    static boolean isOpenSpace(String name, String category) {
        String lower = category == null ? "" : category.toLowerCase(java.util.Locale.ROOT);
        return isOpenBeach(name, category) || OPEN_SPACES.stream().anyMatch(lower::contains);
    }

    /** 해수욕장의 공식 이용시간은 입수 개장 시간이라 해변에 드나드는 시간이 아니다. */
    private static boolean isOpenBeach(String placeName, String placeCategory) {
        String name = java.util.Objects.toString(placeName, "");
        String category = placeCategory == null ? "" : placeCategory.toLowerCase(java.util.Locale.ROOT);
        return category.contains("beach") || name.endsWith("해수욕장") || name.endsWith("해변");
    }

    static StepData buildStep(DayState day, PlaceCandidate cand, int startMin, int endMin,
                              TransportLeg leg, List<AlternativeData> alternatives) {
        CostEstimator.Estimate cost = CostEstimator.estimate(cand);
        return new StepData(
                0, // stepOrder는 호출부에서 전체 재번호
                day.dayNumber,
                formatMinutes(startMin),
                formatMinutes(endMin),
                toPlaceData(cand),
                alternatives,
                leg != null ? leg.mode() : null,
                leg != null ? leg.durationMin() : null,
                leg != null ? leg.distanceKm() : null,
                leg != null ? leg.cost() : null,
                null, // notes(story)는 비동기 Haiku 단계에서 채움
                cost.won(),
                leg != null ? leg.route() : null,
                cost.basis()
        );
    }

    /**
     * 관광 스텝 체류시간(분). 권장 체류시간이 있으면 30~180(긴 등산은 코스 소요시간, 테마파크는
     * THEME_PARK_MAX_MINUTES)으로 클램프하고,
     * 없으면 {@link PlaceCategoryConstants#heuristicVisitMinutes}를 쓴다. 일괄 90분이면 등산형 오름과 해변 산책이 구분되지 않는다.
     */
    static int resolveVisitMinutes(PlaceCandidate cand) {
        if (cand == null) return DEFAULT_VISIT_MINUTES;
        Integer recommended = cand.recommendedDurationMinutes();
        if (recommended != null && recommended > 0) {
            int max = isLongHike(cand) ? 24 * 60
                    : CandidateTraits.isThemePark(cand) ? THEME_PARK_MAX_MINUTES : 180;
            return Math.max(30, Math.min(max, recommended));
        }
        return PlaceCategoryConstants.heuristicVisitMinutes(cand.name(), cand.category());
    }

    /**
     * 장소의 적합 시간대. 요청 의도 > recommended_time_slots > 카테고리 휴리스틱(야외 관광지=주간, Bar=저녁) 순으로 판정한다.
     */
    static boolean requiresDaylight(PlaceCandidate c) {
        String category = Objects.toString(c.category(), "").toLowerCase(java.util.Locale.ROOT);
        return category.endsWith("beach") || category.endsWith("hiking trail") || category.endsWith("waterfall");
    }

    static TimePreference timePreference(PlaceCandidate c) {
        if (c == null) return TimePreference.FLEXIBLE;
        // "야경" 요청의 전망대는 낮 명소가 아니라 요청 의도가 데이터·지형 판정보다 우선한다.
        if ("evening".equals(c.intentTime())) return TimePreference.EVENING;
        if ("morning".equals(c.intentTime())) return TimePreference.MORNING_ONLY;
        if (isHikeOfAtLeast(c, ScheduleTuning.MORNING_ONLY_HIKE_MIN_MINUTES)) return TimePreference.MORNING_ONLY;
        List<String> slots = c.recommendedTimeSlots();
        if (slots != null && !slots.isEmpty()) {
            boolean evening = slots.stream().anyMatch(s ->
                    containsAny(s, "저녁", "밤", "야간", "심야", "evening", "night"));
            boolean daytime = slots.stream().anyMatch(s ->
                    containsAny(s, "아침", "오전", "오후", "낮", "주간", "morning", "afternoon", "daytime"));
            // 데이터가 저녁 전용/주간 전용이라고 명시할 때만 따른다. 그래야 야간 조명 명소가 지형 판정에 눌려 낮으로 가지 않는다.
            if (evening && !daytime) return TimePreference.EVENING;
            if (daytime && !evening) return TimePreference.DAYTIME;
            // 섞여 있으면 지형 판정으로 넘긴다. enrich가 시간대를 느슨하게 나열해 FLEXIBLE로 두면 해변이 저녁 버킷에 들어간다.
        }
        if (PlaceCategoryConstants.isBar(c.category())) return TimePreference.EVENING;
        if (PlaceCategoryConstants.isDaytimeOutdoor(c.category())) return TimePreference.DAYTIME;
        // 총칭 리프 카테고리로는 못 거르는 야외 장소(해변·오름·공원)를 세부 유형으로 판정한다.
        if (PlaceCategoryConstants.isDaytimeSubType(subTypeOf(c))) return TimePreference.DAYTIME;
        // 시간대 데이터가 없는 야외·유적 명소를 FLEXIBLE로 두면 저녁 식사 뒤 사적지 방문이 생겨 낮으로 본다.
        // 실내 문화시설은 저녁에도 가므로 그대로 두고, 야경 명소는 위의 보강 데이터로 판정된다.
        if ((slots == null || slots.isEmpty()) && c.category() != null
                && c.category().toLowerCase().contains("landmarks and outdoors")) {
            return TimePreference.DAYTIME;
        }
        return TimePreference.FLEXIBLE;
    }

    private static boolean containsAny(String s, String... keywords) {
        if (s == null) return false;
        String lower = s.toLowerCase();
        for (String k : keywords) {
            if (lower.contains(k)) return true;
        }
        return false;
    }

    private static PlaceData toPlaceData(PlaceCandidate c) {
        // subRegion/description은 저장에 쓰이지 않고 story 생성(Haiku) 컨텍스트로만 전달된다.
        return new PlaceData(c.name(), c.address(), CostEstimator.categoryForItinerary(c), c.region(), c.country(),
                c.subRegion(), c.description(), c.placeId(), c.nameKo());
    }
}
