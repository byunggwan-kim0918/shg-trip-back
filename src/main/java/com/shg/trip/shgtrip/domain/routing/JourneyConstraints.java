package com.shg.trip.shgtrip.domain.routing;

import java.time.Instant;
import java.util.Set;

/** 공급자의 후보를 거르는 필수 조건. 환승 경로나 배차 시간을 추측해 만들지 않는다. */
public record JourneyConstraints(Set<LegMode> excluded, Set<BoardingConditions.Service> excludedServices,
                                 Integer maxWalkMeters, Integer maxTransfers, boolean accessible,
                                 boolean baggage, boolean vehicle, boolean requireBooking, boolean requireDispatch) {
    public static final JourneyConstraints DEFAULT = new JourneyConstraints(Set.of(), Set.of(), null, null,
            false, false, false, false, false);

    public JourneyConstraints {
        excluded = Set.copyOf(excluded);
        excludedServices = Set.copyOf(excludedServices);
        if (maxWalkMeters != null && maxWalkMeters < 0 || maxTransfers != null && maxTransfers < 0) {
            throw new IllegalArgumentException("negative journey limit");
        }
    }

    public boolean accepts(RouteItinerary it, Instant ready, Instant now) {
        if (maxTransfers != null && Math.max(it.transfers(), RouteItinerary.transfersOf(it.legs())) > maxTransfers) return false;
        if (it.endpointGapMeters() > 0 && (accessible || maxWalkMeters != null || excluded.contains(LegMode.WALK))) return false;
        long walking = it.endpointGapMeters();
        Instant previous = ready;
        for (RouteLeg leg : it.legs()) {
            LegMode mode = leg.mode();
            if (excluded.contains(mode)) return false;
            if (mode == LegMode.WALK && maxWalkMeters != null) {
                if (leg.distanceMeters() == null || leg.distanceMeters() < 0) return false;
                walking += leg.distanceMeters();
            }
            var c = leg.conditions();
            if (!excludedServices.isEmpty() && (c == null || c.service() == null
                    ? excludedServices.stream().anyMatch(s -> s.mode() == mode)
                    : excludedServices.contains(c.service()))) return false;
            if (accessible && (c == null || !Boolean.TRUE.equals(c.accessible()))) return false;
            if (mode != LegMode.WALK && baggage && (c == null || !Boolean.TRUE.equals(c.baggageAllowed()))) return false;
            if (mode == LegMode.FERRY && vehicle && (c == null || !Boolean.TRUE.equals(c.vehicleAllowed()))) return false;
            if (mode == LegMode.TAXI && requireDispatch && (c == null || !Boolean.TRUE.equals(c.dispatchAvailable()))) return false;
            if (mode.isTransit() && requireBooking && (c == null || !Boolean.TRUE.equals(c.bookable()))) return false;
            if (leg.departure() == null || leg.arrival() == null || leg.arrival().isBefore(leg.departure())) return false;
            Instant departure = leg.departure().toInstant();
            if (c != null) {
                if (c.live() && c.validUntil() == null) return false;
                if (Boolean.FALSE.equals(c.operationVerified()) || c.validUntil() != null
                        && !Instant.parse(c.validUntil()).isAfter(now)) return false;
                if (c.terminalSeconds() != null) previous = previous.plusSeconds(c.terminalSeconds());
                if (c.processingSeconds() != null) previous = previous.plusSeconds(c.processingSeconds());
                if (c.boardingClosesAt() != null && previous.isAfter(Instant.parse(c.boardingClosesAt()))) return false;
            }
            if (previous.isAfter(departure)) return false;
            previous = leg.arrival().toInstant();
        }
        return maxWalkMeters == null || walking <= maxWalkMeters;
    }
}
