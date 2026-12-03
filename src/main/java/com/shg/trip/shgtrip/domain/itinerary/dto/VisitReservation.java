package com.shg.trip.shgtrip.domain.itinerary.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;
import java.time.LocalTime;

/** A local appointment. The bounds describe the start, not the end of the visit. */
public record VisitReservation(
        @Positive Long placeId,
        @NotBlank @Size(max = 100) String name,
        @NotNull LocalDate date,
        @NotNull LocalTime earliestStart,
        LocalTime latestStart,
        @Min(1) @Max(720) Integer durationMinutes
) {
    public LocalTime lastStart() {
        return latestStart == null ? earliestStart : latestStart;
    }

    @AssertTrue(message = "예약 가능 시각의 순서 또는 분 단위 형식이 올바르지 않습니다.")
    @JsonIgnore
    public boolean isValidTimeWindow() {
        return earliestStart != null && !lastStart().isBefore(earliestStart)
                && earliestStart.getSecond() == 0 && earliestStart.getNano() == 0
                && lastStart().getSecond() == 0 && lastStart().getNano() == 0;
    }

    public boolean permits(LocalTime start, LocalTime end) {
        return isValidTimeWindow() && start != null && end != null && end.isAfter(start)
                && !start.isBefore(earliestStart) && !start.isAfter(lastStart())
                && (durationMinutes == null || java.time.Duration.between(start, end).toMinutes() >= durationMinutes);
    }

    public boolean overlaps(VisitReservation other) {
        if (!date.equals(other.date) || !isValidTimeWindow() || !other.isValidTimeWindow()) return false;
        int earliestThis = earliestStart.toSecondOfDay() / 60;
        int earliestOther = other.earliestStart.toSecondOfDay() / 60;
        int lastThis = lastStart().toSecondOfDay() / 60;
        int lastOther = other.lastStart().toSecondOfDay() / 60;
        return earliestThis + (durationMinutes == null ? 1 : durationMinutes) > lastOther
                && earliestOther + (other.durationMinutes == null ? 1 : other.durationMinutes) > lastThis;
    }

    public String displayTime() {
        return date + " " + earliestStart + (earliestStart.equals(lastStart()) ? "" : "–" + lastStart());
    }
}
