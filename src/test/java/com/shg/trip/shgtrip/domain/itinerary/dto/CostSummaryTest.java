package com.shg.trip.shgtrip.domain.itinerary.dto;

import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import com.shg.trip.shgtrip.domain.planning.service.EmbeddedMeals;
import com.shg.trip.shgtrip.domain.planning.service.AccessFares;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CostSummaryTest {

    private static ItineraryStepResponse step(int day, String mode, String cost, String placeCost, TransportRoute.Fare fare) {
        return step(day, mode, cost, placeCost, fare, placeCost == null ? null : "ESTIMATED");
    }

    private static ItineraryStepResponse step(int day, String mode, String cost, String placeCost, TransportRoute.Fare fare,
                                              String costBasis) {
        TransportRoute route = fare == null ? null : new TransportRoute("GTFS_SCHEDULE", "GTFS_SCHEDULE", "FOUND",
                "otp", null, null, null, null, null, 0, 0, List.of(), fare, null, null, null);
        return new ItineraryStepResponse(1L, 1, day, "10:00", "11:00", null, mode, mode == null ? null : 20,
                BigDecimal.ONE, cost == null ? null : new BigDecimal(cost), null, null, null,
                placeCost == null ? null : new BigDecimal(placeCost), List.of(), false, route, costBasis, false, null, List.of());
    }

    @Test
    void accessChargeCountsOnceInDailyAndOverallBudgetWithoutConfirmingTravel() {
        var ticket = TransportRoute.Fare.of(BigDecimal.valueOf(1800), "JPY", "PERSON", "ESTIMATED",
                "transport_access", null, null, List.of()).forParty(2, 1);
        var costs = ItineraryResponse.CostSummary.of(List.of(step(2, "TRAM", "2000", "30000", null)),
                BigDecimal.valueOf(60000), List.of(new AccessFares.Charge(2, 1, "GONDOLA", ticket)));
        assertThat(costs.days().getFirst().transportCost()).isEqualByComparingTo("32240");
        assertThat(costs.total()).isEqualByComparingTo("62240");
        assertThat(costs.overBudget()).isTrue();
        assertThat(costs.transportConfirmed()).isFalse();
    }

    @Test
    void 요금을_모르는_이동은_0원으로_더하지_않고_따로_세어_합계를_확정하지_않는다() {
        TransportRoute.Fare known = TransportRoute.Fare.of(new BigDecimal("1500"), "KRW", TransportRoute.Fare.PERSON,
                "PUBLIC_DATA", "otp", null, null, List.of()).forParty(2, 4);
        TransportRoute.Fare unknown = TransportRoute.Fare.unknown(TransportRoute.Fare.PERSON, "otp-kr", null)
                .forParty(2, 4);
        ItineraryResponse.CostSummary c = ItineraryResponse.CostSummary.of(List.of(
                step(1, null, null, "30000", null),
                step(1, "BUS", "3000", "20000", known),
                step(2, "SUBWAY", null, "10000", unknown)), new BigDecimal("50000"));

        assertThat(c.transportCost()).isEqualByComparingTo("3000");
        assertThat(c.unknownTransportLegs()).isEqualTo(1);
        assertThat(c.complete()).isFalse();
        assertThat(c.total()).isEqualByComparingTo("63000");
        assertThat(c.perPerson()).isEqualByComparingTo("31500");
        assertThat(c.overBudget()).as("아는 금액만으로 예산을 넘는다").isTrue();
        assertThat(c.days()).extracting(ItineraryResponse.CostSummary.Day::unknownTransportLegs).containsExactly(0, 1);
        assertThat(c.fareBasis()).containsEntry("PUBLIC_DATA", 1).containsEntry("UNKNOWN", 1);
    }

    @Test
    void 시설_입장료가_확인돼도_내부_식사비는_별도로_미확인이다() {
        var lunch = new EmbeddedMeals.Break(1, EmbeddedMeals.Meal.LUNCH, EmbeddedMeals.Setting.INSIDE_FACILITY,
                "12:00", "12:40", "테마파크", "UNKNOWN");
        var day = new ItineraryStepResponse(1L, 1, 1, "10:00", "18:00", null, null, null,
                null, null, null, null, null, BigDecimal.valueOf(55_000), List.of(),
                false, null, "CONFIRMED", false, null, List.of(lunch));
        var costs = ItineraryResponse.CostSummary.of(List.of(day), BigDecimal.valueOf(85_000));

        assertThat(costs.total()).isEqualByComparingTo("55000");
        assertThat(costs.unknownPlaceCosts()).isEqualTo(1);
        assertThat(costs.days().getFirst().unknownPlaceCosts()).isEqualTo(1);
        assertThat(costs.complete()).isFalse();
        assertThat(costs.overBudget()).isNull();
    }

    @Test
    void 통행료_주차비_대여료처럼_빠진_항목이_있으면_금액을_다_알아도_확정하지_않는다() {
        TransportRoute.Fare fuel = TransportRoute.Fare.of(new BigDecimal("16000"), "KRW", TransportRoute.Fare.VEHICLE,
                "ESTIMATED", "distance estimate", null, null, List.of("TOLL", "PARKING", "RENTAL_FEE")).forParty(4, 5);
        ItineraryResponse.CostSummary c = ItineraryResponse.CostSummary.of(List.of(
                step(1, "CAR", "16000", "10000", fuel)), new BigDecimal("50000"));

        assertThat(c.unknownTransportLegs()).isZero();
        assertThat(c.complete()).isFalse();
        assertThat(c.excludes()).containsExactly("PARKING", "RENTAL_FEE", "TOLL");
        assertThat(c.overBudget()).as("빠진 항목이 있어 예산 안이라고 판단하지 않는다").isNull();
    }

    @Test
    void 모든_금액을_알고_예산_안이면_예산을_지킨다고_본다_모르는_금액이_있으면_판단하지_않는다() {
        ItineraryResponse.CostSummary complete = ItineraryResponse.CostSummary.of(List.of(
                step(1, "WALK", "0", "10000", null)), new BigDecimal("50000"));
        ItineraryResponse.CostSummary partial = ItineraryResponse.CostSummary.of(List.of(
                step(1, "BUS", null, "10000", null)), new BigDecimal("50000"));

        assertThat(complete.overBudget()).isFalse();
        assertThat(complete.perPerson()).as("인원을 모르면 인당 금액을 내지 않는다").isNull();
        assertThat(partial.overBudget()).isNull();
    }

    private static TransportRoute.Fare won(String amount, String basis) {
        return TransportRoute.Fare.of(new BigDecimal(amount), "KRW", TransportRoute.Fare.PERSON, basis, "t", null, null,
                List.of());
    }

    @Test
    void 추정_운임이_하나라도_있으면_금액을_다_알아도_교통비를_확정으로_보이지_않는다() {
        ItineraryResponse.CostSummary estimated = ItineraryResponse.CostSummary.of(List.of(
                step(1, "BUS", "1500", "10000", won("1500", "OFFICIAL_TABLE")),
                step(1, "SUBWAY", "1750", null, won("1750", "ESTIMATED"))), new BigDecimal("50000"));
        ItineraryResponse.CostSummary firm = ItineraryResponse.CostSummary.of(List.of(
                step(1, "BUS", "1500", "10000", won("1500", "OFFICIAL_TABLE")),
                step(1, "TRAIN", "23700", null, won("23700", "CONFIRMED")),
                step(1, "WALK", "0", null, TransportRoute.Fare.of(BigDecimal.ZERO, null, TransportRoute.Fare.PERSON,
                        "FREE", "walk", null, null, List.of()))), new BigDecimal("50000"));

        assertThat(estimated.complete()).isTrue();
        assertThat(estimated.transportConfirmed()).isFalse();
        assertThat(firm.transportConfirmed()).isTrue();
    }

    @Test
    void 근거_없는_옛_구간이나_빠진_항목이_있으면_교통비를_확정하지_않는다() {
        ItineraryResponse.CostSummary legacy = ItineraryResponse.CostSummary.of(List.of(
                step(1, "BUS", "1500", null, null)), null);
        ItineraryResponse.CostSummary taxi = ItineraryResponse.CostSummary.of(List.of(
                step(1, "TAXI", "8000", null, TransportRoute.Fare.of(new BigDecimal("8000"), "KRW",
                        TransportRoute.Fare.VEHICLE, "OFFICIAL_TABLE", "t", null, null, List.of("TIME_CHARGE")))), null);

        assertThat(legacy.transportConfirmed()).isFalse();
        assertThat(taxi.transportConfirmed()).isFalse();
    }

    @Test
    void 입장료를_모르는_장소는_0원으로_더하지_않고_세어_합계를_확정하지_않는다() {
        ItineraryResponse.CostSummary c = ItineraryResponse.CostSummary.of(List.of(
                step(1, "WALK", "0", "15000", null, "CONFIRMED"),
                step(1, "WALK", "0", null, null, "UNKNOWN"),
                step(2, "WALK", "0", "9000", null, "CONFIRMED")), new BigDecimal("100000"));

        assertThat(c.unknownPlaceCosts()).isEqualTo(1);
        assertThat(c.placeCost()).isEqualByComparingTo("24000");
        assertThat(c.complete()).isFalse();
        assertThat(c.overBudget()).as("모르는 입장료가 있어 예산 안이라고 판단하지 않는다").isNull();
        assertThat(c.days()).extracting(ItineraryResponse.CostSummary.Day::unknownPlaceCosts).containsExactly(1, 0);
        assertThat(c.placeConfirmed()).isTrue();
    }

    @Test
    void 추정_장소_비용이_하나라도_있으면_장소_비용을_확정으로_보지_않는다() {
        ItineraryResponse.CostSummary c = ItineraryResponse.CostSummary.of(List.of(
                step(1, "WALK", "0", "15000", null, "CONFIRMED"),
                step(1, "WALK", "0", "13000", null, "ESTIMATED")), null);

        assertThat(c.placeConfirmed()).isFalse();
        assertThat(c.unknownPlaceCosts()).isZero();
    }
}
