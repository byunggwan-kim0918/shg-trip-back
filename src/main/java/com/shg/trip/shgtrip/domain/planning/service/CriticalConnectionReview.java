package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.domain.itinerary.entity.ItineraryStep;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** 실행 가능성을 확인할 때 필요한 공항·예약 이동과 탑승 확인 구간. */
public record CriticalConnectionReview(
        Evidence evidence, LocalDate date, String from, String to, String proposedArrival, String latestArrival,
        boolean departure, @com.fasterxml.jackson.annotation.JsonIgnore String provider
) {
    public CriticalConnectionReview(Evidence evidence, LocalDate date, String from, String to,
                                    String proposedArrival, String latestArrival, boolean departure) {
        this(evidence, date, from, to, proposedArrival, latestArrival, departure, null);
    }

    public enum Evidence { TIMETABLE_UNVERIFIED, LOOKUP_INCOMPLETE, NOT_COVERED, NO_EVIDENCE, CONFIRMED_NO_CONNECTION }

    private static final Set<String> SCHEDULED = Set.of("BUS", "TRAIN", "SUBWAY", "TRAM", "FERRY", "FLIGHT",
            "HIGH_SPEED_TRAIN", "EXPRESS_TRAIN", "EXPRESS_BUS", "TRANSIT", "RAIL");

    static List<CriticalConnectionReview> find(Itinerary itinerary, ItineraryRules.Context context) {
        if (context == null || context.startDate() == null) return List.of();
        var steps = itinerary.getSteps().stream()
                .sorted(Comparator.comparing(ItineraryStep::getDayNumber).thenComparing(ItineraryStep::getStepOrder))
                .toList();
        var reviews = new ArrayList<CriticalConnectionReview>();
        for (int i = 1; i < steps.size(); i++) {
            ItineraryStep step = steps.get(i);
            var route = TransportRoute.fromJson(step.getTransportationRoute());
            boolean boarding = "FLIGHT".equals(step.getTransportationMode()) || "FERRY".equals(step.getTransportationMode())
                    || route != null && route.legs().stream().anyMatch(TransportRoute.Leg::requiresBoardingCheck);
            if (step.getPlace() == null) continue;
            if (!boarding && (step.getTransportationMode() == null || !SCHEDULED.contains(step.getTransportationMode())
                    || step.getTransportationDuration() == null || step.getTransportationDuration() <= 0)) continue;
            LocalDate date = context.startDate().plusDays(step.getDayNumber() - 1L);
            boolean departure = i == steps.size() - 1 && step.getDayNumber() == context.dayCount()
                    && context.lastDayHubDeadline() != null && SavedDayEdits.isDepartureHub(step, true);
            var reservation = SavedDayEdits.reservationOf(step, date, context.reservations());
            if (!departure && reservation == null && !boarding) continue;
            Evidence evidence = boarding && route != null && route.legs().stream().noneMatch(TransportRoute.Leg::requiresBoardingCheck)
                    ? Evidence.NO_EVIDENCE : evidenceOf(route);
            if (evidence == null) continue;
            var previous = steps.get(i - 1).getPlace();
            String latest = departure ? ScheduleTimes.formatMinutes(context.lastDayHubDeadline())
                    : reservation == null ? step.getStartTime() : reservation.lastStart().toString();
            reviews.add(new CriticalConnectionReview(evidence, date, previous == null ? null : previous.getName(),
                    step.getPlace().getName(), step.getStartTime(), latest, departure, route == null ? null : route.provider()));
        }
        return List.copyOf(reviews);
    }

    private static Evidence evidenceOf(TransportRoute route) {
        if (route == null) return Evidence.NO_EVIDENCE;
        if (route.unreachable()) return Evidence.CONFIRMED_NO_CONNECTION;
        if (route.legs().stream().anyMatch(TransportRoute.Leg::boardingUnverified)
                || route.legs().stream().anyMatch(l -> "FERRY".equals(l.mode())
                && (l.conditions() == null || !Boolean.TRUE.equals(l.conditions().vehicleAllowed())))
                && route.legs().stream().anyMatch(l -> "CAR".equals(l.mode()))) return Evidence.TIMETABLE_UNVERIFIED;
        if (!route.estimated()) return null;
        if ("FOUND".equals(route.status())) return Evidence.TIMETABLE_UNVERIFIED;
        if ("UNAVAILABLE".equals(route.status())) return Evidence.LOOKUP_INCOMPLETE;
        return "NOT_COVERED".equals(route.status()) ? Evidence.NOT_COVERED : Evidence.NO_EVIDENCE;
    }

    public boolean confirmedConflict() {
        return evidence == Evidence.CONFIRMED_NO_CONNECTION;
    }

    public boolean wasAlreadyUnconfirmed(CriticalConnectionReview before) {
        return (!confirmedConflict() || before.confirmedConflict()) && date.equals(before.date)
                && Objects.equals(from, before.from) && to.equals(before.to)
                && Objects.equals(proposedArrival, before.proposedArrival) && Objects.equals(latestArrival, before.latestArrival);
    }
}
