package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.place.entity.Place;

import java.time.LocalDate;

/**
 * 저장된 일정의 한 스텝 자리에 장소를 넣었을 때 그 날짜·시각에 영업하는지. 생성 때와 같은 영업시간 판독을 쓰고,
 * 판정 규칙처럼 숙소·교통 거점의 영업시간은 보지 않는다.
 */
public final class OpeningCheck {

    private OpeningCheck() {
    }

    /** @return 영업시간이나 날짜·시각을 모르거나 숙소·교통 거점이면 null */
    public static Boolean openDuring(Place place, LocalDate date, String startTime, String endTime) {
        return openDuring(place, null, date, startTime, endTime);
    }

    public static Boolean openDuring(Place place, VisitFacts facts, LocalDate date, String startTime, String endTime) {
        Integer start = ScheduleTimes.toMinutesOrNull(startTime);
        Integer end = ScheduleTimes.toMinutesOrNull(endTime);
        if (!keepsHours(place) || date == null || start == null || end == null) return null;
        if (facts != null && confirmedClosed(facts, date)) return false;
        var day = date.getDayOfWeek();
        String hours = hoursOf(place, facts, date);
        var windows = OpeningHoursText.rangesFor(hours, day);
        Integer entry = DayTiming.admissionCutoff(facts, hours, day);
        Integer order = DayTiming.orderCutoff(facts, day, start, windows);
        if ((entry != null && start > entry) || (order != null && start > order)) return false;
        if (windows == null || facts != null && facts.unresolvedSeasonalHours(place.getOpeningHours(), date)) return null;
        return OpeningHoursText.isOpenDuring(hours, day, start, end);
    }

    public static boolean closedOn(Place place, LocalDate date) {
        return closedOn(place, null, date);
    }

    public static boolean closedOn(Place place, VisitFacts facts, LocalDate date) {
        if (!keepsHours(place) || date == null) return false;
        if (facts != null) {
            if (confirmedClosed(facts, date)) return true;
            if (facts.unresolvedSeasonalHours(place.getOpeningHours(), date)) return false;
        }
        return OpeningHoursText.isClosedOnDay(hoursOf(place, facts, date), date.getDayOfWeek());
    }

    private static String hoursOf(Place place, VisitFacts facts, LocalDate date) {
        return DayTiming.statedHoursOn(place.getName(), place.getCategory(), place.getOpeningHours(), facts, date);
    }

    private static boolean confirmedClosed(VisitFacts facts, LocalDate date) {
        return facts.closedOn(date) || facts.confirmedClosedDays() && facts.closedDays().contains(date.getDayOfWeek());
    }

    private static boolean keepsHours(Place place) {
        if (place == null) return false;
        CandidatePolicy.Role role = CandidatePolicy.roleOf(SavedItineraryFacts.candidateOf(place));
        return role != CandidatePolicy.Role.LODGING && role != CandidatePolicy.Role.TRANSIT;
    }
}
