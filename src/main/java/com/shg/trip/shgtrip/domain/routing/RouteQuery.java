package com.shg.trip.shgtrip.domain.routing;

import java.time.ZonedDateTime;
import java.util.Objects;

/**
 * 경로 조회 한 건.
 *
 * @param departAt 시간대가 포함된 출발 희망 시각. arriveBy 조회에서는 도착 마감이다.
 */
public record RouteQuery(GeoPoint origin, GeoPoint destination, ZonedDateTime departAt, TravelMode mode,
                         boolean arriveBy, JourneyConstraints constraints, StopPair stops) {

    /** 장소에서 확인한 실제 승강장 참조. 자정 이후 편은 전날 운행일을 유지한다. */
    public record StopPair(String feed, String from, String to, java.time.LocalDate serviceDate) {
        public StopPair {
            if (feed.isBlank() || from.isBlank() || to.isBlank() || from.equals(to) || serviceDate == null) {
                throw new IllegalArgumentException("invalid platform pair");
            }
        }
    }

    public RouteQuery(GeoPoint origin, GeoPoint destination, ZonedDateTime departAt, TravelMode mode,
                      boolean arriveBy, JourneyConstraints constraints) {
        this(origin, destination, departAt, mode, arriveBy, constraints, null);
    }

    public RouteQuery(GeoPoint origin, GeoPoint destination, ZonedDateTime departAt, TravelMode mode, boolean arriveBy) {
        this(origin, destination, departAt, mode, arriveBy, JourneyConstraints.DEFAULT);
    }

    public RouteQuery {
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(destination, "destination");
        Objects.requireNonNull(departAt, "departAt");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(constraints, "constraints");
    }

    public RouteQuery(GeoPoint origin, GeoPoint destination, ZonedDateTime departAt, TravelMode mode) {
        this(origin, destination, departAt, mode, false);
    }

    boolean matchesStops(RouteItinerary itinerary) {
        if (stops == null) return true;
        var rides = itinerary.legs().stream().filter(l -> l.mode().isTransit()).toList();
        if (rides.isEmpty()) return false;
        var first = rides.getFirst().boarding();
        var last = rides.getLast().boarding();
        return first != null && last != null && (stops.feed() + ":" + stops.from()).equals(first.fromStopId())
                && (stops.feed() + ":" + stops.to()).equals(last.toStopId())
                && stops.serviceDate().toString().equals(first.serviceDate());
    }

    public RouteQuery snapped(int decimals) {
        return new RouteQuery(origin.snapped(decimals), destination.snapped(decimals), departAt, mode, arriveBy, constraints, stops);
    }
}
