package com.shg.trip.shgtrip.domain.tripchat.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.SavedTripRevision;
import com.shg.trip.shgtrip.domain.tripchat.model.Interpretation;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TimedVisitFixTest {
    private final SavedTripRevision trip = new SavedTripRevision(3, 2, List.of(
            new SavedTripRevision.Visit(LocalDate.of(2027, 7, 8), 4, "식물원", "10:00", false),
            new SavedTripRevision.Visit(LocalDate.of(2027, 7, 9), 5, "박물관", "13:00", true)), Map.of());
    private final Interpretation reply = new Interpretation(List.of(), "answered", null, "answer", null);

    @Test
    void namedVisitInSameTurnAsCancelledTrainKeepsBothChanges() {
        var result = TimedVisitFix.preserveFixedVisit(trip,
                "16시 열차는 취소했어요. 7월 9일 16:00부터 17:00까지 식물원에서 산책하기로 확정했어요.", reply);
        assertThat(result.safeUpdates()).singleElement().satisfies(u -> {
            assertThat(u.value()).isEqualTo("식물원");
            assertThat(u.date()).isEqualTo("2027-07-09");
            assertThat(u.time()).isEqualTo("16:00");
            assertThat(u.durationMinutes()).isEqualTo("60");
        });
    }

    @Test
    void originalLunchCanBeKeptWithoutUsingTheWordAppointment() {
        assertThat(TimedVisitFix.preserveFixedVisit(trip,
                "7월 9일 12:28부터 13:38까지 박물관에서 먹는 원래 점심은 그대로 고정해 주세요.", reply)
                .safeUpdates()).singleElement().satisfies(u -> assertThat(u.durationMinutes()).isEqualTo("70"));
    }

    @Test
    void distinguishesOptionsDatesAndOriginalPlaces() {
        for (String s : List.of("7월 9일 16:00~17:00 사이 식물원 방문 시각을 확정할까요?",
                "7월 7일 16:00~17:00 식물원 방문 확정", "7월 9일 16:00~17:00 수영장 방문 고정",
                "7월 9일 16:00~17:00 식물원 방문 확정을 취소합니다")) {
            assertThat(TimedVisitFix.preserveFixedVisit(trip, s, reply)).isSameAs(reply);
        }
    }
}
