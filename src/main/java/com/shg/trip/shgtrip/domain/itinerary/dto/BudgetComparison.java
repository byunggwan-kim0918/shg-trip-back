package com.shg.trip.shgtrip.domain.itinerary.dto;

import java.math.BigDecimal;
import java.util.List;

public record BudgetComparison(ItineraryGenerateRequest.BudgetPolicy policy, Costs current, Option option,
                               Assessment assessment, Assessment optionAssessment) {
    public enum Assessment {
        CONFIRMED_OVER, ESTIMATED_OVER, UNKNOWN_REMAINS, ESTIMATED_WITHIN, CONFIRMED_WITHIN
    }

    public record Costs(BigDecimal lodging, BigDecimal meals, BigDecimal visits, BigDecimal transport,
                        BigDecimal confirmed, BigDecimal estimated, int unknown, Boolean containsEstimates) {
        public BigDecimal total() {
            return confirmed.add(estimated);
        }

        public Assessment assess(BigDecimal budget) {
            if (confirmed.compareTo(budget) > 0) return Assessment.CONFIRMED_OVER;
            if (total().compareTo(budget) > 0) return Assessment.ESTIMATED_OVER;
            if (unknown > 0) return Assessment.UNKNOWN_REMAINS;
            // 예전 저장 대안에는 이 표시가 없다. 합계가 0원인 추정 항목도 범위를 확정할 근거가 될 수 없다.
            return estimated.signum() > 0 || !Boolean.FALSE.equals(containsEstimates)
                    ? Assessment.ESTIMATED_WITHIN : Assessment.CONFIRMED_WITHIN;
        }
    }

    public record RemovedVisit(long placeId, int day, String name) {}

    public record Option(List<RemovedVisit> removed, Costs projected) {
        public Option {
            removed = List.copyOf(removed);
        }
    }
}
