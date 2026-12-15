package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class OpeningCheckTest {

    private static final String HOURS = "월요일: 11:00 ~ 15:00, 화요일: 휴무, 수요일: 11:00 ~ 15:00, 목요일: 11:00 ~ 15:00, "
            + "금요일: 11:00 ~ 15:00, 토요일: 11:00 ~ 15:00, 일요일: 11:00 ~ 15:00";
    private static final LocalDate MONDAY = LocalDate.of(2026, 11, 16);

    @Test
    @DisplayName("그 시각 영업 여부와 휴무일을 알려 주고, 영업시간을 모르면 판단하지 않는다")
    void readsOpeningHours() {
        Place diner = place("Dining and Drinking > Restaurant", HOURS);

        assertThat(OpeningCheck.openDuring(diner, MONDAY, "11:30", "12:40")).isTrue();
        assertThat(OpeningCheck.openDuring(diner, MONDAY, "17:30", "18:40")).isFalse();
        assertThat(OpeningCheck.closedOn(diner, MONDAY.plusDays(1))).isTrue();
        assertThat(OpeningCheck.openDuring(place("Dining and Drinking > Restaurant", null), MONDAY, "11:30", "12:40"))
                .isNull();
    }

    @Test
    void editingCannotConfirmTheDateFromConflictingSeasonalHours() {
        String stored = "월요일: 17:00 ~ 22:00";
        var park = place("Landmarks and Outdoors > Park", stored);
        var facts = new VisitFacts(null, null, null, null, null, false, null, null,
                List.of(), List.of(), List.of(), null, List.of(), null, Set.of(stored));
        assertThat(OpeningCheck.openDuring(park, facts, MONDAY, "18:00", "19:00")).isNull();
        assertThat(OpeningCheck.openDuring(park, facts, MONDAY, "10:00", "11:00")).isNull();
    }

    @Test
    void swapUsesSeasonalHoursForTheVisitDate() {
        Place garden = place("Landmarks and Outdoors > Garden", null);
        LocalDate winter = LocalDate.of(2027, 1, 16);
        var winterHours = new VisitFacts.SeasonalHours(Set.of(1), new VisitFacts.HoursWindow(520, 990));
        var facts = new VisitFacts(null, null, null, null, null, false, null, null,
                List.of(), List.of(), List.of(), null, List.of(winterHours), null, Set.of());
        assertThat(OpeningCheck.openDuring(garden, facts, winter, "15:00", "16:30")).isTrue();
        assertThat(OpeningCheck.openDuring(garden, facts, winter, "15:00", "16:31")).isFalse();
        assertThat(OpeningCheck.openDuring(garden, facts, winter.plusMonths(3), "15:00", "16:31")).isNull();
    }

    @Test
    @DisplayName("숙소는 판정 규칙처럼 영업시간을 보지 않는다")
    void skipsLodging() {
        Place hotel = place("Travel and Transportation > Lodging > Hotel", HOURS);

        assertThat(OpeningCheck.openDuring(hotel, MONDAY, "20:00", "20:30")).isNull();
        assertThat(OpeningCheck.closedOn(hotel, MONDAY.plusDays(1))).isFalse();
    }

    private static Place place(String category, String hours) {
        return Place.builder().id(1L).name("장소").address("주소").category(category).region("Seoul").country("KR")
                .openingHours(hours).build();
    }

    @Test
    void previewChecksAdmissionNotOnlyClosingTime() {
        var museum = place("Arts and Entertainment > Museum", "월요일: 09:00~18:00");
        var facts = new VisitFacts(null, 16 * 60, VisitFacts.Status.CONFIRMED, null, null, false, null, null, List.of());
        assertThat(OpeningCheck.openDuring(museum, facts, MONDAY, "16:00", "17:00")).isTrue();
        assertThat(OpeningCheck.openDuring(museum, facts, MONDAY, "16:01", "17:00")).isFalse();
        assertThat(OpeningCheck.openDuring(museum, facts, MONDAY, "15:30", "18:01")).isFalse();
    }

    @Test
    void anotherMealAndMissingHoursRemainDistinctFromAnExpiredOrder() {
        var diner = place("Dining and Drinking > Restaurant", null);
        var facts = MealSlotHoursTest.lunchCutoff(12 * 60);
        assertThat(OpeningCheck.openDuring(diner, facts, MONDAY, "12:01", "13:00")).isFalse();
        assertThat(OpeningCheck.openDuring(diner, facts, MONDAY, "11:55", "13:00")).isNull();
        assertThat(OpeningCheck.openDuring(diner, facts, MONDAY, "18:00", "19:00")).isNull();
    }

    @Test
    void relativeCutoffFollowsTheDayAndDoesNotInventMissingClosingHours() {
        var museum = place("Arts and Entertainment > Museum",
                "월요일: 09:00~12:00, 13:00~18:00, 화요일: 09:00~20:00, 수요일: 휴무");
        var facts = new VisitFacts(null, null, null, null, null, false, null, null, List.of(), List.of(),
                List.of(), null, List.of(), null, Set.of(), List.of(), null, List.of(), List.of(), 60);
        assertThat(OpeningCheck.openDuring(museum, facts, MONDAY, "17:01", "17:58")).isFalse();
        assertThat(OpeningCheck.openDuring(museum, facts, MONDAY.plusDays(1), "17:01", "17:58")).isTrue();
        assertThat(OpeningCheck.openDuring(museum, facts, MONDAY.plusDays(2), "11:00", "11:58")).isFalse();
        assertThat(OpeningCheck.openDuring(museum, facts, MONDAY.plusDays(3), "11:00", "11:58")).isNull();
    }

    @Test
    void retailSchedulingDefaultIsNotEvidenceOfOpenDoors() {
        var mall = place("Shopping Mall", null);
        assertThat(OpeningCheck.openDuring(mall, MONDAY, "12:00", "13:00")).isNull();
    }

    @Test
    void disputedClosingTimeCannotCreateALastAdmission() {
        String hours = "월요일: 09:00~18:00";
        var disputed = new VisitFacts(null, null, null, null, null, false, null, null, List.of(), List.of(),
                List.of(), null, List.of(), null, Set.of(hours), List.of(), null, List.of(), List.of(), 60);
        var museum = place("Arts and Entertainment > Museum", hours);
        assertThat(OpeningCheck.openDuring(museum, disputed, MONDAY, "17:05", "17:55")).isNull();
        var current = new VisitFacts(null, null, null, null, null, false, null, null, List.of(), List.of(),
                List.of(), null, List.of(), null, Set.of(), List.of(), null, List.of(), List.of(), 60);
        assertThat(OpeningCheck.openDuring(place("Shopping Mall", null), current, MONDAY, "19:05", "19:55"))
                .isNull();
        assertThat(OpeningCheck.openDuring(place("Shopping Mall", ScheduleTuning.RETAIL_COMPLEX_HOURS),
                current, MONDAY, "19:05", "19:55")).isFalse();
    }
}
