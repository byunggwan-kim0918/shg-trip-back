package com.shg.trip.shgtrip.domain.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TransitFareTableTest {

    private static final GeoPoint SEOUL = new GeoPoint(37.5665, 126.9780);
    private static final GeoPoint TOKYO = new GeoPoint(35.6812, 139.7671);
    private static final OffsetDateTime T = OffsetDateTime.parse("2026-12-05T10:00:00+09:00");
    private static AdminAreas areas;

    private static final String HEADER = "country,area,mode,operator,line,route_type,component,currency,pricing,amount,"
            + "base_meters,step_meters,step_amount,bands,group,medium,basis,valid_from,source\n";

    @BeforeAll
    static void load() throws Exception {
        try (var in = new ClassPathResource("routing/admin-areas.json").getInputStream()) {
            areas = AdminAreas.read(in, new ObjectMapper(), 3);
        }
    }

    private static TransitFareTable table(String rules, String bands, String groups) {
        return new TransitFareTable(
                TransitFareTable.readRules(stream(HEADER + rules)),
                TransitFareTable.readBands(stream("table,max_km,amount,currency,source\n" + bands)),
                TransitFareTable.readGroups(stream("group,window_minutes,rule\n" + groups)), areas);
    }

    private static java.io.InputStream stream(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    private static RouteLeg ride(LegMode mode, GeoPoint at, int startMin, int minutes, int meters, String line,
                                 String operator, Integer routeType) {
        RouteLeg l = new RouteLeg(mode, "a", "b", at, at, T.plusMinutes(startMin), T.plusMinutes(startMin + minutes),
                minutes * 60, meters, line, operator, false);
        return routeType == null ? l : l.withBoarding(new RouteLeg.Boarding(null, null, null, null, routeType, null,
                null, null, null, null, null, null));
    }

    private static RouteLeg walk(int startMin, int minutes) {
        return new RouteLeg(LegMode.WALK, "a", "b", SEOUL, SEOUL, T.plusMinutes(startMin),
                T.plusMinutes(startMin + minutes), minutes * 60, 300, null, null, false);
    }

    @Test
    void 구역_행이_나라_행보다_먼저이고_요금을_모르는_탈_것은_비워_둔다() {
        TransitFareTable t = table("""
                KR,KR,BUS,,,,FARE,KRW,FLAT,1400,,,,,,CARD,OFFICIAL_TABLE,,u
                KR,KR-11,BUS,,,,FARE,KRW,FLAT,1500,,,,,,CARD,OFFICIAL_TABLE,,u
                """, "", "");

        List<RouteLeg> out = t.priced(List.of(ride(LegMode.BUS, SEOUL, 0, 10, 3000, "472", "KTDB", null),
                ride(LegMode.FERRY, SEOUL, 20, 10, 3000, "x", "KTDB", null)));

        assertThat(out.get(0).fare().amount()).isEqualByComparingTo("1500");
        assertThat(out.get(0).fare().kind()).isEqualTo(Fare.Kind.TICKET_TABLE);
        assertThat(out.get(1).fare()).isNull();
    }

    @Test
    void 공급자가_준_요금은_덮지_않는다() {
        TransitFareTable t = table("KR,KR,BUS,,,,FARE,KRW,FLAT,1500,,,,,,CARD,OFFICIAL_TABLE,,u\n", "", "");
        RouteLeg given = ride(LegMode.BUS, SEOUL, 0, 10, 3000, "472", "KTDB", null)
                .withFare(new Fare(BigDecimal.valueOf(1700), "KRW", Fare.Kind.TICKET_OFFICIAL));

        assertThat(t.priced(List.of(given)).getFirst().fare().amount()).isEqualByComparingTo("1700");
    }

    @Test
    void 같은_묶음으로_이어_타면_거리를_합쳐_한_번_매기고_뒤_탈_것은_0이다() {
        TransitFareTable t = table("""
                KR,KR-11,BUS,,,,FARE,KRW,DISTANCE,1500,10000,5000,100,,kr-capital,CARD,OFFICIAL_TABLE,,u
                KR,KR-11,SUBWAY,,,,FARE,KRW,DISTANCE,1550,10000,5000,100,,kr-capital,CARD,OFFICIAL_TABLE,,u
                """, "", "kr-capital,30,DISTANCE_SUM\n");

        List<RouteLeg> out = t.priced(List.of(ride(LegMode.BUS, SEOUL, 0, 15, 6000, "472", "KTDB", null), walk(15, 5),
                ride(LegMode.SUBWAY, SEOUL, 25, 20, 20000, "서울2호선", "KTDB", null)));

        assertThat(out.get(0).fare().amount()).as("26km: 1550 + 4구간").isEqualByComparingTo("1950");
        assertThat(out.get(0).fare().kind()).as("거리 오차로 금액이 바뀌는 구간").isEqualTo(Fare.Kind.TICKET_ESTIMATE);
        assertThat(out.get(2).fare().amount()).isEqualByComparingTo("0");
    }

    @Test
    void 갈아타기_간격이_묶음_기한을_넘으면_따로_낸다() {
        TransitFareTable t = table("KR,KR-11,BUS,,,,FARE,KRW,FLAT,1500,,,,,kr-capital,CARD,OFFICIAL_TABLE,,u\n", "",
                "kr-capital,30,DISTANCE_SUM\n");

        List<RouteLeg> out = t.priced(List.of(ride(LegMode.BUS, SEOUL, 0, 10, 3000, "1", "KTDB", null),
                ride(LegMode.BUS, SEOUL, 60, 10, 3000, "2", "KTDB", null)));

        assertThat(out).extracting(l -> l.fare().amount().intValue()).containsExactly(1500, 1500);
    }

    @Test
    void 가장_비싼_요금만_내는_묶음() {
        TransitFareTable t = table("""
                KR,KR-11,BUS,,^M,,FARE,KRW,FLAT,3000,,,,,kr-x,CARD,OFFICIAL_TABLE,,u
                KR,KR-11,BUS,,,,FARE,KRW,FLAT,1500,,,,,kr-x,CARD,OFFICIAL_TABLE,,u
                """, "", "kr-x,30,MAX_FARE\n");

        List<RouteLeg> out = t.priced(List.of(ride(LegMode.BUS, SEOUL, 0, 10, 3000, "472", "KTDB", null),
                ride(LegMode.BUS, SEOUL, 15, 30, 20000, "M7106", "KTDB", null)));

        assertThat(out).extracting(l -> l.fare().amount().intValue()).containsExactly(3000, 0);
    }

    @Test
    void 거리_구간표와_특급_요금을_더하고_노선_종류로_가린다() {
        TransitFareTable t = table("""
                JP,JP,RAIL,^JR$,,,FARE,JPY,BANDS,,,,,jr-main,jr,ANY,OFFICIAL_TABLE,,u
                JP,JP,RAIL,^JR$,,101,SURCHARGE,JPY,BANDS,,,,,shinkansen,,ANY,ESTIMATED,,u
                """, """
                jr-main,100,1980,JPY,u
                jr-main,600,9790,JPY,u
                shinkansen,600,4920,JPY,u
                """, "");

        RouteLeg bullet = ride(LegMode.RAIL, TOKYO, 0, 135, 513_000, "のぞみ1号", "JR", 101);
        RouteLeg local = ride(LegMode.RAIL, TOKYO, 0, 60, 50_000, "東海道線", "JR", 106);

        Fare b = t.priced(List.of(bullet)).getFirst().fare();
        Fare l = t.priced(List.of(local)).getFirst().fare();
        assertThat(b.amount()).isEqualByComparingTo("14710");
        assertThat(b.kind()).isEqualTo(Fare.Kind.TICKET_ESTIMATE);
        assertThat(l.amount()).isEqualByComparingTo("1980");
        assertThat(l.kind()).as("50km는 ±10%여도 같은 구간").isEqualTo(Fare.Kind.TICKET_TABLE);
    }

    @Test
    void 시행일이_지난_가장_새_행을_쓴다() {
        TransitFareTable t = table("""
                KR,KR-11,BUS,,,,FARE,KRW,FLAT,1200,,,,,,CARD,OFFICIAL_TABLE,2020-01-01,u
                KR,KR-11,BUS,,,,FARE,KRW,FLAT,1500,,,,,,CARD,OFFICIAL_TABLE,2026-01-01,u
                KR,KR-11,BUS,,,,FARE,KRW,FLAT,1800,,,,,,CARD,OFFICIAL_TABLE,2027-06-01,u
                """, "", "");

        assertThat(t.priced(List.of(ride(LegMode.BUS, SEOUL, 0, 10, 3000, "1", "KTDB", null))).getFirst().fare()
                .amount()).isEqualByComparingTo("1500");
    }

    @Test
    void 배포된_요금표를_읽는다() throws Exception {
        try (var r = new ClassPathResource(RouteProviderRegistry.TRANSIT_FARES).getInputStream();
             var b = new ClassPathResource(RouteProviderRegistry.TRANSIT_FARE_BANDS).getInputStream();
             var g = new ClassPathResource(RouteProviderRegistry.TRANSIT_FARE_GROUPS).getInputStream()) {
            List<TransitFareTable.Rule> rules = TransitFareTable.readRules(r);
            Map<String, List<TransitFareTable.Band>> bands = TransitFareTable.readBands(b);
            TransitFareTable.readGroups(g);
            assertThat(rules).isNotEmpty();
            assertThat(rules).allSatisfy(rule -> {
                assertThat(rule.source()).isNotBlank();
                if (rule.pricing() == TransitFareTable.Pricing.BANDS) assertThat(bands).containsKey(rule.bands());
            });
        }
    }
}
