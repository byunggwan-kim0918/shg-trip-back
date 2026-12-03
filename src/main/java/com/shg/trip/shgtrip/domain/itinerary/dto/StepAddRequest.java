package com.shg.trip.shgtrip.domain.itinerary.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/** 그날 동선에서 덜 돌아가는 자리에 넣을 장소. */
public record StepAddRequest(
        @NotNull(message = "dayNumber는 필수입니다.") @Positive Integer dayNumber,
        @NotNull(message = "placeId는 필수입니다.") Long placeId
) {
}
