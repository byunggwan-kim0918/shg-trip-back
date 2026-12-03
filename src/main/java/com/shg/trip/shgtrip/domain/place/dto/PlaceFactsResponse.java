package com.shg.trip.shgtrip.domain.place.dto;

import java.time.DayOfWeek;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 화면에 보이는 장소 사실. status는 CONFIRMED(공식·관광기관·공개 데이터)와 ESTIMATED(참고 출처·낡은 값)뿐이고,
 * 값이 없는 필드는 null이라 화면이 "미확인"으로 적는다.
 *
 * @param lastEntry  마지막 입장 "HH:mm"
 * @param closedDays 정기 휴무 요일(MONDAY…). 빈 목록은 "정기 휴무 없음"이 적힌 것이다
 * @param mealWon    한 사람 한 끼 추정(원)
 * @param sources    값을 가져온 출처. url은 웹 주소일 때만 있다
 */
public record PlaceFactsResponse(
        Admission admission,
        String lastEntry,
        String lastEntryStatus,
        List<DayOfWeek> closedDays,
        String closedDaysStatus,
        boolean irregularClosure,
        Integer mealWon,
        Boolean reservationRequired,
        Boolean regularMeal,
        List<Source> sources
) {

    public record Admission(int won, boolean free, String status) {
    }

    public record Source(String field, String kind, String url, OffsetDateTime observedAt, String status) {
    }

    /** 화면에 보일 사실이 하나도 없으면 null이라 응답에서 빠진다. 메뉴 글은 요청 음식 판정에만 쓰고 보이지 않는다. */
    public static PlaceFactsResponse of(VisitFacts f) {
        if (f == null || f.sources().isEmpty()) return null;
        return new PlaceFactsResponse(
                f.admission() == null ? null
                        : new Admission(f.admission().won(), f.admission().free(), f.admission().status().name()),
                f.lastEntryMinute() == null ? null
                        : String.format("%02d:%02d", f.lastEntryMinute() / 60, f.lastEntryMinute() % 60),
                f.lastEntryStatus() == null ? null : f.lastEntryStatus().name(),
                f.closedDays() == null ? null : f.closedDays().stream().sorted().toList(),
                f.closedDaysStatus() == null ? null : f.closedDaysStatus().name(),
                f.irregularClosure(),
                f.mealWon(),
                f.reservationRequired(),
                f.regularMeal(),
                f.sources().stream().map(s -> new Source(s.field(), s.kind(), webUrl(s.ref()), s.observedAt(),
                        s.status().name())).toList());
    }

    /** 내부 원천 표시(테이블 이름·원천 id)는 화면에 링크로 내보내지 않는다. */
    private static String webUrl(String ref) {
        return ref != null && (ref.startsWith("https://") || ref.startsWith("http://")) ? ref : null;
    }
}
