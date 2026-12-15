package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep;
import com.shg.trip.shgtrip.domain.place.dto.VisitFacts;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SavedDayEditsTest {

    private static final LocalDate TUESDAY = LocalDate.of(2027, 3, 2);
    private static final String TEN_TO_SIX = "월요일: 10:00 ~ 18:00, 화요일: 10:00 ~ 18:00, 수요일: 10:00 ~ 18:00";

    @Test
    @DisplayName("아직 열지 않은 곳은 여는 시각까지 기다리고, 그 뒤 스텝은 제 머무는 시간을 들고 밀린다")
    void retimeWaitsForOpening() {
        ItineraryStep cafe = step("카페", null, "08:00", "08:50", null);
        ItineraryStep museum = step("미술관", TEN_TO_SIX, "11:00", "12:30", 15);
        ItineraryStep lunch = step("식당", null, "13:00", "14:10", 10);

        SavedDayEdits.retime(List.of(cafe, museum, lunch), TUESDAY, "08:30");

        assertThat(cafe.getStartTime()).isEqualTo("08:30");
        assertThat(cafe.getEndTime()).isEqualTo("09:20");
        assertThat(museum.getStartTime()).isEqualTo("10:00");
        assertThat(museum.getEndTime()).isEqualTo("11:30");
        assertThat(lunch.getStartTime()).isEqualTo("11:40");
        assertThat(lunch.getEndTime()).isEqualTo("12:50");
    }

    @Test
    void retimeUsesTheOrdinaryWindowInsteadOfTemporaryEventHours() {
        String event = "화요일: 17:00 ~ 22:00";
        var museum = step("미술관", event, "18:00", "19:00", null);
        var facts = new VisitFacts(null, null, null, null, null, false, null, null,
                List.of(), List.of(), List.of(),
                new VisitFacts.HoursCorrection(Set.of(event), "화요일: 09:00 ~ 18:00", VisitFacts.Status.ESTIMATED));

        assertThat(SavedDayEdits.retimeBeforeRoute(List.of(museum), TUESDAY, "08:30", List.of(),
                Map.of(museum.getPlace().getId(), facts))).isEqualTo(SavedDayEdits.Retimed.OK);
        assertThat(museum.getStartTime()).isEqualTo("09:00");
        assertThat(museum.getEndTime()).isEqualTo("10:00");
    }

    @Test
    void 새_동선이_일찍_도착해도_예약_시작시각을_당기지_않는다() {
        ItineraryStep cafe = step("카페", null, "09:00", "10:00", null);
        ItineraryStep museum = step("미술관", TEN_TO_SIX, "14:00", "15:15", 15);
        var booking = new com.shg.trip.shgtrip.domain.itinerary.dto.VisitReservation(museum.getPlace().getId(),
                "미술관", TUESDAY, java.time.LocalTime.of(14, 0), null, 75);

        assertThat(SavedDayEdits.retimeBeforeRoute(List.of(cafe, museum), TUESDAY, "09:00", List.of(booking)))
                .isEqualTo(SavedDayEdits.Retimed.OK);
        assertThat(museum.getStartTime()).isEqualTo("14:00");
        assertThat(museum.getEndTime()).isEqualTo("15:15");
    }

    @Test
    @DisplayName("다시 잰 하루가 자정을 넘기거나 출발 허브 마감보다 늦으면 시각을 쓰지 않고 거부 사유를 돌려준다")
    void retimeRejectsOverflowAndLateDeparture() {
        ItineraryStep late = step("야경", null, "22:00", "23:30", null);
        ItineraryStep after = step("바", null, "23:40", "23:59", 30);
        assertThat(SavedDayEdits.retime(List.of(late, after), TUESDAY, "22:00"))
                .isEqualTo(SavedDayEdits.Retimed.PAST_MIDNIGHT);
        assertThat(after.getStartTime()).isEqualTo("23:40");

        ItineraryStep museum = step("미술관", null, "10:00", "12:00", null);
        Place airport = Place.builder().id(99L).name("공항").category("Travel and Transportation > Transport Hub > Airport")
                .placeRole("TRANSIT").latitude(BigDecimal.valueOf(37.46)).longitude(BigDecimal.valueOf(126.44)).build();
        ItineraryStep hub = ItineraryStep.builder().dayNumber(1).stepOrder(1).startTime("13:00").endTime("13:30")
                .place(airport).transportationDuration(80).build();
        assertThat(SavedDayEdits.retime(List.of(museum, hub), TUESDAY, "10:00", 13 * 60))
                .isEqualTo(SavedDayEdits.Retimed.LATE_FOR_DEPARTURE);
        assertThat(SavedDayEdits.retime(List.of(museum, hub), TUESDAY, "10:00", 13 * 60 + 30))
                .isEqualTo(SavedDayEdits.Retimed.LATE_FOR_DEPARTURE);
        assertThat(hub.getStartTime()).isEqualTo("13:00");
        assertThat(SavedDayEdits.retime(List.of(museum, hub), TUESDAY, "10:00", 13 * 60 + 40))
                .isEqualTo(SavedDayEdits.Retimed.OK);
        assertThat(hub.getStartTime()).isEqualTo("13:20");
    }

    @Test
    @DisplayName("숙소·공항은 편집이 옮기지 않는 자리이고 장소 추가로도 넣지 않는다")
    void anchorsAreNotVisitable() {
        Place hotel = Place.builder().id(1L).name("호텔").category("Travel and Transportation > Lodging > Hotel")
                .placeRole("LODGING").build();
        Place museum = Place.builder().id(2L).name("미술관").category("Arts and Entertainment > Museum")
                .placeRole("SIGHT").build();

        assertThat(SavedDayEdits.isAnchor(hotel)).isTrue();
        assertThat(SavedDayEdits.isVisitable(hotel)).isFalse();
        assertThat(SavedDayEdits.isVisitable(museum)).isTrue();
    }

    private static ItineraryStep step(String name, String hours, String start, String end, Integer leg) {
        Place place = Place.builder().id((long) name.hashCode()).name(name).category("Arts and Entertainment > Museum")
                .openingHours(hours).latitude(BigDecimal.valueOf(37.5)).longitude(BigDecimal.valueOf(127.0)).build();
        return ItineraryStep.builder().dayNumber(1).stepOrder(0).startTime(start).endTime(end).place(place)
                .transportationDuration(leg).build();
    }

    @Test
    void prefersExistingSlackOverMovingTheFirstVisitAtEqualDistance() {
        var a = step("공원", null, "09:30", "10:30", null);
        var b = step("전시", null, "10:40", "12:00", 10);
        var view = step("전망대", null, "17:30", "18:30", 5);
        var extra = step("별관", null, "13:00", "14:00", null).getPlace();
        assertThat(SavedDayEdits.bestInsertIndex(List.of(a, b, view), extra)).isEqualTo(2);
    }

    @Test
    void insertionRejectsUnmeasurableLegAndUsesAnOpenWindowBeforeTheLastStop() {
        var first = step("정원", null, "09:00", "10:00", null);
        var last = step("전망", null, "17:00", "18:00", 15);
        var day = List.of(first, last);
        var exhibition = step("전시", "화요일: 10:00~13:00", "10:00", "11:00", null).getPlace();
        assertThat(SavedDayEdits.bestInsertIndex(day, exhibition, 60, "walk",
                LocalDate.of(2027, 3, 2), null, List.of())).isEqualTo(1);
        var missing = Place.builder().id(88L).name("위치 미확인").build();
        assertThat(SavedDayEdits.bestInsertIndex(day, missing, 60, "walk",
                LocalDate.of(2027, 3, 2), null, List.of())).isNegative();
    }
}
