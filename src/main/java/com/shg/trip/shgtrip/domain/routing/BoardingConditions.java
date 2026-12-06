package com.shg.trip.shgtrip.domain.routing;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.time.Instant;

/** 공급자가 준 탑승 근거만 기록한다. null은 미확인, false는 명시적 부정이다. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record BoardingConditions(Service service, Integer terminalSeconds, Integer processingSeconds,
                                 String boardingClosesAt, Boolean operationVerified, Boolean accessible,
                                 Boolean baggageAllowed, Boolean vehicleAllowed, Boolean reservationRequired,
                                 Boolean bookable, Boolean dispatchAvailable, String validUntil) {
    public enum Service {
        WALK, CAR, RENTAL_CAR, TAXI, RIDE_HAIL, CITY_BUS, LOCAL_BUS, INTERCITY_BUS, EXPRESS_BUS,
        METRO, SUBURBAN_RAIL, LIGHT_RAIL, TRAM, TRAIN, HIGH_SPEED_RAIL, INTERNATIONAL_RAIL, NIGHT_TRAIN,
        PASSENGER_BOAT, FERRY, WATER_BUS, DOMESTIC_FLIGHT, INTERNATIONAL_FLIGHT,
        BICYCLE, SHARED_BICYCLE, SHARED_SCOOTER, CABLE_CAR, MONORAIL, FUNICULAR,
        AIRPORT_SHUTTLE, HOTEL_SHUTTLE, ATTRACTION_SHUTTLE;

        public LegMode mode() {
            return switch (this) {
                case WALK -> LegMode.WALK;
                case CAR, RENTAL_CAR -> LegMode.CAR;
                case TAXI, RIDE_HAIL -> LegMode.TAXI;
                case CITY_BUS, LOCAL_BUS, INTERCITY_BUS, EXPRESS_BUS, AIRPORT_SHUTTLE, HOTEL_SHUTTLE, ATTRACTION_SHUTTLE -> LegMode.BUS;
                case METRO, MONORAIL -> LegMode.SUBWAY;
                case LIGHT_RAIL, TRAM -> LegMode.TRAM;
                case SUBURBAN_RAIL, TRAIN, HIGH_SPEED_RAIL, INTERNATIONAL_RAIL, NIGHT_TRAIN -> LegMode.RAIL;
                case PASSENGER_BOAT, FERRY, WATER_BUS -> LegMode.FERRY;
                case DOMESTIC_FLIGHT, INTERNATIONAL_FLIGHT -> LegMode.AIR;
                case BICYCLE, SHARED_BICYCLE, SHARED_SCOOTER -> LegMode.BICYCLE;
                case CABLE_CAR, FUNICULAR -> LegMode.CABLE;
            };
        }
    }

    public BoardingConditions {
        if (terminalSeconds != null && terminalSeconds < 0 || processingSeconds != null && processingSeconds < 0) {
            throw new IllegalArgumentException("negative boarding time");
        }
        if (boardingClosesAt != null) Instant.parse(boardingClosesAt);
        if (validUntil != null) Instant.parse(validUntil);
    }

    public static BoardingConditions service(Service service) {
        return new BoardingConditions(service, null, null, null, null, null, null, null, null, null, null, null);
    }

    public boolean live() {
        return bookable != null || dispatchAvailable != null || operationVerified != null;
    }
}
