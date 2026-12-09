package com.shg.trip.shgtrip.domain.routing;

import java.time.OffsetDateTime;

/**
 * 경로 한 구간.
 *
 * @param distanceMeters     모르면 null
 * @param line               노선 이름(예: 5, エアポート), 대중교통이 아니면 null
 * @param realtime           시각에 실시간 예측이 반영됐는지
 * @param unverifiedSchedule 운행일·배차를 확정하지 못한 시간표에서 나온 대중교통 구간인지
 * @param boarding           탑승 상세(노선·운행·정류장 id 등). 공급자가 주지 않으면 null
 * @param fare               이 탈 것의 승차권. 앞 구간 승차권이 이 구간까지 덮으면 금액 0이다. 모르면 null
 */
public record RouteLeg(
        LegMode mode,
        String fromName,
        String toName,
        GeoPoint from,
        GeoPoint to,
        OffsetDateTime departure,
        OffsetDateTime arrival,
        int durationSeconds,
        Integer distanceMeters,
        String line,
        String operator,
        boolean realtime,
        boolean unverifiedSchedule,
        Boarding boarding,
        Fare fare,
        BoardingConditions conditions,
        String polyline6
) {
    public RouteLeg(LegMode mode, String fromName, String toName, GeoPoint from, GeoPoint to,
                    OffsetDateTime departure, OffsetDateTime arrival, int durationSeconds, Integer distanceMeters,
                    String line, String operator, boolean realtime, boolean unverifiedSchedule, Boarding boarding,
                    Fare fare, BoardingConditions conditions) {
        this(mode, fromName, toName, from, to, departure, arrival, durationSeconds, distanceMeters, line, operator,
                realtime, unverifiedSchedule, boarding, fare, conditions, null);
    }

    public RouteLeg(LegMode mode, String fromName, String toName, GeoPoint from, GeoPoint to,
                    OffsetDateTime departure, OffsetDateTime arrival, int durationSeconds, Integer distanceMeters,
                    String line, String operator, boolean realtime, boolean unverifiedSchedule, Boarding boarding, Fare fare) {
        this(mode, fromName, toName, from, to, departure, arrival, durationSeconds, distanceMeters, line, operator,
                realtime, unverifiedSchedule, boarding, fare, null);
    }

    public RouteLeg(LegMode mode, String fromName, String toName, GeoPoint from, GeoPoint to,
                    OffsetDateTime departure, OffsetDateTime arrival, int durationSeconds, Integer distanceMeters,
                    String line, String operator, boolean realtime) {
        this(mode, fromName, toName, from, to, departure, arrival, durationSeconds, distanceMeters, line, operator,
                realtime, false, null, null);
    }

    public RouteLeg(LegMode mode, String fromName, String toName, GeoPoint from, GeoPoint to,
                    OffsetDateTime departure, OffsetDateTime arrival, int durationSeconds, Integer distanceMeters,
                    String line, String operator, boolean realtime, boolean unverifiedSchedule) {
        this(mode, fromName, toName, from, to, departure, arrival, durationSeconds, distanceMeters, line, operator,
                realtime, unverifiedSchedule, null, null);
    }

    /**
     * 실제로 타는 데 필요한 식별 정보. 모두 공급자 데이터의 값이고 모르면 null이다.
     *
     * @param routeType   GTFS route_type(확장 값 포함). 요금표가 신칸센·특급을 가린다
     * @param serviceDate 운행일(현지 날짜, ISO-8601). 자정 넘어 도착하는 편도 출발 운행일이다
     * @param trainNumber 편명·열차 번호(항공 OZ8911, 열차 KTX 101). 공식 대조기가 채운다
     */
    public record Boarding(String routeId, String tripId, String agencyId, String agencyUrl, Integer routeType,
                           String headsign, String fromStopId, String toStopId, String fromPlatform,
                           String toPlatform, String serviceDate, String trainNumber) {

        public Boarding withTrainNumber(String number) {
            return new Boarding(routeId, tripId, agencyId, agencyUrl, routeType, headsign, fromStopId, toStopId,
                    fromPlatform, toPlatform, serviceDate, number);
        }
    }

    public RouteLeg shifted(OffsetDateTime newDeparture, OffsetDateTime newArrival) {
        return new RouteLeg(mode, fromName, toName, from, to, newDeparture, newArrival, durationSeconds, distanceMeters,
                line, operator, false, unverifiedSchedule, boarding, fare, conditions, polyline6);
    }

    public RouteLeg withFare(Fare newFare) {
        return new RouteLeg(mode, fromName, toName, from, to, departure, arrival, durationSeconds, distanceMeters,
                line, operator, realtime, unverifiedSchedule, boarding, newFare, conditions, polyline6);
    }

    public RouteLeg withBoarding(Boarding newBoarding) {
        return new RouteLeg(mode, fromName, toName, from, to, departure, arrival, durationSeconds, distanceMeters,
                line, operator, realtime, unverifiedSchedule, newBoarding, fare, conditions, polyline6);
    }

    public Integer routeType() {
        return boarding == null ? null : boarding.routeType();
    }
}
