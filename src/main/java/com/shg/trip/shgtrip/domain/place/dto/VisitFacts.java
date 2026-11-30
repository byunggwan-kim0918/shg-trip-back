package com.shg.trip.shgtrip.domain.place.dto;

import java.time.DayOfWeek;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

/**
 * 장소 웹 사실(place_fact_claims) 중 일정 짜기·비용·화면에 쓰는 값. 필드마다 출처 수준이 가장 높은 값 하나다.
 * 값이 없는 필드는 null이고, 미확인을 0이나 "휴무 없음"으로 바꾸지 않는다.
 *
 * @param admission          입장료. null이면 미확인이다
 * @param lastEntryMinute    마지막 입장(자정부터 분). null이면 미확인이다
 * @param closedDays         정기 휴무 요일. null이면 미확인, 빈 집합이면 정기 휴무가 없다고 적힌 것이다
 * @param closedDaysStatus   휴무 요일의 확인 수준. closedDays가 null이면 null
 * @param irregularClosure   부정기 휴무가 있다고 적혀 있다
 * @param mealWon            한 사람 한 끼 추정(원). 메뉴 가격·가격대에서 만든 추정값이다
 * @param reservationRequired 예약이 필요하다고 적혀 있다. null이면 모른다
 * @param sources            값을 고른 출처(필드·수준·주소·관측 시각)
 */
public record VisitFacts(
        Fee admission,
        Integer lastEntryMinute,
        Status lastEntryStatus,
        Set<DayOfWeek> closedDays,
        Status closedDaysStatus,
        boolean irregularClosure,
        Integer mealWon,
        Boolean reservationRequired,
        List<Source> sources
) {

    /** 확인값은 공식·관광기관·공개 데이터 출처의 낡지 않은 값이다. 그 밖의 출처나 낡은 값은 추정값이다. */
    public enum Status { CONFIRMED, ESTIMATED }

    /** @param won 원화(100원 단위). 0은 무료다 */
    public record Fee(int won, Status status) {
        public boolean free() {
            return won == 0;
        }
    }

    public record Source(String field, String kind, String ref, OffsetDateTime observedAt, Status status) {
    }

    public VisitFacts {
        closedDays = closedDays == null ? null : Set.copyOf(closedDays);
        sources = sources == null ? List.of() : List.copyOf(sources);
    }

    public static final VisitFacts NONE = new VisitFacts(null, null, null, null, null, false, null, null, List.of());

    /** 일정 짜기·검사가 지켜야 하는 마지막 입장. 추정값은 화면 안내로만 쓴다. */
    public Integer confirmedLastEntry() {
        return lastEntryStatus == Status.CONFIRMED ? lastEntryMinute : null;
    }

    public boolean confirmedClosedDays() {
        return closedDays != null && closedDaysStatus == Status.CONFIRMED;
    }
}
