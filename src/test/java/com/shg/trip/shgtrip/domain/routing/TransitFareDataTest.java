package com.shg.trip.shgtrip.domain.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 배포 요금표의 대표 구간 요금. 표를 고치면 이 값이 공시 요금과 맞는지 다시 확인한다. */
class TransitFareDataTest {

    private static final OffsetDateTime T = OffsetDateTime.parse("2026-12-05T10:00:00+09:00");
    private static TransitFareTable table;

    @BeforeAll
    static void load() throws Exception {
        AdminAreas areas;
        try (var in = new ClassPathResource("routing/admin-areas.json").getInputStream()) {
            areas = AdminAreas.read(in, new ObjectMapper(), 3);
        }
        try (var r = new ClassPathResource(RouteProviderRegistry.TRANSIT_FARES).getInputStream();
             var b = new ClassPathResource(RouteProviderRegistry.TRANSIT_FARE_BANDS).getInputStream();
             var g = new ClassPathResource(RouteProviderRegistry.TRANSIT_FARE_GROUPS).getInputStream()) {
            table = new TransitFareTable(TransitFareTable.readRules(r), TransitFareTable.readBands(b),
                    TransitFareTable.readGroups(g), areas);
        }
    }

    private static RouteLeg ride(LegMode mode, double lat, double lng, int start, int minutes, int meters, String line,
                                 String operator, Integer type) {
        GeoPoint p = new GeoPoint(lat, lng);
        RouteLeg l = new RouteLeg(mode, "a", "b", p, p, T.plusMinutes(start), T.plusMinutes(start + minutes),
                minutes * 60, meters, line, operator, false);
        return type == null ? l : l.withBoarding(new RouteLeg.Boarding(null, null, null, null, type, null, null, null,
                null, null, null, null));
    }

    private static List<Integer> fares(RouteLeg... legs) {
        return table.priced(List.of(legs)).stream().map(l -> l.fare() == null ? null : l.fare().amount().intValue())
                .toList();
    }

    @Test
    void 도시별_기본_요금() {
        assertThat(fares(ride(LegMode.BUS, 37.5665, 126.978, 0, 15, 5000, "472", "KTDB", 3))).containsExactly(1500);
        assertThat(fares(ride(LegMode.BUS, 37.5665, 126.978, 0, 10, 2000, "종로01", "KTDB", 3))).as("서울 마을버스")
                .containsExactly(1200);
        assertThat(fares(ride(LegMode.BUS, 33.5, 126.53, 0, 30, 15000, "201", "KTDB", 3))).as("제주").containsExactly(1150);
    }

    @Test
    void 신칸센은_운임에_특급_요금을_더한다() {
        assertThat(fares(ride(LegMode.RAIL, 35.6812, 139.7671, 0, 150, 553000, "のぞみ1号", "JR", 101)))
                .as("도쿄→신오사카 운임 8,910 + 노조미 지정석 5,810").containsExactly(14720);
    }

    @Test
    void 서울_시내버스와_지하철_환승은_거리를_합쳐_한_번_낸다() {
        List<Integer> f = fares(ride(LegMode.BUS, 37.5665, 126.978, 0, 15, 6000, "472", "KTDB", 3),
                ride(LegMode.SUBWAY, 37.5665, 126.978, 20, 25, 20000, "서울2호선", "KTDB", 1));
        assertThat(f.get(1)).isZero();
        assertThat(f.get(0)).isBetween(1500, 2200);
    }
}
