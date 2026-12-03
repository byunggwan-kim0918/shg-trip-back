package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.dto.BudgetComparison;
import com.shg.trip.shgtrip.domain.planning.dto.CostBasis;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

public final class TripBudget {
    private static final Set<String> KNOWN_FARE = Set.of("FREE", "CONFIRMED", "PUBLIC_DATA", "OFFICIAL_TABLE");

    private TripBudget() {}

    public static BudgetComparison.Costs costs(List<StepData> steps, List<PlaceCandidate> candidates, LocalDate start,
                                               List<AccessFares.Charge> access) {
        var places = new CandidateLookup(candidates);
        BigDecimal stays = BigDecimal.ZERO;
        BigDecimal meals = BigDecimal.ZERO;
        BigDecimal visits = BigDecimal.ZERO;
        BigDecimal transport = BigDecimal.ZERO;
        BigDecimal confirmed = BigDecimal.ZERO;
        BigDecimal estimated = BigDecimal.ZERO;
        boolean containsEstimates = false;
        int unknown = EmbeddedMeals.forTrip(steps, candidates, start).size();
        for (StepData step : steps) {
            var amount = step.estimatedCost();
            if (amount != null) {
                var role = places.role(step);
                switch (role) {
                    case LODGING -> stays = stays.add(amount);
                    case MEAL, BAR, CAFE -> meals = meals.add(amount);
                    default -> visits = visits.add(amount);
                }
                if (step.costBasis() == CostBasis.CONFIRMED) {
                    confirmed = confirmed.add(amount);
                } else {
                    estimated = estimated.add(amount);
                    containsEstimates |= role != CandidatePolicy.Role.TRANSIT || amount.signum() != 0;
                }
            } else if (step.costBasis() == CostBasis.UNKNOWN) {
                unknown++;
            }
            if (step.transportationMode() == null) continue;
            var fare = step.transportationRoute() == null ? null : step.transportationRoute().fare();
            if (fare != null && !fare.excludes().isEmpty()) unknown++;
            amount = step.transportationCost();
            if (amount == null) {
                unknown++;
            } else {
                transport = transport.add(amount);
                if (fare != null && fare.basis() != null && KNOWN_FARE.contains(fare.basis())) {
                    confirmed = confirmed.add(amount);
                } else {
                    estimated = estimated.add(amount);
                    containsEstimates = true;
                }
            }
        }
        for (var charge : access) {
            var amount = charge.fare().totalWon();
            if (amount == null) {
                unknown++;
            } else {
                transport = transport.add(amount);
                estimated = estimated.add(amount);
                containsEstimates = true;
            }
        }
        return new BudgetComparison.Costs(stays, meals, visits, transport, confirmed, estimated, unknown, containsEstimates);
    }
}
