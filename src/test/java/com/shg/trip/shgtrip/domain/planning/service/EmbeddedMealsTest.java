package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceData;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class EmbeddedMealsTest {
    private static final LocalDate TRAVEL_DATE = LocalDate.of(2027, 4, 10);

    @Test
    void 긴_테마파크_체류에_추가_이동이나_체류를_더하지_않고_식사시간을_확보한다() {
        String name = "유니버설 스튜디오 재팬";
        String category = "Arts and Entertainment > Amusement Park";
        PlaceCandidate park = new PlaceCandidate(1, 41L, name, null, category, List.of(), "Osaka", "JP",
                null, null, null, null, 0, null, null, null, 420, true, null, null, null, null,
                "SIGHT", null, false, null);
        var step = new StepData(1, 1, "09:00", "16:00",
                new PlaceData(name, null, category, "Osaka", "JP", null, null, 41L, null),
                List.of(), null, null, null, null, null, null);

        assertThat(EmbeddedMeals.forTrip(List.of(step), List.of(park), TRAVEL_DATE))
                .containsExactly(new EmbeddedMeals.Break(1, EmbeddedMeals.Meal.LUNCH,
                        EmbeddedMeals.Setting.INSIDE_FACILITY, "11:30", "12:10", name, "UNKNOWN"));
        assertThat(step.startTime()).isEqualTo("09:00");
        assertThat(step.endTime()).isEqualTo("16:00");
    }

    @Test
    void 실제_같은_역_환승에서만_다음_탑승_여유를_남기고_식사한다() {
        var clean = transfer("GTFS_SCHEDULE", "station-B", "13:00");
        assertThat(EmbeddedMeals.forTrip(List.of(clean), List.of(), TRAVEL_DATE))
                .containsExactly(new EmbeddedMeals.Break(2, EmbeddedMeals.Meal.LUNCH,
                        EmbeddedMeals.Setting.STATION_TRANSFER, "11:45", "12:25", "환승역", "UNKNOWN"));

        assertThat(EmbeddedMeals.forTrip(List.of(transfer("UNVERIFIED_SCHEDULE", "station-B", "13:00")),
                List.of(), TRAVEL_DATE)).isEmpty();
        assertThat(EmbeddedMeals.forTrip(List.of(transfer("GTFS_SCHEDULE", "station-C", "13:00")),
                List.of(), TRAVEL_DATE)).isEmpty();
        assertThat(EmbeddedMeals.forTrip(List.of(transfer("GTFS_SCHEDULE", "station-B", "12:40")),
                List.of(), TRAVEL_DATE)).isEmpty();
        assertThat(EmbeddedMeals.forTrip(List.of(clean), List.of(), TRAVEL_DATE.plusDays(1))).isEmpty();
    }

    private static StepData transfer(String basis, String outboundStation, String depart) {
        var first = leg("출발역", "환승역", "station-A", "station-B", "10:50", "11:40");
        var second = leg("환승역", "도착역", outboundStation, "station-D", depart, "13:40");
        var route = new TransportRoute(basis, basis, "FOUND", "otp", null, 1L, 2L,
                first.departAt(), second.arriveAt(), 80, 1, List.of(first, second), null, null, null, null);
        return new StepData(2, 1, "13:45", "14:40", new PlaceData("도착지", null, null, null, "JP"),
                List.of(), "TRAIN", 175, null, null, null, null, route);
    }

    private static TransportRoute.Leg leg(String from, String to, String fromId, String toId,
                                          String departure, String arrival) {
        return new TransportRoute.Leg("TRAIN", null, null, from, to, at(departure), at(arrival), 50,
                null, null, null, null, null, fromId, toId, null, null, null, null, null, null, null, null);
    }

    private static String at(String time) {
        return TRAVEL_DATE + "T" + time + ":00+09:00";
    }
}
