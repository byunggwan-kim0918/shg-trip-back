package com.shg.trip.shgtrip.domain.routing;

import java.math.BigDecimal;

/**
 * 요금 한 건. 요금을 모르면 Fare를 두지 않는다(0원으로 두지 않는다).
 *
 * @param source 요금을 낸 곳(공급자 id·요금표 이름). 모르면 null
 */
public record Fare(BigDecimal amount, String currency, Kind kind, String source) {

    public Fare(BigDecimal amount, String currency, Kind kind) {
        this(amount, currency, kind, null);
    }

    /**
     * TICKET은 공급자 데이터(GTFS 요금표 등)로 계산한 승차권, TICKET_OFFICIAL은 운영기관 공식 시간표가 그 편에 준 운임,
     * TICKET_TABLE은 공시 요금표로 계산한 승차권(거리와 상관없이 같은 금액), TICKET_ESTIMATE는 요금표에 거리를 어림해
     * 넣은 승차권이다. TOLL은 차 한 대의 통행료, TAXI_ESTIMATE는 공급자가 낸 택시 요금 추정, TAXI_TABLE은 공시된 거리
     * 요금표로 계산한 택시 요금(시간 요금·할증 제외)이다.
     */
    public enum Kind {
        TICKET, TICKET_OFFICIAL, TICKET_TABLE, TICKET_ESTIMATE, TOLL, TAXI_ESTIMATE, TAXI_TABLE;

        public boolean ticket() {
            return this == TICKET || this == TICKET_OFFICIAL || this == TICKET_TABLE || this == TICKET_ESTIMATE;
        }
    }
}
