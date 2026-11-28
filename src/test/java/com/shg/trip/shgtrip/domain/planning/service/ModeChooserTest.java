package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ModeChooserTest {

    private static final long NO_CAP = Long.MAX_VALUE;

    private static TransportLeg transit(int minutes, int transfers, int walk, int wait, Integer won) {
        List<TransportRoute.Leg> legs = new ArrayList<>();
        legs.add(new TransportRoute.Leg("WALK", null, null, "a", "s", null, null, walk));
        legs.add(new TransportRoute.Leg("BUS", "1", null, "s", "t", null, null, minutes - walk - wait));
        TransportRoute.Fare fare = won == null ? TransportRoute.Fare.unknown(TransportRoute.Fare.PERSON, "t", null)
                : TransportRoute.Fare.of(BigDecimal.valueOf(won), "KRW", TransportRoute.Fare.PERSON, "OFFICIAL_TABLE",
                "t", null, null, List.of());
        return new TransportLeg("BUS", minutes, BigDecimal.TEN, won == null ? null : BigDecimal.valueOf(won),
                new TransportRoute("GTFS_SCHEDULE", "GTFS_SCHEDULE", "FOUND", "otp", null, 1L, 2L, null, null, wait,
                        transfers, legs, fare, null, null, null));
    }

    private static TransportLeg taxi(int minutes, Integer won) {
        TransportRoute.Fare fare = won == null ? TransportRoute.Fare.unknown(TransportRoute.Fare.VEHICLE, "t", null)
                : TransportRoute.Fare.of(BigDecimal.valueOf(won), "KRW", TransportRoute.Fare.VEHICLE, "OFFICIAL_TABLE",
                "t", null, null, List.of());
        return new TransportLeg("TAXI", minutes, BigDecimal.TEN, won == null ? null : BigDecimal.valueOf(won),
                new TransportRoute("ESTIMATED", "ROAD_NETWORK", "FOUND", "valhalla", null, 1L, 2L, null, null, null, 0,
                        List.of(new TransportRoute.Leg("TAXI", null, null, "a", "b", null, null, minutes)), fare, null,
                        null, null));
    }

    private static TransportLeg walk(int minutes) {
        return new TransportLeg("WALK", minutes, BigDecimal.ONE, BigDecimal.ZERO,
                new TransportRoute("ESTIMATED", "ROAD_NETWORK", "FOUND", "valhalla", null, 1L, 2L, null, null, null, 0,
                        List.of(new TransportRoute.Leg("WALK", null, null, "a", "b", null, null, minutes)),
                        TransportRoute.Fare.of(BigDecimal.ZERO, null, TransportRoute.Fare.PERSON, "FREE", "walk", null,
                                null, List.of()), null, null, null));
    }

    private static ModeChooser.Traveler traveler(int party, Integer dayBudget, boolean burdened) {
        BigDecimal budget = dayBudget == null ? null : BigDecimal.valueOf(dayBudget);
        long cap = dayBudget == null ? NO_CAP : Math.round(dayBudget * 0.15);
        return new ModeChooser.Traveler(party, budget, cap, burdened, false, false);
    }

    private static ModeChooser.Decision choose(ModeChooser.Traveler t, TransportLeg... legs) {
        List<ModeChooser.Candidate> c = new ArrayList<>();
        for (TransportLeg l : legs) {
            c.add(new ModeChooser.Candidate("TAXI".equals(l.mode()) ? "TAXI" : "WALK".equals(l.mode()) ? "WALK"
                    : "TRANSIT", l, "TAXI".equals(l.mode()) ? 4 : 1, null));
        }
        return ModeChooser.choose(c, t);
    }

    @Test
    void 혼자면_대중교통이고_넷이면_차_한_대_요금을_나눠_택시다() {
        TransportLeg bus = transit(40, 1, 8, 5, 1500);
        TransportLeg cab = taxi(15, 15000);

        ModeChooser.Decision solo = choose(traveler(1, null, false), bus, cab);
        ModeChooser.Decision four = choose(traveler(4, null, false), bus, cab);

        assertThat(solo.chosen().mode()).isEqualTo("TRANSIT");
        assertThat(solo.alternatives()).singleElement().satisfies(o -> {
            assertThat(o.mode()).isEqualTo("TAXI");
            assertThat(o.partyWon()).isEqualByComparingTo("15000");
        });
        assertThat(four.chosen().mode()).isEqualTo("TAXI");
        assertThat(four.reasons()).contains("FASTEST", "PARTY_SHARES_VEHICLE");
        assertThat(four.alternatives().getFirst().partyWon()).as("넷의 대중교통 요금").isEqualByComparingTo("6000");
    }

    @Test
    void 예산이_적으면_같은_넷이라도_대중교통이다() {
        TransportLeg bus = transit(40, 1, 8, 5, 1500);
        TransportLeg cab = taxi(15, 20000);

        ModeChooser.Decision tight = choose(traveler(4, 120_000, false), bus, cab);

        assertThat(tight.chosen().mode()).isEqualTo("TRANSIT");
        assertThat(tight.reasons()).contains("CHEAPEST");
        assertThat(choose(traveler(4, null, false), bus, cab).chosen().mode()).isEqualTo("TAXI");
    }

    @Test
    void 대중교통보다_더_드는_금액이_하루_예산_몫을_넘는_택시는_고르지_않는다() {
        ModeChooser.Decision d = choose(traveler(1, 50_000, false), transit(120, 2, 20, 30, 1500), taxi(25, 15000));

        assertThat(d.chosen().mode()).isEqualTo("TRANSIT");
        assertThat(d.reasons()).containsExactly("ONLY_FEASIBLE");
        assertThat(d.alternatives().getFirst().why()).isEqualTo("OVER_BUDGET");
    }

    @Test
    void 예산이_있는데_택시_요금을_모르면_고르지_않는다() {
        ModeChooser.Decision d = choose(traveler(4, 500_000, false), transit(90, 2, 20, 10, 1500), taxi(20, null));

        assertThat(d.chosen().mode()).isEqualTo("TRANSIT");
        assertThat(d.alternatives().getFirst().why()).isEqualTo("FARE_UNKNOWN");
        assertThat(d.alternatives().getFirst().partyWon()).isNull();
    }

    @Test
    void 짐이나_느린_동행이_있으면_갈아타기와_걷기가_많은_대중교통보다_택시다() {
        TransportLeg bus = transit(45, 2, 20, 5, 1500);
        TransportLeg cab = taxi(25, 30000);

        assertThat(choose(traveler(2, null, false), bus, cab).chosen().mode()).isEqualTo("TRANSIT");
        ModeChooser.Decision burdened = choose(traveler(2, null, true), bus, cab);
        assertThat(burdened.chosen().mode()).isEqualTo("TAXI");
        assertThat(burdened.reasons()).contains("LUGGAGE_OR_COMPANION", "LESS_WALKING", "FEWER_TRANSFERS");
    }

    @Test
    void 가까우면_기다리고_내는_대중교통보다_걷는다() {
        ModeChooser.Decision d = choose(traveler(1, null, false), transit(12, 0, 2, 6, 1500), walk(14));

        assertThat(d.chosen().mode()).isEqualTo("WALK");
        assertThat(d.reasons()).contains("SHORT_WALK", "CHEAPEST");
    }

    @Test
    void 차이가_작으면_돈이_덜_드는_쪽이다() {
        ModeChooser.Decision walkNear = choose(traveler(1, null, false), transit(12, 0, 2, 2, 1500), walk(16));
        ModeChooser.Decision taxiNear = choose(traveler(2, null, false), taxi(5, 4800), walk(16));

        assertThat(walkNear.chosen().mode()).isEqualTo("WALK");
        assertThat(taxiNear.chosen().mode()).as("택시 5분+잡는 시간과 도보 16분").isEqualTo("WALK");
    }

    @Test
    void 그_시각_운행이_없는_후보는_고르지_않는다() {
        TransportLeg cab = taxi(15, 15000);
        TransportLeg none = new TransportLeg("BUS", 10, BigDecimal.TEN, null, transit(10, 0, 2, 0, 1500).route()
                .markedUnreachable());

        ModeChooser.Decision d = choose(traveler(1, null, false), none, cab);

        assertThat(d.chosen().mode()).isEqualTo("TAXI");
        assertThat(d.alternatives().getFirst().why()).isEqualTo("NO_SERVICE");
    }

    @Test
    void 거리_추정으로_이길_여지가_없으면_묻지_않는다() {
        ModeChooser.Candidate bus = new ModeChooser.Candidate("TRANSIT", transit(35, 0, 5, 5, 1500), 1, null);
        ModeChooser.Candidate guess = new ModeChooser.Candidate("TAXI", DayBuilder.taxiLeg(BigDecimal.valueOf(6)), 4,
                DayBuilder.taxiLeg(BigDecimal.valueOf(6)).cost());

        assertThat(ModeChooser.worthAsking(bus, guess, traveler(1, null, false))).isFalse();
        assertThat(ModeChooser.worthAsking(bus, guess, traveler(4, null, false))).isTrue();
    }
}
