package com.shg.trip.shgtrip.domain.itinerary.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record StepMoveRequest(
        @NotNull(message = "toDay는 필수입니다.") @Positive Integer toDay
) {
}
