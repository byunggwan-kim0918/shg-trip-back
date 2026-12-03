package com.shg.trip.shgtrip.domain.routing;

import java.time.ZonedDateTime;
import java.util.Objects;

/**
 * 경로 조회 한 건.
 *
 * @param departAt 시간대가 포함된 출발 희망 시각. arriveBy 조회에서는 도착 마감이다.
 */
public record RouteQuery(GeoPoint origin, GeoPoint destination, ZonedDateTime departAt, TravelMode mode,
                         boolean arriveBy) {

    public RouteQuery {
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(destination, "destination");
        Objects.requireNonNull(departAt, "departAt");
        Objects.requireNonNull(mode, "mode");
    }

    public RouteQuery(GeoPoint origin, GeoPoint destination, ZonedDateTime departAt, TravelMode mode) {
        this(origin, destination, departAt, mode, false);
    }

    public RouteQuery snapped(int decimals) {
        return new RouteQuery(origin.snapped(decimals), destination.snapped(decimals), departAt, mode, arriveBy);
    }
}
