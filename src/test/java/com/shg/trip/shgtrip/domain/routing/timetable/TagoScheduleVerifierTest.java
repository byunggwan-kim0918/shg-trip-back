package com.shg.trip.shgtrip.domain.routing.timetable;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.routing.GeoPoint;
import com.shg.trip.shgtrip.domain.routing.LegMode;
import com.shg.trip.shgtrip.domain.routing.ProviderCallBudget;
import com.shg.trip.shgtrip.domain.routing.RouteLeg;
import com.shg.trip.shgtrip.domain.routing.RouteStatus;
import com.shg.trip.shgtrip.domain.routing.RoutingHttp;
import com.shg.trip.shgtrip.domain.routing.RoutingProperties;
import com.shg.trip.shgtrip.domain.routing.ScheduleVerifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TagoScheduleVerifierTest {

    private final RoutingHttp http = mock(RoutingHttp.class);
    private final TagoTrainTimetable trains = mock(TagoTrainTimetable.class);
    private final ProviderCallBudget budget = mock(ProviderCallBudget.class);
    private TagoScheduleVerifier verifier;

    private static final OffsetDateTime DEP = OffsetDateTime.parse("2026-11-27T09:28:00+09:00");

    @BeforeEach
    void setUp() {
        when(budget.tryAcquire(anyString(), anyInt(), anyInt(), anyInt(), any())).thenReturn(true);
        RoutingProperties props = new RoutingProperties(true, 4, Map.of(),
                new RoutingProperties.TagoSettings(true, "https://apis.data.go.kr", "k", Duration.ofSeconds(5), 9000, false),
                null, null, null, null, false, null, null, null);
        verifier = new TagoScheduleVerifier(props, trains, http, new ObjectMapper(), budget, Clock.systemUTC());
        when(http.get(argThat((URI u) -> u != null && u.getPath().endsWith("GetCtyCodeList")), anyMap(), any()))
                .thenReturn(ok("{\"citycode\":\"11\",\"cityname\":\"서울\"}"));
        when(http.get(argThat((URI u) -> u != null && u.getPath().endsWith("GetCtyAcctoTrainSttnList")), anyMap(), any()))
                .thenReturn(ok("{\"nodeid\":\"NAT010000\",\"nodename\":\"서울\"},{\"nodeid\":\"NAT014445\",\"nodename\":\"부산\"}"));
        when(http.get(argThat((URI u) -> u != null && u.getPath().endsWith("GetExpBusTrminlList")), anyMap(), any()))
                .thenReturn(ok("{\"terminalId\":\"NAEK010\",\"terminalNm\":\"서울경부\"},{\"terminalId\":\"NAEK700\",\"terminalNm\":\"부산\"}"));
    }

    private static RoutingHttp.Response ok(String items) {
        return new RoutingHttp.Response(200, "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"items\":{\"item\":["
                + items + "]}}}}");
    }

    private static RouteLeg leg(LegMode mode, String from, String to, String line, String operator, int minutes) {
        GeoPoint p = new GeoPoint(37.5, 127.0);
        return new RouteLeg(mode, from, to, p, p, DEP, DEP.plusMinutes(minutes), minutes * 60, null, line, operator, false);
    }

    @Test
    void 정류장_이름의_도시_꼬리표와_역_접미사를_뗀다() {
        assertThat(TagoScheduleVerifier.normalize("서울경부[서울]")).isEqualTo("서울경부");
        assertThat(TagoScheduleVerifier.normalize("부산역")).isEqualTo("부산");
    }

    @Test
    void 코레일_열차는_같은_날_같은_출발_도착_편이_있으면_확정이다() {
        when(trains.trains(eq("NAT010000"), eq("NAT014445"), eq(LocalDate.of(2026, 11, 27)))).thenReturn(
                new TagoTrainTimetable.Result(RouteStatus.FOUND, List.of(new TagoTrainTimetable.ScheduledTrain("00023",
                        "KTX", "서울", "부산", DEP, DEP.plusMinutes(187), BigDecimal.TEN)), null));

        assertThat(verifier.verify(leg(LegMode.RAIL, "서울", "부산", "KTX", "코레일", 187)))
                .isEqualTo(ScheduleVerifier.Verdict.CONFIRMED);
        assertThat(verifier.verify(leg(LegMode.RAIL, "서울", "부산", "KTX", "코레일", 150)))
                .isEqualTo(ScheduleVerifier.Verdict.NOT_IN_OFFICIAL);
    }

    @Test
    void SRT와_역_이름을_못_찾은_구간과_운행_0편은_확인하지_못한_것이다() {
        when(trains.trains(anyString(), anyString(), any())).thenReturn(
                new TagoTrainTimetable.Result(RouteStatus.NO_CONNECTION, List.of(), "tago empty"));

        assertThat(verifier.verify(leg(LegMode.RAIL, "수서", "부산", "[SRT]경부선(하행)", "KTDB", 140)))
                .isEqualTo(ScheduleVerifier.Verdict.UNKNOWN);
        assertThat(verifier.verify(leg(LegMode.RAIL, "없는역", "부산", "KTX", "코레일", 140)))
                .isEqualTo(ScheduleVerifier.Verdict.UNKNOWN);
        assertThat(verifier.verify(leg(LegMode.RAIL, "서울", "부산", "KTX", "코레일", 140)))
                .isEqualTo(ScheduleVerifier.Verdict.UNKNOWN);
    }

    @Test
    void 같은_역_쌍_같은_날_시간표는_한_번만_받고_답을_못_받은_결과는_두지_않는다() {
        when(trains.trains(eq("NAT010000"), eq("NAT014445"), any())).thenReturn(
                new TagoTrainTimetable.Result(RouteStatus.UNAVAILABLE, List.of(), "timeout"),
                new TagoTrainTimetable.Result(RouteStatus.FOUND, List.of(new TagoTrainTimetable.ScheduledTrain("00023",
                        "KTX", "서울", "부산", DEP, DEP.plusMinutes(187), BigDecimal.TEN)), null));
        RouteLeg ktx = leg(LegMode.RAIL, "서울", "부산", "KTX", "코레일", 187);

        assertThat(verifier.verify(ktx)).isEqualTo(ScheduleVerifier.Verdict.UNKNOWN);
        assertThat(verifier.verify(ktx)).isEqualTo(ScheduleVerifier.Verdict.CONFIRMED);
        assertThat(verifier.verify(ktx)).isEqualTo(ScheduleVerifier.Verdict.CONFIRMED);

        org.mockito.Mockito.verify(trains, org.mockito.Mockito.times(2)).trains(eq("NAT010000"), eq("NAT014445"), any());
    }

    @Test
    void 고속버스는_TAGO_출발_시각과_맞으면_확정이다() {
        when(http.get(argThat((URI u) -> u != null && u.getPath().endsWith("GetStrtpntAlocFndExpbusInfo")), anyMap(), any()))
                .thenReturn(ok("{\"depPlandTime\":202611270928,\"arrPlandTime\":202611271328}"));

        assertThat(verifier.verify(leg(LegMode.BUS, "서울경부[서울]", "부산[부산]", "서울경부[서울]-부산[부산]_01", "KTDB", 240)))
                .isEqualTo(ScheduleVerifier.Verdict.CONFIRMED);
    }

    @Test
    void 시내버스는_다루지_않는다() {
        assertThat(verifier.verify(leg(LegMode.BUS, "서울역", "경복궁", "1711", "KTDB", 8)))
                .isEqualTo(ScheduleVerifier.Verdict.UNKNOWN);
    }

    private TagoScheduleVerifier at(String instant) {
        return at(instant, false);
    }

    private TagoScheduleVerifier at(String instant, boolean shipEnabled) {
        RoutingProperties props = new RoutingProperties(true, 4, Map.of(),
                new RoutingProperties.TagoSettings(true, "https://apis.data.go.kr", "k", Duration.ofSeconds(5), 9000, shipEnabled),
                null, null, null, null, false, null, null, null);
        return new TagoScheduleVerifier(props, trains, http, new ObjectMapper(), budget,
                Clock.fixed(java.time.Instant.parse(instant), java.time.ZoneOffset.UTC));
    }

    private void suburbs(String rows) {
        when(http.get(argThat((URI u) -> u != null && u.getPath().endsWith("GetSuberbsBusTrminlList")), anyMap(), any()))
                .thenReturn(ok("{\"terminalId\":\"NAI0511601\",\"terminalNm\":\"동서울\"},"
                        + "{\"terminalId\":\"NAI2613201\",\"terminalNm\":\"정선\"}"));
        when(http.get(argThat((URI u) -> u != null && u.getPath().endsWith("GetStrtpntAlocFndSuberbsBusInfo")), anyMap(), any()))
                .thenReturn(ok(rows));
        when(http.get(argThat((URI u) -> u != null && u.getPath().endsWith("GetStrtpntAlocFndExpbusInfo")), anyMap(), any()))
                .thenReturn(ok(""));
    }

    @Test
    void 이름의_도시_꼬리표와_종류_꼬리표와_공항_낱말을_뗀다() {
        assertThat(TagoScheduleVerifier.normalize("강릉<고속>[강릉]")).isEqualTo("강릉");
        assertThat(TagoScheduleVerifier.airport("김포[국제]")).isEqualTo("김포");
        assertThat(TagoScheduleVerifier.airport("김포국제공항")).isEqualTo("김포");
        assertThat(TagoScheduleVerifier.airport("포항.경주")).isEqualTo(TagoScheduleVerifier.airport("포항경주공항"));
    }

    @Test
    void 시외버스는_시각표가_있는_날이면_같은_출발_편을_확정하고_운임을_붙인다() {
        suburbs("{\"depPlandTime\":20261127092800,\"arrPlandTime\":20261127115800,\"charge\":30800,\"gradeNm\":\"우등\"}");

        ScheduleVerifier.Check c = at("2026-11-26T15:00:00Z")
                .check(leg(LegMode.BUS, "동서울[서울]", "정선[정선]", "동서울[서울]-정선[정선]_01", "KTDB", 150));

        assertThat(c.verdict()).isEqualTo(ScheduleVerifier.Verdict.CONFIRMED);
        assertThat(c.fare().amount()).isEqualByComparingTo("30800");
        assertThat(c.fare().kind()).isEqualTo(com.shg.trip.shgtrip.domain.routing.Fare.Kind.TICKET_OFFICIAL);
    }

    @Test
    void 시외버스_시각표_범위_밖_날짜는_시각을_확정하지_않고_가까운_날_같은_구간_운임만_쓴다() {
        suburbs("{\"depPlandTime\":20261121092800,\"arrPlandTime\":20261121115800,\"charge\":30800}");

        ScheduleVerifier.Check sameTime = at("2026-11-20T00:00:00Z")
                .check(leg(LegMode.BUS, "동서울[서울]", "정선[정선]", "동서울[서울]-정선[정선]_01", "KTDB", 150));

        assertThat(sameTime.verdict()).isEqualTo(ScheduleVerifier.Verdict.UNKNOWN);
        assertThat(sameTime.fare().amount()).isEqualByComparingTo("30800");
        assertThat(sameTime.fare().kind()).isEqualTo(com.shg.trip.shgtrip.domain.routing.Fare.Kind.TICKET_TABLE);
    }

    @Test
    void 시외버스_범위_밖_날짜에_같은_시각_편이_없으면_가장_싼_운임을_추정으로_쓴다() {
        suburbs("{\"depPlandTime\":20261121070000,\"charge\":30800},{\"depPlandTime\":20261121150000,\"charge\":23000}");

        ScheduleVerifier.Check c = at("2026-11-20T00:00:00Z")
                .check(leg(LegMode.BUS, "동서울[서울]", "정선[정선]", "동서울[서울]-정선[정선]_01", "KTDB", 150));

        assertThat(c.verdict()).isEqualTo(ScheduleVerifier.Verdict.UNKNOWN);
        assertThat(c.fare().amount()).isEqualByComparingTo("23000");
        assertThat(c.fare().kind()).isEqualTo(com.shg.trip.shgtrip.domain.routing.Fare.Kind.TICKET_ESTIMATE);
    }

    @Test
    void 국내선은_같은_날_같은_출발_편이_있으면_확정하고_편명과_공시_운임을_붙인다() {
        when(http.get(argThat((URI u) -> u != null && u.getPath().endsWith("GetArprtList")), anyMap(), any()))
                .thenReturn(ok("{\"airportId\":\"NAARKSS\",\"airportNm\":\"김포국제공항\"},"
                        + "{\"airportId\":\"NAARKPC\",\"airportNm\":\"제주국제공항\"}"));
        when(http.get(argThat((URI u) -> u != null && u.getPath().endsWith("GetFlightOpratInfoList")), anyMap(), any()))
                .thenReturn(ok("{\"depPlandTime\":202611270928,\"arrPlandTime\":202611271040,"
                        + "\"economyCharge\":61900,\"vihicleId\":\"OZ8911\"}"));

        ScheduleVerifier.Check hit = verifier.check(leg(LegMode.AIR, "김포[국제]", "제주[국제]", "김포-제주", "KTDB", 72));
        ScheduleVerifier.Check miss = verifier.check(leg(LegMode.AIR, "김포[국제]", "제주[국제]", "김포-제주", "KTDB", 140));

        assertThat(verifier.verify(leg(LegMode.AIR, "김포[국제]", "제주[국제]", "김포-제주", "KTDB", 70)))
                .isEqualTo(ScheduleVerifier.Verdict.NOT_IN_OFFICIAL);
        assertThat(hit.verdict()).isEqualTo(ScheduleVerifier.Verdict.CONFIRMED);
        assertThat(hit.trainNumber()).isEqualTo("OZ8911");
        assertThat(hit.fare().amount()).isEqualByComparingTo("61900");
        assertThat(hit.fare().kind()).isEqualTo(com.shg.trip.shgtrip.domain.routing.Fare.Kind.TICKET_TABLE);
        assertThat(miss.verdict()).as("도착 시각이 15분 넘게 다른 편").isEqualTo(ScheduleVerifier.Verdict.NOT_IN_OFFICIAL);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "TAGO_REPLAY_DIR", matches = ".+")
    void 공식_열차_항공_선박_응답의_운행일과_시각을_연결한다() throws Exception {
        var dir = java.nio.file.Path.of(System.getenv("TAGO_REPLAY_DIR"));
        var mapper = new ObjectMapper();
        var settings = new RoutingProperties(true, 4, Map.of(),
                new RoutingProperties.TagoSettings(true, "https://apis.data.go.kr", "fixture", Duration.ofSeconds(5), 9000, true),
                null, null, null, null, false, null, null, null);
        var train = mapper.readTree(dir.resolve("train.json").toFile());
        var day = java.time.LocalDate.parse(train.path("date").asText(), java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
        var clock = Clock.fixed(day.minusDays(1).atStartOfDay(java.time.ZoneId.of("Asia/Seoul")).toInstant(), java.time.ZoneOffset.UTC);
        var tago = new TagoTrainTimetable(settings, http, mapper, budget);
        var checker = new TagoScheduleVerifier(settings, tago, http, mapper, budget, clock);
        official("GetStrtpntAlocFndTrainInfo", train);
        var trains = tago.trains("NAT010000", "NAT014445", day);
        assertThat(trains.status()).isEqualTo(RouteStatus.FOUND);
        assertThat(trains.trains()).hasSize(train.path("total").asInt());
        assertThat(trains.trains()).allMatch(t -> t.departure().toLocalDate().equals(day)
                && t.arrival().isAfter(t.departure()) && "서울".equals(t.fromStation()) && "부산".equals(t.toStation()));
        var first = trains.trains().getFirst();
        assertThat(checker.verify(datedLeg(LegMode.RAIL, "서울", "부산", first.grade(), first.departure(), first.arrival())))
                .isEqualTo(ScheduleVerifier.Verdict.CONFIRMED);

        var air = mapper.readTree(dir.resolve("air.json").toFile());
        official("GetFlightOpratInfoList", air);
        when(http.get(argThat((URI u) -> u != null && u.getPath().endsWith("GetArprtList")), anyMap(), any()))
                .thenReturn(ok("{\"airportId\":\"NAARKSS\",\"airportNm\":\"김포국제공항\"},"
                        + "{\"airportId\":\"NAARKPC\",\"airportNm\":\"제주국제공항\"}"));
        var flight = air.path("rows").get(0);
        var verified = checker.check(datedLeg(LegMode.AIR, "김포", "제주", null,
                stamped(flight.path("depPlandTime").asText()), stamped(flight.path("arrPlandTime").asText())));
        assertThat(verified.verdict()).isEqualTo(ScheduleVerifier.Verdict.CONFIRMED);
        assertThat(verified.trainNumber()).isEqualTo(flight.path("vihicleId").asText());

        official("GetPortList", mapper.readTree(dir.resolve("ports_all.json").toFile()));
        var ferries = mapper.readTree(dir.resolve("ship.json").toFile());
        official("GetShipOpratInfoList", ferries);
        var row = ferries.path("rows").get(5);
        var checked = checker.check(datedLeg(LegMode.FERRY, row.path("depPlaceNm").asText(),
                row.path("arrPlaceNm").asText(), null, stamped(row.path("depPlandTime").asText()),
                stamped(row.path("arrPlandTime").asText())));
        assertThat(checked.verdict()).isEqualTo(ScheduleVerifier.Verdict.CONFIRMED);
        assertThat(checked.fare()).isNull();
    }

    private static RouteLeg datedLeg(LegMode mode, String from, String to, String line,
                                     OffsetDateTime depart, OffsetDateTime arrive) {
        return new RouteLeg(mode, from, to, null, null, depart, arrive,
                (int) Duration.between(depart, arrive).toSeconds(), null, line, null, false);
    }

    private static OffsetDateTime stamped(String stamp) {
        return java.time.LocalDateTime.parse(stamp, java.time.format.DateTimeFormatter.ofPattern("uuuuMMddHHmm"))
                .atZone(java.time.ZoneId.of("Asia/Seoul")).toOffsetDateTime();
    }

    private void official(String operation, com.fasterxml.jackson.databind.JsonNode captured) {
        String payload = "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"totalCount\":"
                + captured.path("total").asInt() + ",\"items\":{\"item\":" + captured.path("rows") + "}}}}";
        when(http.get(argThat((URI u) -> u != null && u.getPath().endsWith(operation)), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, payload));
    }

    private void ports(String names, int count) {
        var response = ok(names);
        when(http.get(argThat((URI u) -> u != null && u.getPath().endsWith("GetPortList")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200,
                        response.body().replace("\"body\":{", "\"body\":{\"totalCount\":" + count + ",")));
    }

    @Test
    void 여객선은_두_항구와_날짜가_포함된_출도착_시각을_모두_대조한다() {
        ports("""
                {"nodeId":"SEA96060","nodeNm":"목포항"},
                {"nodeId":"SEA96061","nodeNm":"제주항"},
                {"nodeId":"SEA96062","nodeNm":"완도항"}
                """, 3);
        when(http.get(argThat((URI u) -> u != null && u.getPath().endsWith("GetShipOpratInfoList")
                && u.getQuery().contains("depNodeId=SEA96060") && u.getQuery().contains("depPlandTime=20261127")),
                anyMap(), any())).thenReturn(ok("""
                {"depPlaceNm":"목포항","arrPlaceNm":"제주항","depPlandTime":"202611270928","arrPlandTime":"202611271158","charge":"30000"},
                {"depPlaceNm":"목포항","arrPlaceNm":"완도항","depPlandTime":"0928","arrPlandTime":"1158"},
                {"depPlaceNm":"완도항","arrPlaceNm":"제주항","depPlandTime":"202611270928","arrPlandTime":"202611271200"}
                """));
        var ship = at("2026-11-26T15:00:00Z", true);
        assertThat(verifier.verify(leg(LegMode.FERRY, "목포항", "제주항", null, null, 150)))
                .isEqualTo(ScheduleVerifier.Verdict.UNKNOWN);
        verify(http, never()).get(argThat((URI u) -> u != null && u.getPath().endsWith("GetPortList")), anyMap(), any());
        var hit = ship.check(leg(LegMode.FERRY, "목포항", "제주항", null, null, 150));
        assertThat(hit.verdict()).isEqualTo(ScheduleVerifier.Verdict.CONFIRMED);
        assertThat(hit.fare()).isNull();
        assertThat(ship.verify(leg(LegMode.FERRY, "목포항", "완도항", null, null, 150)))
                .isEqualTo(ScheduleVerifier.Verdict.UNKNOWN);
        assertThat(ship.verify(leg(LegMode.FERRY, "목포항", "제주항", null, null, 152)))
                .isEqualTo(ScheduleVerifier.Verdict.UNKNOWN);
    }

    @Test
    void 선박_항구_목록이_일부이거나_항구명이_중복되면_운항을_확정하지_않는다() throws Exception {
        String names = """
                {"nodeId":"SEA96060","nodeNm":"목포항"},
                {"nodeId":"SEA96061","nodeNm":"목포항"},
                {"nodeId":"SEA96062","nodeNm":"제주항"}
                """;
        for (int count : new int[]{3,4}) {
            ports(names, count);
            assertThat(at("2026-11-26T15:00:00Z", true).verify(leg(LegMode.FERRY, "목포항", "제주항", null, null, 150)))
                    .isEqualTo(ScheduleVerifier.Verdict.UNKNOWN);
        }
        verify(http, never()).get(argThat((URI u) -> u != null && u.getPath().endsWith("GetShipOpratInfoList")),
                anyMap(), any());
    }

    @Test
    void 괄호_없는_KTDB_시외버스_노선도_노선_종류로_가려_대조한다() {
        suburbs("{\"depPlandTime\":20261127092800,\"arrPlandTime\":20261127115800,\"charge\":30800}");
        RouteLeg coach = leg(LegMode.BUS, "동서울[서울]", "정선[정선]", "동서울-정선", "KTDB", 150)
                .withBoarding(new RouteLeg.Boarding(null, null, null, null, 200, null, null, null, null, null, null, null));
        RouteLeg cityBus = leg(LegMode.BUS, "동서울[서울]", "정선[정선]", "동서울-정선", "KTDB", 150)
                .withBoarding(new RouteLeg.Boarding(null, null, null, null, 3, null, null, null, null, null, null, null));

        TagoScheduleVerifier v = at("2026-11-26T15:00:00Z");

        assertThat(v.check(coach).verdict()).isEqualTo(ScheduleVerifier.Verdict.CONFIRMED);
        assertThat(v.check(cityBus).verdict()).as("시내버스 종류는 다루지 않는다").isEqualTo(ScheduleVerifier.Verdict.UNKNOWN);
    }
}
