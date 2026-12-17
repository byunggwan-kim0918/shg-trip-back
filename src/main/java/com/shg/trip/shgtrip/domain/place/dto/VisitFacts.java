package com.shg.trip.shgtrip.domain.place.dto;

import com.shg.trip.shgtrip.domain.place.name.PlaceNames;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

/**
 * 장소 웹 사실(place_fact_claims) 중 일정 짜기·비용·화면에 쓰는 값. 필드마다 출처 수준이 가장 높은 값 하나다.
 * 값이 없는 필드는 null이고, 미확인을 0이나 "휴무 없음"으로 바꾸지 않는다.
 *
 * @param admission          입장료. null이면 미확인이다
 * @param lastOrders        끼니별로 확인된 주문 마감과 제외 요일
 * @param lastEntryBeforeClose 확인된 폐점 기준 입장 마감 여유(분). 방문일의 폐점 시각이 있을 때만 사용한다
 * @param lastEntryMinute    마지막 입장(자정부터 분). null이면 미확인이다
 * @param closedDays         정기 휴무 요일. null이면 미확인, 빈 집합이면 정기 휴무가 없다고 적힌 것이다
 * @param closedDaysStatus   휴무 요일의 확인 수준. closedDays가 null이면 null
 * @param irregularClosure   부정기 휴무가 있다고 적혀 있다
 * @param mealWon            한 사람 한 끼 추정(원). 메뉴 가격·가격대에서 만든 추정값이다
 * @param reservationRequired 예약이 필요하다고 적혀 있다. null이면 모른다
 * @param sources            값을 고른 출처(필드·수준·주소·관측 시각)
 * @param dishes             식당이 내는 음식을 적은 글(메뉴 이름·공식 소개). 요청 음식 판정에만 쓴다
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
        List<Source> sources,
        List<String> dishes,
        List<Closure> closures,
        HoursCorrection hoursCorrection,
        List<SeasonalHours> seasonalHours,
        Boolean regularMeal,
        Set<String> disputedWeeklyHours,
        List<ServiceDish> serviceDishes,
        AccessTicket accessTicket,
        List<AvailabilityBlock> availabilityBlocks,
        List<LastOrder> lastOrders,
        Integer lastEntryBeforeClose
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

    public record Closure(LocalDate from, LocalDate through) {
        public boolean includes(LocalDate date) {
            return date != null && !date.isBefore(from) && !date.isAfter(through);
        }
    }

    public enum Unavailable {
        CLOSED("공지된 휴무 기간"), PERMANENTLY_CLOSED("영업 종료"),
        OUT_OF_SEASON("운영 기간 밖"), RESTRICTED_ACCESS("일반 여행객 출입 제한"),
        NOT_LODGING("숙박할 수 없는 시설"), BOOKING_UNAVAILABLE("해당 날짜 예약·입장 불가");

        private final String reason;

        Unavailable(String reason) {
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }
    }

    public record AvailabilityBlock(Unavailable cause, LocalDate from, LocalDate through, Set<Integer> operatingMonths) {
        public AvailabilityBlock {
            operatingMonths = operatingMonths == null ? Set.of() : Set.copyOf(operatingMonths);
        }

        boolean applies(LocalDate date) {
            return (date == null ? from == null && through == null && operatingMonths.isEmpty()
                    : (from == null || !date.isBefore(from)) && (through == null || !date.isAfter(through))
                            && !operatingMonths.contains(date.getMonthValue()));
        }
    }

    public record HoursCorrection(Set<String> temporary, String regular, Status status) {
        public HoursCorrection {
            temporary = Set.copyOf(temporary);
        }
    }

    public record HoursWindow(int opens, int closes) {}

    /** 대표 방문 구역에 적용되는 반복 월별 현지 시각이다. 개별 시설의 시간은 합치지 않는다. */
    public record SeasonalHours(Set<Integer> months, HoursWindow window, String scope, Set<String> terms,
                                boolean selected) {
        public SeasonalHours {
            months = Set.copyOf(months);
            terms = terms == null ? Set.of() : Set.copyOf(terms);
        }
        public SeasonalHours(Set<Integer> months, HoursWindow window) {
            this(months, window, "", Set.of(), true);
        }
    }

    public VisitFacts forExperiences(List<String> experiences) {
        if (experiences.isEmpty() || seasonalHours.stream().noneMatch(h -> !h.terms().isEmpty())) return this;
        var windows = seasonalHours.stream().map(h -> {
            boolean chosen = experiences.stream().anyMatch(text -> h.terms().stream().anyMatch(term ->
                    PlaceNames.mentions(text, term)));
            return chosen ? new SeasonalHours(h.months(), h.window(), h.scope(), h.terms(), true) : h;
        }).toList();
        return new VisitFacts(admission, lastEntryMinute, lastEntryStatus, closedDays, closedDaysStatus,
                irregularClosure, mealWon, reservationRequired, sources, dishes, closures, hoursCorrection,
                windows, regularMeal, disputedWeeklyHours, serviceDishes, accessTicket, availabilityBlocks,
                lastOrders, lastEntryBeforeClose);
    }

    public HoursWindow seasonalHoursOn(LocalDate date) {
        if (date == null || seasonalHours.isEmpty()) return null;
        var byScope = new java.util.HashMap<String, HoursWindow>();
        int opens = 0, closes = 24 * 60;
        for (var hours : seasonalHours) {
            if (!hours.selected() || !hours.months().contains(date.getMonthValue())) continue;
            var existing = byScope.putIfAbsent(hours.scope(), hours.window());
            if (existing != null && !existing.equals(hours.window())) return null;
            opens = Math.max(opens, hours.window().opens());
            closes = Math.min(closes, hours.window().closes());
        }
        return !byScope.isEmpty() && opens < closes ? new HoursWindow(opens, closes) : null;
    }

    public String regularHours(String stored) {
        return replacesHours(stored) ? hoursCorrection.regular() : stored;
    }

    public boolean replacesHours(String stored) {
        return stored != null && hoursCorrection != null && hoursCorrection.temporary().contains(stored);
    }

    /** 저장된 주간 표의 근거가 보정되거나 계절표와 충돌할 때의 확인 수준. 그 외에는 기존 원천을 따른다. */
    public Status weeklyHoursStatus(String stored) {
        if (replacesHours(stored)) return hoursCorrection.status();
        return stored != null && disputedWeeklyHours.contains(stored) ? Status.ESTIMATED : null;
    }

    public boolean unresolvedSeasonalHours(String stored, LocalDate date) {
        return stored != null && disputedWeeklyHours.contains(stored) && !replacesHours(stored)
                && seasonalHoursOn(date) == null;
    }

    public boolean closedOn(LocalDate date) {
        return closures.stream().anyMatch(p -> p.includes(date))
                || availabilityBlocks.stream().anyMatch(b -> b.cause() != Unavailable.RESTRICTED_ACCESS
                        && b.cause() != Unavailable.BOOKING_UNAVAILABLE && b.applies(date));
    }

    public Unavailable unavailableOn(LocalDate date, boolean alreadyBooked) {
        return availabilityBlocks.stream().filter(b -> !alreadyBooked || b.cause() != Unavailable.BOOKING_UNAVAILABLE)
                .filter(b -> b.applies(date)).map(AvailabilityBlock::cause).findFirst()
                .orElseGet(() -> closures.stream().anyMatch(p -> p.includes(date))
                        || date != null && confirmedClosedDays() && closedDays.contains(date.getDayOfWeek())
                        ? Unavailable.CLOSED : null);
    }

    /** 게시 메뉴의 한 끼·한 품목 가격이다. 해당 음식을 고른 방문에서만 원화 추정에 쓴다. */
    public record ServiceDish(String period, Set<String> names, Integer won) {
        public ServiceDish {
            names = Set.copyOf(names);
        }

        boolean matches(String dish, List<String> aliases) {
            return names.stream().anyMatch(name -> com.shg.trip.shgtrip.domain.place.entity.PlaceAttributes.menuLabel(PlaceNames.exactKey(dish), name))
                    || aliases.stream().map(PlaceNames::exactKey).anyMatch(names::contains);
        }
    }

    public boolean allowsDishAt(String period, String dish, List<String> aliases) {
        boolean scoped = false;
        for (ServiceDish item : serviceDishes) {
            if (!item.matches(dish, aliases)) continue;
            if (item.period().equals(period)) return true;
            scoped = true;
        }
        return !scoped;
    }

    public Integer dishPrice(String period, String dish, List<String> aliases) {
        if (serviceDishes.isEmpty()) return null;
        var prices = serviceDishes.stream().filter(item -> item.period().equals(period))
                .filter(item -> item.matches(dish, aliases))
                .map(ServiceDish::won).distinct().limit(2).toList();
        return prices.size() == 1 ? prices.getFirst() : null;
    }

    public VisitFacts forMeal(int won) {
        return new VisitFacts(admission, lastEntryMinute, lastEntryStatus, closedDays, closedDaysStatus,
                irregularClosure, won, reservationRequired, sources, dishes, closures, hoursCorrection,
                seasonalHours, regularMeal, disputedWeeklyHours, serviceDishes, accessTicket, availabilityBlocks,
                lastOrders, lastEntryBeforeClose);
    }

    /** 해당 끼니의 주문 마감만 제한한다. 예외 요일은 영업 또는 휴무의 근거가 아니다. */
    public record LastOrder(String period, int minute, Set<DayOfWeek> except) {
        public LastOrder {
            except = Set.copyOf(except);
        }
    }

    public Integer lastOrderOn(String period, DayOfWeek day) {
        for (LastOrder order : lastOrders) {
            if (order.period().equals(period) && !order.except().contains(day)) return order.minute();
        }
        return null;
    }

    public VisitFacts {
        lastOrders = lastOrders == null ? List.of() : List.copyOf(lastOrders);
        availabilityBlocks = availabilityBlocks == null ? List.of() : List.copyOf(availabilityBlocks);
        serviceDishes = serviceDishes == null ? List.of() : List.copyOf(serviceDishes);
        disputedWeeklyHours = disputedWeeklyHours == null ? Set.of() : Set.copyOf(disputedWeeklyHours);
        seasonalHours = seasonalHours == null ? List.of() : List.copyOf(seasonalHours);
        closures = closures == null ? List.of() : List.copyOf(closures);
        closedDays = closedDays == null ? null : Set.copyOf(closedDays);
        sources = sources == null ? List.of() : List.copyOf(sources);
        dishes = dishes == null ? List.of() : List.copyOf(dishes);
    }

    /** 시설 접근에 쓰는 별도 왕복권. 게시 가격으로 여행일 운행이나 구매를 확정하지 않는다. */
    public record AccessTicket(long serviceId, Long venueId, String mode, java.math.BigDecimal adult,
                               String currency) {}

    public VisitFacts(Fee admission, Integer lastEntryMinute, Status lastEntryStatus, Set<DayOfWeek> closedDays,
                      Status closedDaysStatus, boolean irregularClosure, Integer mealWon, Boolean reservationRequired,
                      List<Source> sources, List<String> dishes, List<Closure> closures, HoursCorrection hoursCorrection,
                      List<SeasonalHours> seasonalHours, Boolean regularMeal, Set<String> disputedWeeklyHours,
                      List<ServiceDish> serviceDishes, AccessTicket accessTicket, List<AvailabilityBlock> availabilityBlocks) {
        this(admission, lastEntryMinute, lastEntryStatus, closedDays, closedDaysStatus, irregularClosure, mealWon,
                reservationRequired, sources, dishes, closures, hoursCorrection, seasonalHours, regularMeal,
                disputedWeeklyHours, serviceDishes, accessTicket, availabilityBlocks, List.of(), null);
    }

    public VisitFacts(Fee admission, Integer lastEntryMinute, Status lastEntryStatus, Set<DayOfWeek> closedDays,
                      Status closedDaysStatus, boolean irregularClosure, Integer mealWon, Boolean reservationRequired,
                      List<Source> sources, List<String> dishes, List<Closure> closures, HoursCorrection hoursCorrection,
                      List<SeasonalHours> seasonalHours, Boolean regularMeal, Set<String> disputedWeeklyHours,
                      List<ServiceDish> serviceDishes, AccessTicket accessTicket) {
        this(admission, lastEntryMinute, lastEntryStatus, closedDays, closedDaysStatus, irregularClosure, mealWon,
                reservationRequired, sources, dishes, closures, hoursCorrection, seasonalHours, regularMeal,
                disputedWeeklyHours, serviceDishes, accessTicket, List.of());
    }

    public VisitFacts(Fee admission, Integer lastEntryMinute, Status lastEntryStatus, Set<DayOfWeek> closedDays,
                      Status closedDaysStatus, boolean irregularClosure, Integer mealWon, Boolean reservationRequired,
                      List<Source> sources, List<String> dishes, List<Closure> closures, HoursCorrection hoursCorrection,
                      List<SeasonalHours> seasonalHours, Boolean regularMeal, Set<String> disputedWeeklyHours,
                      List<ServiceDish> serviceDishes) {
        this(admission, lastEntryMinute, lastEntryStatus, closedDays, closedDaysStatus, irregularClosure, mealWon,
                reservationRequired, sources, dishes, closures, hoursCorrection, seasonalHours, regularMeal,
                disputedWeeklyHours, serviceDishes, null);
    }

    public VisitFacts(Fee admission, Integer lastEntryMinute, Status lastEntryStatus, Set<DayOfWeek> closedDays,
                      Status closedDaysStatus, boolean irregularClosure, Integer mealWon, Boolean reservationRequired,
                      List<Source> sources, List<String> dishes, List<Closure> closures, HoursCorrection hoursCorrection,
                      List<SeasonalHours> seasonalHours, Boolean regularMeal, Set<String> disputedWeeklyHours) {
        this(admission, lastEntryMinute, lastEntryStatus, closedDays, closedDaysStatus, irregularClosure, mealWon,
                reservationRequired, sources, dishes, closures, hoursCorrection, seasonalHours, regularMeal,
                disputedWeeklyHours, List.of());
    }

    public VisitFacts(Fee admission, Integer lastEntryMinute, Status lastEntryStatus, Set<DayOfWeek> closedDays,
                      Status closedDaysStatus, boolean irregularClosure, Integer mealWon, Boolean reservationRequired,
                      List<Source> sources, List<String> dishes, List<Closure> closures, HoursCorrection hoursCorrection) {
        this(admission, lastEntryMinute, lastEntryStatus, closedDays, closedDaysStatus, irregularClosure, mealWon,
                reservationRequired, sources, dishes, closures, hoursCorrection, List.of(), null, Set.of(), List.of());
    }

    public VisitFacts(Fee admission, Integer lastEntryMinute, Status lastEntryStatus, Set<DayOfWeek> closedDays,
                      Status closedDaysStatus, boolean irregularClosure, Integer mealWon, Boolean reservationRequired,
                      List<Source> sources) {
        this(admission, lastEntryMinute, lastEntryStatus, closedDays, closedDaysStatus, irregularClosure, mealWon,
                reservationRequired, sources, List.of(), List.of(), null);
    }

    public VisitFacts(Fee admission, Integer lastEntryMinute, Status lastEntryStatus, Set<DayOfWeek> closedDays,
                      Status closedDaysStatus, boolean irregularClosure, Integer mealWon, Boolean reservationRequired,
                      List<Source> sources, List<String> dishes, List<Closure> closures) {
        this(admission, lastEntryMinute, lastEntryStatus, closedDays, closedDaysStatus, irregularClosure, mealWon,
                reservationRequired, sources, dishes, closures, null);
    }

    public static final VisitFacts NONE = new VisitFacts(null, null, null, null, null, false, null, null, List.of());

    /** 일정 짜기·검사가 지켜야 하는 마지막 입장. 추정값은 화면 안내로만 쓴다. */
    public Integer confirmedLastEntry() {
        return lastEntryStatus == Status.CONFIRMED ? lastEntryMinute : null;
    }

    public boolean confirmedReservationRequired() {
        return Boolean.TRUE.equals(reservationRequired) && sources.stream()
                .anyMatch(source -> "reservation".equals(source.field()) && source.status() == Status.CONFIRMED);
    }

    public boolean confirmedClosedDays() {
        return closedDays != null && closedDaysStatus == Status.CONFIRMED;
    }
}
