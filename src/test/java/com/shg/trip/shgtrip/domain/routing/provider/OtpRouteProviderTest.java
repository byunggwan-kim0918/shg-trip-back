package com.shg.trip.shgtrip.domain.routing.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.routing.GeoPoint;
import com.shg.trip.shgtrip.domain.routing.LegMode;
import com.shg.trip.shgtrip.domain.routing.RouteBasis;
import com.shg.trip.shgtrip.domain.routing.RouteItinerary;
import com.shg.trip.shgtrip.domain.routing.RouteLeg;
import com.shg.trip.shgtrip.domain.routing.RouteQuery;
import com.shg.trip.shgtrip.domain.routing.RouteResult;
import com.shg.trip.shgtrip.domain.routing.RouteStatus;
import com.shg.trip.shgtrip.domain.routing.RoutingHttp;
import com.shg.trip.shgtrip.domain.routing.RoutingTestSettings;
import com.shg.trip.shgtrip.domain.routing.TravelMode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Set;

import static com.shg.trip.shgtrip.domain.routing.RoutingTestSettings.query;
import static com.shg.trip.shgtrip.domain.routing.RoutingTestSettings.settings;
import static com.shg.trip.shgtrip.domain.routing.RoutingTestSettings.stopToStop;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OtpRouteProviderTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final RoutingHttp http = mock(RoutingHttp.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-25T00:00:00Z"), ZoneOffset.UTC);

    private OtpRouteProvider provider(int snapMeters) {
        return new OtpRouteProvider("otp-hokkaido",
                settings("otp", Set.of(TravelMode.TRANSIT), 1, null, snapMeters, "Asia/Tokyo"), http, mapper, clock);
    }

    @Test
    void 같은_그래프의_첫_조회가_겹쳐도_운행기간은_한번만_묻는다() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var otp = provider(0);
        when(http.postJson(any(), any(), anyMap(), any())).thenAnswer(call -> {
            String body = call.getArgument(1);
            if (!body.contains("serviceTimeRange")) return new RoutingHttp.Response(200, noItinerary("NO_TRANSIT_CONNECTION", ""));
            entered.countDown();
            release.await(3, java.util.concurrent.TimeUnit.SECONDS);
            return new RoutingHttp.Response(200, """
                    {"data":{"serviceTimeRange":{"start":1,"end":2000000000}}}
                    """);
        });
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> otp.route(query(TravelMode.TRANSIT)));
            assertThat(entered.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var waiting = new java.util.concurrent.CountDownLatch(1);
            var second = pool.submit(() -> {
                var q = query(TravelMode.TRANSIT);
                waiting.countDown();
                return otp.route(new RouteQuery(q.origin(), q.destination(), q.departAt().plusMinutes(3), q.mode()));
            });
            assertThat(waiting.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            release.countDown();
            assertThat(first.get().status()).isEqualTo(RouteStatus.NO_CONNECTION);
            assertThat(second.get().status()).isEqualTo(RouteStatus.NO_CONNECTION);
        }
        verify(http).postJson(any(), argThat(body -> body.contains("serviceTimeRange")), anyMap(), any());
        verify(http, org.mockito.Mockito.times(2)).postJson(any(), argThat(b -> b.contains("planConnection")), anyMap(), any());
    }

    @Test
    void 계산_만료와_깨진_본문은_운행편_없음으로_캐시하지_않는다() throws IOException {
        var otp = provider(0);
        for (String json : java.util.List.of("""
                {"errors":[{"message":"Exception while fetching data (/planConnection) : TIMEOUT!"}]}
                """, noItinerary("TIMEOUT", ""), """
                {"data":{"planConnection":null}}
                """)) {
            assertThat(otp.parse(mapper.readTree(json), query(TravelMode.TRANSIT)).status())
                    .isEqualTo(RouteStatus.UNAVAILABLE);
        }
    }

    @Test
    void 운행범위_준비_응답을_같은_권역에서_공유한다() {
        when(http.postJson(any(), any(), anyMap(), any())).thenReturn(
                new RoutingHttp.Response(200, "{\"data\":{\"serviceTimeRange\":{\"start\":100,\"end\":200}}}"));
        var otp = provider(0);

        assertThat(otp.graphReady()).isTrue();
        assertThat(otp.graphReady()).isTrue();
        verify(http).postJson(any(), argThat(body -> body.contains("serviceTimeRange")), anyMap(), any());
    }

    @Test
    void 주문형_주소가_없으면_고정_URL로_보내지_않는다() {
        var otp = provider(0);
        otp.useManagedHost(java.util.Optional::empty);

        assertThat(otp.graphReady()).isFalse();
        org.mockito.Mockito.verifyNoInteractions(http);
    }

    @Test
    void 확인된_주문형_주소로만_운행_범위를_확인한다() {
        var otp = provider(0);
        otp.useManagedHost(() -> java.util.Optional.of("10.200.1.8"));
        when(http.postJson(any(), any(), anyMap(), any())).thenReturn(
                new RoutingHttp.Response(200, "{\"data\":{\"serviceTimeRange\":{\"start\":100,\"end\":200}}}"));

        assertThat(otp.graphReady()).isTrue();
        verify(http).postJson(argThat(uri -> "10.200.1.8".equals(uri.getHost())), any(), anyMap(), any());
    }

    @Test
    void 교통_연결_판정과_별개로_준비_확인에_실패할_수_있다() {
        when(http.postJson(any(), any(), anyMap(), any())).thenReturn(new RoutingHttp.Response(503, ""));
        assertThat(provider(0).graphReady()).isFalse();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "expired, otp deadline before admission",
            "queue-full, otp queue full",
            "queue-deadline, otp deadline in queue",
            "cancelled, otp interrupted in queue",
            "unexpected-header, http 503"
    })
    void 자체_OTP의_503_사유는_이동_불가능으로_바뀌지_않는다(String header, String reason) {
        when(http.postJson(any(), argThat(body -> body != null && body.contains("serviceTimeRange")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, """
                        {"data":{"serviceTimeRange":{"start":1,"end":2000000000}}}
                        """));
        when(http.postJson(any(), argThat(body -> body != null && body.contains("planConnection")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(503, "", header));
        var result = provider(0).route(query(TravelMode.TRANSIT));
        assertThat(result.status()).isEqualTo(RouteStatus.UNAVAILABLE);
        assertThat(result.reason()).isEqualTo(reason);
        assertThat(result.itineraries()).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void 정류장_보조_탐색의_거절과_계산_시간초과는_미운행이_아니다(boolean overloaded) {
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection") && b.contains("coordinate")),
                anyMap(), any())).thenReturn(new RoutingHttp.Response(200, noItinerary("NO_TRANSIT_CONNECTION", "")));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopsByBbox")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, """
                    {"data":{"stopsByBbox":[
                      {"gtfsId":"1:A","name":"a","lat":43.0687,"lon":141.3508,"vehicleMode":"AIRPLANE"},
                      {"gtfsId":"1:B","name":"b","lat":43.199,"lon":141.002,"vehicleMode":"AIRPLANE"}
                    ]}}
                    """));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopLocationId")), anyMap(), any()))
                .thenReturn(overloaded ? new RoutingHttp.Response(503, "", "queue-full")
                        : new RoutingHttp.Response(200, noItinerary("TIMEOUT", "")));

        var result = provider(2000).route(query(TravelMode.TRANSIT));

        assertThat(result.status()).isEqualTo(RouteStatus.UNAVAILABLE);
        assertThat(result.reason()).isEqualTo(overloaded ? "otp queue full" : "otp timeout");
    }

    @Test
    void 시간표_경로를_공통_모델로_바꾼다() throws IOException {
        RouteResult r = provider(0).parse(mapper.readTree(fixture("otp-sapporo-otaru.json")), query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.FOUND);
        RouteItinerary it = r.itineraries().getFirst();
        assertThat(it.legs()).extracting(l -> l.mode()).containsExactly(LegMode.WALK, LegMode.RAIL, LegMode.WALK);
        assertThat(it.legs().get(1).line()).isEqualTo("エアポート27号");
        assertThat(it.source().basis()).isEqualTo(RouteBasis.GTFS_SCHEDULE);
        assertThat(it.source().officialData()).isFalse();
        assertThat(it.departure().getOffset()).isEqualTo(ZoneOffset.ofHours(9));
        assertThat(it.transfers()).isZero();
    }

    @Test
    void 복합_경로의_도보와_철도_형상을_일정_저장_형식으로_변환한다() throws IOException {
        var root = mapper.readTree(fixture("otp-sapporo-otaru.json"));
        var raw = root.path("data").path("planConnection").path("edges").get(0).path("node").path("legs");
        for (var leg : raw) ((com.fasterxml.jackson.databind.node.ObjectNode) leg)
                .putObject("legGeometry").put("points", "??SS").put("length", 2);
        var result = provider(0).parse(root, query(TravelMode.TRANSIT));
        var legs = result.earliestArrival().orElseThrow().legs();
        assertThat(legs).extracting(RouteLeg::mode).containsExactly(LegMode.WALK, LegMode.RAIL, LegMode.WALK);
        assertThat(legs).allSatisfy(leg -> {
            assertThat(ValhallaRouteProvider.decode(leg.polyline6()))
                    .containsExactly(new GeoPoint(0, 0), new GeoPoint(.0001, .0001));
            assertThat(leg.withFare(null).polyline6()).isEqualTo(leg.polyline6());
        });
        assertThat(OtpRouteProvider.polyline6(mapper.createObjectNode().put("points", "??S").put("length", 2))).isNull();
        assertThat(OtpRouteProvider.polyline6(mapper.createObjectNode().put("points", "??SS").put("length", 99))).isNull();
    }

    @Test
    void 끝점에_정류장이_없으면_데이터_밖이다() throws IOException {
        RouteResult r = provider(0).parse(mapper.readTree(noItinerary("NO_STOPS_IN_RANGE", "TO")),
                query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.NOT_COVERED);
        assertThat(r.reason()).isEqualTo("NO_STOPS_IN_RANGE@TO");
    }

    @Test
    void 이어지는_운행이_없으면_연결_없음이다() throws IOException {
        RouteResult r = provider(0).parse(mapper.readTree(noItinerary("NO_TRANSIT_CONNECTION", "DATE_TIME")),
                query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.NO_CONNECTION);
    }

    @Test
    void GraphQL_오류는_조회_불가다() throws IOException {
        RouteResult r = provider(0).parse(mapper.readTree("{\"errors\":[{\"message\":\"bad\"}]}"),
                query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.UNAVAILABLE);
    }

    @Test
    void 대중교통_요청에서_대중교통보다_늦게_닿는_도보_경로는_뺀다() throws IOException {
        String walkThenRail = """
                {"data":{"planConnection":{"routingErrors":[],"edges":[
                 {"node":{"start":"2026-11-26T09:00:00+09:00","end":"2026-11-26T15:00:00+09:00","duration":21600,
                  "numberOfTransfers":0,"legs":[{"mode":"WALK","duration":21600,"distance":25000,"realTime":false,
                  "transitLeg":false,"start":{"scheduledTime":"2026-11-26T09:00:00+09:00"},
                  "end":{"scheduledTime":"2026-11-26T15:00:00+09:00"},"from":{"name":"a","lat":43.0,"lon":141.0},
                  "to":{"name":"b","lat":43.1,"lon":141.1},"route":null}]}}]}}}""";
        String rail = new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8);
        String merged = rail.replace("\"edges\": [", "\"edges\": [" + edgeOf(walkThenRail) + ",");

        RouteResult r = provider(0).parse(mapper.readTree(merged), query(TravelMode.TRANSIT));

        assertThat(r.itineraries()).allMatch(RouteItinerary::usesTransit);
    }

    @Test
    void 대중교통보다_먼저_닿는_도보_경로는_남긴다() throws IOException {
        String shortWalk = """
                {"data":{"planConnection":{"routingErrors":[],"edges":[
                 {"node":{"start":"2026-11-26T09:00:00+09:00","end":"2026-11-26T09:20:00+09:00","duration":1200,
                  "numberOfTransfers":0,"legs":[{"mode":"WALK","duration":1200,"distance":1500,"realTime":false,
                  "transitLeg":false,"start":{"scheduledTime":"2026-11-26T09:00:00+09:00"},
                  "end":{"scheduledTime":"2026-11-26T09:20:00+09:00"},"from":{"name":"a","lat":43.0,"lon":141.0},
                  "to":{"name":"b","lat":43.1,"lon":141.1},"route":null}]}}]}}}""";
        String rail = new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8);
        String merged = rail.replace("\"edges\": [", "\"edges\": [" + edgeOf(shortWalk) + ",");

        RouteResult r = provider(0).parse(mapper.readTree(merged), query(TravelMode.TRANSIT));

        assertThat(r.itineraries()).anyMatch(it -> !it.usesTransit());
    }

    @Test
    void 길과_끊긴_끝점은_가까운_정류장으로_옮겨_다시_묻고_옮긴_내역을_남긴다() throws IOException {
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection") && b.contains("141.002")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, noItinerary("NO_STOPS_IN_RANGE", "TO")));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopsByBbox")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200,
                        "{\"data\":{\"stopsByBbox\":[{\"name\":\"小樽\",\"lat\":43.1975759,\"lon\":140.9933746}]}}"));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection") && b.contains("140.9933746")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8)));

        RouteResult r = provider(2000).route(query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.FOUND);
        assertThat(r.reason()).startsWith("destination snapped to 小樽");
        assertThat(r.itineraries()).allMatch(it -> it.endpointGapMeters() > 0);
    }

    @Test
    void 끝점을_옮긴_뒤_걷기만_나오면_목적지에_닿은_것이_아니라_데이터_밖이다() throws IOException {
        String walkOnly = """
                {"data":{"planConnection":{"routingErrors":[],"edges":[
                 {"node":{"start":"2026-11-26T09:00:00+09:00","end":"2026-11-26T09:03:00+09:00","duration":180,
                  "numberOfTransfers":0,"legs":[{"mode":"WALK","duration":180,"distance":200,"realTime":false,
                  "transitLeg":false,"start":{"scheduledTime":"2026-11-26T09:00:00+09:00"},
                  "end":{"scheduledTime":"2026-11-26T09:03:00+09:00"},"from":{"name":"a","lat":43.0,"lon":141.0},
                  "to":{"name":"b","lat":43.1,"lon":141.1},"route":null}]}}]}}}""";
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection") && b.contains("141.002")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, noItinerary("NO_STOPS_IN_RANGE", "TO")));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopsByBbox")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200,
                        "{\"data\":{\"stopsByBbox\":[{\"gtfsId\":\"1:X\",\"name\":\"対岸\",\"lat\":43.1975759,\"lon\":140.9933746,\"vehicleMode\":\"BUS\"}]}}"));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection") && b.contains("\"1:X\"")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, walkOnly));

        RouteResult r = provider(2000).route(query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.NOT_COVERED);
        assertThat(r.reason()).contains("walking only");
    }

    @Test
    void 대중교통_요청에_먼_도보만_나오면_수단별_정류장끼리_다시_묻는다() throws IOException {
        String longWalk = """
                {"data":{"planConnection":{"routingErrors":[],"edges":[
                 {"node":{"start":"2026-11-26T09:00:00+09:00","end":"2026-11-26T11:30:00+09:00","duration":9000,
                  "numberOfTransfers":0,"legs":[{"mode":"WALK","duration":9000,"distance":11000,"realTime":false,
                  "transitLeg":false,"start":{"scheduledTime":"2026-11-26T09:00:00+09:00"},
                  "end":{"scheduledTime":"2026-11-26T11:30:00+09:00"},"from":{"name":"a","lat":43.0,"lon":141.0},
                  "to":{"name":"b","lat":43.1,"lon":141.1},"route":null}]}}]}}}""";
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection") && b.contains("coordinate")),
                anyMap(), any())).thenReturn(new RoutingHttp.Response(200, longWalk));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopsByBbox")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, "{\"data\":{\"stopsByBbox\":[{\"gtfsId\":\"15:A\","
                        + "\"name\":\"那覇空港\",\"lat\":43.0687,\"lon\":141.3508,\"vehicleMode\":\"RAIL\"},"
                        + "{\"gtfsId\":\"15:B\",\"name\":\"首里\",\"lat\":43.199,\"lon\":141.002,\"vehicleMode\":\"RAIL\"}]}}"));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopLocationId")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8)));

        RouteResult r = provider(2000).route(query(TravelMode.TRANSIT));

        assertThat(r.itineraries()).allMatch(RouteItinerary::usesTransit);
        assertThat(r.reason()).contains("(RAIL)");
    }

    private void busThenLongWalk(String end) {
        String json = """
                {"data":{"planConnection":{"routingErrors":[],"edges":[
                 {"node":{"start":"2026-11-26T09:00:00+09:00","end":"%s","duration":3600,
                  "numberOfTransfers":0,"legs":[
                  {"mode":"BUS","duration":600,"distance":5000,"realTime":false,"transitLeg":true,
                   "start":{"scheduledTime":"2026-11-26T09:00:00+09:00"},"end":{"scheduledTime":"2026-11-26T09:10:00+09:00"},
                   "from":{"name":"a","lat":43.0,"lon":141.0},"to":{"name":"b","lat":43.1,"lon":141.1},
                   "route":{"gtfsId":"1:R","shortName":"1","agency":{"name":"bus"}}},
                  {"mode":"WALK","duration":2400,"distance":3000,"realTime":false,"transitLeg":false,
                   "start":{"scheduledTime":"2026-11-26T09:10:00+09:00"},"end":{"scheduledTime":"%s"},
                   "from":{"name":"b","lat":43.1,"lon":141.1},"to":{"name":"c","lat":43.2,"lon":141.0},"route":null}]}}]}}}"""
                .formatted(end, end);
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection") && b.contains("coordinate")),
                anyMap(), any())).thenReturn(new RoutingHttp.Response(200, json));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopsByBbox")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, "{\"data\":{\"stopsByBbox\":[{\"gtfsId\":\"1:A\","
                        + "\"name\":\"札幌\",\"lat\":43.0687,\"lon\":141.3508,\"vehicleMode\":\"RAIL\"},"
                        + "{\"gtfsId\":\"1:B\",\"name\":\"空港\",\"lat\":43.199,\"lon\":141.002,\"vehicleMode\":\"RAIL\"}]}}"));
        try {
            when(http.postJson(any(), argThat(b -> b != null && b.contains("stopLocationId")), anyMap(), any()))
                    .thenReturn(new RoutingHttp.Response(200, new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void 가까운_출발편이_없으면_원래_탐색에서_다음_편을_찾는다() throws IOException {
        RouteQuery base = query(TravelMode.TRANSIT);
        RouteQuery local = new RouteQuery(base.origin(), new GeoPoint(base.origin().lat() + 0.02, base.origin().lng()),
                base.departAt(), base.mode());
        var windows = new java.util.ArrayList<String>();
        var timetable = new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8);
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection")), anyMap(), any()))
                .thenAnswer(call -> {
                    String body = call.getArgument(1);
                    String window = mapper.readTree(body).at("/variables/window").asText();
                    windows.add(window);
                    return new RoutingHttp.Response(200, window.isEmpty() ? timetable
                            : noItinerary("NO_TRANSIT_CONNECTION_IN_SEARCH_WINDOW", "DATE_TIME"));
                });

        var config = org.mockito.Mockito.spy(settings("otp", Set.of(TravelMode.TRANSIT), 1, null, 0, "UTC"));
        when(config.initialDepartureWindow()).thenReturn(java.time.Duration.ofMinutes(20));
        var otp = new OtpRouteProvider("window-test", config, http, mapper, clock);
        RouteResult result = RoutingHttp.within(Instant.now().plusMillis(500), () -> otp.route(local));

        assertThat(windows).containsExactly("PT20M", "");
        assertThat(result.status()).isEqualTo(RouteStatus.FOUND);
        windows.clear();
        RoutingHttp.within(Instant.now().plusMillis(500), () -> provider(0).route(local));
        assertThat(windows).containsExactly("");
    }

    @Test
    void 추가_정류장_검색만_실패하면_이미_찾은_탑승_경로를_보존한다() {
        busThenLongWalk("2026-11-26T09:50:00+09:00");
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopsByBbox")), anyMap(), any()))
                .thenThrow(new RoutingHttp.CallFailed("timeout"));

        RouteResult r = provider(2000).route(query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.FOUND);
        assertThat(r.itineraries().getFirst().legs()).extracting(l -> l.mode()).containsExactly(LegMode.BUS, LegMode.WALK);
    }

    @Test
    void 끝_도보가_길어_늦게_닿으면_정류장끼리_다시_물어_이른_쪽을_고른다() {
        busThenLongWalk("2026-11-26T13:00:00+09:00");

        RouteResult r = provider(2000).route(query(TravelMode.TRANSIT));

        assertThat(r.reason()).contains("(RAIL)");
        assertThat(r.itineraries().getFirst().legs()).anyMatch(l -> l.mode() == LegMode.RAIL);
    }

    @Test
    void 끝_도보가_길어도_정류장_경로보다_먼저_닿으면_그대로_쓴다() {
        busThenLongWalk("2026-11-26T09:50:00+09:00");

        RouteResult r = provider(2000).route(query(TravelMode.TRANSIT));

        assertThat(r.itineraries().getFirst().legs()).extracting(l -> l.mode()).containsExactly(LegMode.BUS, LegMode.WALK);
    }

    @Test
    void 출발지가_길과_끊기면_출발지를_옮긴다() throws IOException {
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection") && b.contains("141.3508")),
                anyMap(), any())).thenReturn(new RoutingHttp.Response(200, noItinerary("LOCATION_NOT_FOUND", "FROM")));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopsByBbox")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200,
                        "{\"data\":{\"stopsByBbox\":[{\"name\":\"札幌\",\"lat\":43.0686365,\"lon\":141.3509218}]}}"));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection") && b.contains("141.3509218")),
                anyMap(), any())).thenReturn(new RoutingHttp.Response(200,
                new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8)));

        RouteResult r = provider(2000).route(query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.FOUND);
        assertThat(r.reason()).startsWith("origin snapped to 札幌");
        assertThat(r.itineraries()).allMatch(it -> it.endpointGapMeters() > 0);
    }

    @Test
    void 오류가_여럿이면_데이터_공백을_먼저_본다() throws IOException {
        String json = "{\"data\":{\"planConnection\":{\"routingErrors\":["
                + "{\"code\":\"NO_TRANSIT_CONNECTION\",\"inputField\":\"DATE_TIME\"},"
                + "{\"code\":\"LOCATION_NOT_FOUND\",\"inputField\":\"TO\"}],\"edges\":[]}}}";

        RouteResult r = provider(0).parse(mapper.readTree(json), query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.NOT_COVERED);
        assertThat(r.reason()).isEqualTo("LOCATION_NOT_FOUND@TO");
    }

    @Test
    void 옮기기를_끄면_데이터_밖으로_남긴다() {
        when(http.postJson(any(), any(), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, noItinerary("NO_STOPS_IN_RANGE", "TO")));

        assertThat(provider(0).route(query(TravelMode.TRANSIT)).status()).isEqualTo(RouteStatus.NOT_COVERED);
    }

    @Test
    void 서버_오류와_통신_실패는_조회_불가다() {
        when(http.postJson(any(), any(), anyMap(), any())).thenReturn(new RoutingHttp.Response(503, ""));
        assertThat(provider(0).route(query(TravelMode.TRANSIT)).status()).isEqualTo(RouteStatus.UNAVAILABLE);

        when(http.postJson(any(), any(), anyMap(), any())).thenThrow(new RoutingHttp.CallFailed("timeout"));
        RouteResult r = provider(0).route(query(TravelMode.TRANSIT));
        assertThat(r.status()).isEqualTo(RouteStatus.UNAVAILABLE);
        assertThat(r.reason()).isEqualTo("timeout");
    }

    @Test
    void 요청_수단을_OTP_수단으로_보낸다() {
        assertThat(provider(0).requestBody(query(TravelMode.CAR)).path("variables").path("modes").toString())
                .isEqualTo("{\"directOnly\":true,\"direct\":[\"CAR\"]}");
        assertThat(provider(0).requestBody(query(TravelMode.TRANSIT)).path("variables").path("dt").asText())
                .isEqualTo("2026-11-26T09:00+09:00");
    }

    @Test
    void 도착_마감을_최신_도착_조건으로_전달한다() {
        RouteQuery forward = query(TravelMode.TRANSIT);
        RouteQuery deadline = new RouteQuery(forward.origin(), forward.destination(), forward.departAt(), forward.mode(), true);

        var body = provider(0).requestBody(deadline);

        assertThat(body.path("query").asText()).contains("latestArrival").doesNotContain("earliestDeparture");
        assertThat(body.path("variables").path("dt").asText()).isEqualTo("2026-11-26T09:00+09:00");
    }

    @Test
    void 역_대_역_그래프는_양_끝을_고른_차량_종류의_가까운_역으로_묻고_간격을_남긴다() throws IOException {
        OtpRouteProvider rail = new OtpRouteProvider("jp-rail", stopToStop(5000, Set.of("RAIL")), http, mapper, clock);
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopsByBbox") && b.contains("141.28")),
                anyMap(), any())).thenReturn(new RoutingHttp.Response(200, """
                {"data":{"stopsByBbox":[
                 {"gtfsId":"1:8403","name":"さっぽろ","lat":43.0688,"lon":141.3507,"vehicleMode":"SUBWAY"},
                 {"gtfsId":"1:245","name":"札幌","lat":43.0686,"lon":141.3509,"vehicleMode":"RAIL"}]}}"""));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopsByBbox") && b.contains("140.94")),
                anyMap(), any())).thenReturn(new RoutingHttp.Response(200,
                "{\"data\":{\"stopsByBbox\":[{\"gtfsId\":\"1:236\",\"name\":\"小樽\",\"lat\":43.1976,\"lon\":140.9934,\"vehicleMode\":\"RAIL\"}]}}"));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("\"stopLocationId\":\"1:245\"")
                && b.contains("\"stopLocationId\":\"1:236\"")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8)));

        RouteResult r = rail.route(query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.FOUND);
        assertThat(r.reason()).isEqualTo("stops 札幌 → 小樽");
        assertThat(r.itineraries()).allMatch(it -> it.endpointGapMeters() > 0);
    }

    @Test
    void 역_대_역_그래프에서_가까운_역이_없으면_데이터_밖이다() {
        OtpRouteProvider rail = new OtpRouteProvider("jp-rail", stopToStop(5000, Set.of()), http, mapper, clock);
        when(http.postJson(any(), any(), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, "{\"data\":{\"stopsByBbox\":[]}}"));

        assertThat(rail.route(query(TravelMode.TRANSIT)).status()).isEqualTo(RouteStatus.NOT_COVERED);
    }

    @Test
    void 검증하지_못한_운영기관_구간이_든_경로는_확정_시간표로_보지_않는다() throws IOException {
        OtpRouteProvider kr = new OtpRouteProvider("otp-kr", RoutingTestSettings.withUnverified(
                settings("otp", Set.of(TravelMode.TRANSIT), 1, null, 0, "Asia/Tokyo"), Set.of("JR")), http, mapper, clock);
        String json = new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8);

        RouteResult r = kr.parse(mapper.readTree(json), query(TravelMode.TRANSIT));

        assertThat(r.itineraries().getFirst().legs().get(1).operator()).isEqualTo("JR");
        assertThat(r.itineraries().getFirst().source().basis()).isEqualTo(RouteBasis.UNVERIFIED_SCHEDULE);
    }

    @Test
    void 달력을_믿을_수_없는_피드_구간이_든_경로는_확정_시간표로_보지_않는다() throws IOException {
        OtpRouteProvider sg = new OtpRouteProvider("otp", RoutingTestSettings.withUnverifiedFeeds(
                settings("otp", Set.of(TravelMode.TRANSIT), 1, null, 0, "Asia/Tokyo"), Set.of("jp-rail")), http, mapper, clock);
        String json = new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8)
                .replace("\"shortName\": \"エアポート27号\"", "\"gtfsId\": \"jp-rail:R1\", \"shortName\": \"エアポート27号\"");

        RouteResult r = sg.parse(mapper.readTree(json), query(TravelMode.TRANSIT));

        assertThat(r.itineraries().getFirst().source().basis()).isEqualTo(RouteBasis.UNVERIFIED_SCHEDULE);
    }

    @Test
    void 좌표로_연결이_없으면_가까운_정류장끼리_다시_묻는다() throws IOException {
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection") && b.contains("coordinate")),
                anyMap(), any())).thenReturn(new RoutingHttp.Response(200, noItinerary("NO_TRANSIT_CONNECTION", "")));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopsByBbox")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, "{\"data\":{\"stopsByBbox\":[{\"gtfsId\":\"1:GMP\","
                        + "\"name\":\"김포\",\"lat\":43.0687,\"lon\":141.3508,\"vehicleMode\":\"AIRPLANE\"},"
                        + "{\"gtfsId\":\"1:CJU\",\"name\":\"제주\",\"lat\":43.199,\"lon\":141.002,\"vehicleMode\":\"AIRPLANE\"}]}}"));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopLocationId")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8)));

        RouteResult r = provider(2000).route(query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.FOUND);
        assertThat(r.reason()).startsWith("stops ");
    }

    private void serviceRange(String start, String end) {
        when(http.postJson(any(), argThat(b -> b != null && b.contains("serviceTimeRange")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, "{\"data\":{\"serviceTimeRange\":{\"start\":"
                        + Instant.parse(start).getEpochSecond() + ",\"end\":" + Instant.parse(end).getEpochSecond() + "}}}"));
    }

    @Test
    void 운행_기간_밖_날짜는_기간_안_같은_요일_시간표로_소요_시간만_내고_추정으로_표시한다() throws IOException {
        serviceRange("2026-11-19T00:00:00Z", "2027-02-28T15:00:00Z");
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection") && b.contains("2027-02-26")),
                anyMap(), any())).thenReturn(new RoutingHttp.Response(200,
                new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8)));
        RouteQuery july = new RouteQuery(RoutingTestSettings.SAPPORO, RoutingTestSettings.OTARU,
                java.time.ZonedDateTime.of(2027, 7, 2, 9, 0, 0, 0, java.time.ZoneId.of("Asia/Tokyo")), TravelMode.TRANSIT);

        RouteResult r = provider(0).route(july);

        assertThat(r.status()).isEqualTo(RouteStatus.FOUND);
        RouteItinerary it = r.itineraries().getFirst();
        assertThat(it.source().basis()).isEqualTo(RouteBasis.ESTIMATED);
        assertThat(it.source().validity().requestedDateCovered()).isFalse();
        assertThat(it.source().validity().timetableDate()).isEqualTo(java.time.LocalDate.of(2027, 2, 26));
        assertThat(it.departure().toLocalDate()).isEqualTo(java.time.LocalDate.of(2026, 11, 26).plusDays(
                java.time.temporal.ChronoUnit.DAYS.between(java.time.LocalDate.of(2027, 2, 26), java.time.LocalDate.of(2027, 7, 2))));
        assertThat(it.legs()).noneMatch(l -> l.realtime());
        assertThat(r.reason()).startsWith("projected from 2027-02-26");
        assertThat(com.shg.trip.shgtrip.domain.routing.RouteConfidence.of(r))
                .isEqualTo(com.shg.trip.shgtrip.domain.routing.RouteConfidence.ESTIMATED);
    }

    @Test
    void 운행_기간_안이면_시간표_근거와_기간을_그대로_싣는다() throws IOException {
        serviceRange("2026-11-19T00:00:00Z", "2027-02-28T15:00:00Z");
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8)));

        RouteItinerary it = provider(0).route(query(TravelMode.TRANSIT)).itineraries().getFirst();

        assertThat(it.source().basis()).isEqualTo(RouteBasis.GTFS_SCHEDULE);
        assertThat(it.source().validity().requestedDateCovered()).isTrue();
        assertThat(it.source().validity().until()).isEqualTo(Instant.parse("2027-02-28T15:00:00Z"));
    }

    @Test
    void 근처_피드가_그날_운행_기간_밖이면_그_지역_경로만_미검증으로_낮춘다(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws IOException {
        serviceRange("2026-11-19T00:00:00Z", "2027-02-28T15:00:00Z");
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8)));
        java.nio.file.Files.writeString(dir.resolve("feeds-coverage.json"), """
                {"feeds": [
                  {"feed": "otaru-bus", "modes": ["BUS"], "bbox": [43.15, 140.95, 43.25, 141.05], "periods": [["20261101", "20261125"]]},
                  {"feed": "far-bus", "modes": ["BUS"], "bbox": [35.0, 135.0, 35.1, 135.1], "periods": [["20261101", "20261110"]]}]}""");
        OtpRouteProvider p = new OtpRouteProvider("otp-hokkaido", RoutingTestSettings.withFeedCoverage(
                settings("otp", Set.of(TravelMode.TRANSIT), 1, null, 0, "Asia/Tokyo"), "feeds-coverage.json"),
                http, mapper, clock, dir.toString());

        RouteResult r = p.route(query(TravelMode.TRANSIT));

        assertThat(r.itineraries()).allMatch(it -> it.source().basis() == RouteBasis.UNVERIFIED_SCHEDULE);
        assertThat(r.reason()).contains("otaru-bus [BUS] ended 2026-11-25").doesNotContain("far-bus");
    }

    @Test
    void 근처_피드가_그날_운행하면_시간표_근거를_그대로_둔다(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws IOException {
        serviceRange("2026-11-19T00:00:00Z", "2027-02-28T15:00:00Z");
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8)));
        java.nio.file.Files.writeString(dir.resolve("feeds-coverage.json"), """
                {"feeds": [{"feed": "otaru-bus", "modes": ["BUS"], "bbox": [43.15, 140.95, 43.25, 141.05],
                            "periods": [["20261101", "20261130"], ["20261201", "20261230"]]}]}""");
        OtpRouteProvider p = new OtpRouteProvider("otp-hokkaido", RoutingTestSettings.withFeedCoverage(
                settings("otp", Set.of(TravelMode.TRANSIT), 1, null, 0, "Asia/Tokyo"),
                dir.resolve("feeds-coverage.json").toString()), http, mapper, clock, null);

        assertThat(p.route(query(TravelMode.TRANSIT)).itineraries().getFirst().source().basis())
                .isEqualTo(RouteBasis.GTFS_SCHEDULE);
    }

    @Test
    void 기간이_일주일보다_짧아_같은_요일이_없으면_데이터_밖이다() {
        serviceRange("2026-11-25T00:00:00Z", "2026-11-28T00:00:00Z");
        RouteQuery later = new RouteQuery(RoutingTestSettings.SAPPORO, RoutingTestSettings.OTARU,
                java.time.ZonedDateTime.of(2027, 1, 11, 9, 0, 0, 0, java.time.ZoneId.of("Asia/Tokyo")), TravelMode.TRANSIT);

        assertThat(provider(0).route(later).status()).isEqualTo(RouteStatus.NOT_COVERED);
    }

    @Test
    void 빌린_날에_연결이_없으면_요청_날짜는_이동_불가가_아니라_데이터_밖이다() {
        serviceRange("2026-11-19T00:00:00Z", "2027-02-28T15:00:00Z");
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, noItinerary("NO_TRANSIT_CONNECTION", "")));
        RouteQuery july = new RouteQuery(RoutingTestSettings.SAPPORO, RoutingTestSettings.OTARU,
                java.time.ZonedDateTime.of(2027, 7, 2, 9, 0, 0, 0, java.time.ZoneId.of("Asia/Tokyo")), TravelMode.TRANSIT);

        RouteResult r = provider(0).route(july);

        assertThat(r.status()).isEqualTo(RouteStatus.NOT_COVERED);
        assertThat(r.reason()).contains("borrowed 2027-02-26");
    }

    @Test
    void utc로_온_요청도_현지_자정_이후의_요일로_조회한다() throws IOException {
        serviceRange("2026-11-19T00:00:00Z", "2027-02-28T15:00:00Z");
        String fixture = new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8);
        when(http.postJson(any(), argThat(body -> body != null && body.contains("2027-02-26T00:05+09:00")),
                anyMap(), any())).thenReturn(new RoutingHttp.Response(200, fixture));
        var utc = java.time.ZonedDateTime.parse("2027-07-01T15:05Z");
        var q = new RouteQuery(RoutingTestSettings.SAPPORO, RoutingTestSettings.OTARU, utc, TravelMode.TRANSIT);

        var route = provider(0).route(q);
        assertThat(route.status()).isEqualTo(RouteStatus.FOUND);
        assertThat(route.reason()).contains("requested date 2027-07-02");
        assertThat(route.itineraries().getFirst().source().validity().requestedDateCovered()).isFalse();
    }

    @Test
    void 시계가_되돌아가는_여행일도_구간과_전체의_실제_이동시간이_같다() {
        serviceRange("2026-10-01T00:00:00Z", "2026-10-20T18:00:00Z");
        String plan = """
                {"data":{"planConnection":{"edges":[{"node":{"start":"2026-10-18T02:50:00+02:00",
                "end":"2026-10-18T03:20:00+02:00","duration":1800,"legs":[{"mode":"RAIL","transitLeg":true,
                "duration":1800,"from":{"lat":52.51,"lon":13.4},"to":{"lat":52.52,"lon":13.37},
                "start":{"scheduledTime":"2026-10-18T02:50:00+02:00"},
                "end":{"scheduledTime":"2026-10-18T03:20:00+02:00"}}]}}]}}}
                """;
        when(http.postJson(any(), argThat(body -> body != null && body.contains("planConnection")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, plan));
        var otp = new OtpRouteProvider("local-rail",
                settings("otp", Set.of(TravelMode.TRANSIT), 1, null, 0, "Europe/Berlin"), http, mapper, clock);
        var q = new RouteQuery(new GeoPoint(52.51, 13.4), new GeoPoint(52.52, 13.37),
                java.time.ZonedDateTime.parse("2026-10-25T02:50:00+02:00[Europe/Berlin]"), TravelMode.TRANSIT);

        RouteItinerary result = otp.route(q).itineraries().getFirst();
        assertThat(result.arrival().toString()).isEqualTo("2026-10-25T02:20+01:00");
        var ride = result.legs().getFirst();
        assertThat(java.time.Duration.between(ride.departure(), ride.arrival()).toSeconds()).isEqualTo(ride.durationSeconds());
        assertThat(java.time.Duration.between(result.departure(), result.arrival()).toSeconds()).isEqualTo(result.durationSeconds());
    }

    @Test
    void 빌린_시간표를_옮길_때_일광절약시간을_건너도_현지_시각을_지킨다() {
        serviceRange("2026-08-01T00:00:00Z", "2026-08-30T18:00:00Z");
        String plan = """
                {"data":{"planConnection":{"edges":[{"node":{"start":"2026-08-28T09:00:00+02:00",
                "end":"2026-08-28T09:20:00+02:00","duration":1200,"legs":[{
                "mode":"RAIL","duration":1200,"distance":3500,"realTime":false,"transitLeg":true,
                "start":{"scheduledTime":"2026-08-28T09:00:00+02:00"},
                "end":{"scheduledTime":"2026-08-28T09:20:00+02:00"},
                "from":{"name":"A","lat":52.51,"lon":13.4},"to":{"name":"B","lat":52.52,"lon":13.37},
                "route":{"gtfsId":"1:R","shortName":"R","agency":{"name":"rail"}}}]}}]}}}
                """;
        when(http.postJson(any(), argThat(body -> body != null && body.contains("2026-08-28T09:00+02:00")),
                anyMap(), any())).thenReturn(new RoutingHttp.Response(200, plan));
        var otp = new OtpRouteProvider("local-rail",
                settings("otp", Set.of(TravelMode.TRANSIT), 1, null, 0, "Europe/Berlin"), http, mapper, clock);
        var q = new RouteQuery(new GeoPoint(52.51, 13.4), new GeoPoint(52.52, 13.37),
                java.time.ZonedDateTime.parse("2026-12-04T09:00:00+01:00[Europe/Berlin]"), TravelMode.TRANSIT);

        RouteItinerary result = otp.route(q).itineraries().getFirst();
        assertThat(result.departure().toString()).isEqualTo("2026-12-04T09:00+01:00");
        assertThat(result.source().basis()).isEqualTo(RouteBasis.ESTIMATED);
        assertThat(result.arrival().toString()).isEqualTo("2026-12-04T09:20+01:00");
        assertThat(result.legs()).hasSize(1);
        var leg = result.legs().getFirst();
        assertThat(leg.mode()).isEqualTo(LegMode.RAIL);
        assertThat(leg.departure().toString()).isEqualTo("2026-12-04T09:00+01:00");
        assertThat(leg.arrival().toString()).isEqualTo("2026-12-04T09:20+01:00");
    }

    @Test
    void 빈_구간으로는_빌린_시간표의_근거를_만들지_않는다() {
        serviceRange("2026-08-01T00:00:00Z", "2026-08-30T18:00:00Z");
        String plan = """
                {"data":{"planConnection":{"edges":[{"node":{"start":"2026-08-28T09:00:00+02:00",
                "end":"2026-08-28T09:20:00+02:00","duration":1200,"legs":[]}}]}}}
                """;
        when(http.postJson(any(), argThat(body -> body != null && body.contains("2026-08-28T09:00+02:00")),
                anyMap(), any())).thenReturn(new RoutingHttp.Response(200, plan));
        var otp = new OtpRouteProvider("local-rail",
                settings("otp", Set.of(TravelMode.TRANSIT), 1, null, 0, "Europe/Berlin"), http, mapper, clock);
        var q = new RouteQuery(new GeoPoint(52.51, 13.4), new GeoPoint(52.52, 13.37),
                java.time.ZonedDateTime.parse("2026-12-04T09:00:00+01:00[Europe/Berlin]"), TravelMode.TRANSIT);

        var result = otp.route(q);
        assertThat(result.status()).isEqualTo(RouteStatus.UNAVAILABLE);
        assertThat(result.itineraries()).isEmpty();
        assertThat(result.earliestArrival()).isEmpty();
    }

    @Test
    void 정류장_조회가_실패하면_데이터_밖이_아니라_조회_불가다() {
        OtpRouteProvider rail = new OtpRouteProvider("jp-rail", stopToStop(5000, Set.of()), http, mapper, clock);
        when(http.postJson(any(), any(), anyMap(), any())).thenReturn(new RoutingHttp.Response(500, ""));

        assertThat(rail.route(query(TravelMode.TRANSIT)).status()).isEqualTo(RouteStatus.UNAVAILABLE);
    }

    @Test
    void 출발지를_정류장으로_옮기면_걸어간_뒤_떠나는_편을_묻는다() throws IOException {
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection") && b.contains("141.3508")),
                anyMap(), any())).thenReturn(new RoutingHttp.Response(200, noItinerary("LOCATION_NOT_FOUND", "FROM")));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopsByBbox")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200,
                        "{\"data\":{\"stopsByBbox\":[{\"name\":\"札幌\",\"lat\":43.0606,\"lon\":141.3509}]}}"));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection") && b.contains("141.3509}")),
                anyMap(), any())).thenReturn(new RoutingHttp.Response(200,
                new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8)));

        provider(2000).route(query(TravelMode.TRANSIT));

        var bodies = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(http, org.mockito.Mockito.atLeastOnce()).postJson(any(), bodies.capture(), anyMap(), any());
        String snapped = bodies.getAllValues().stream().filter(b -> b.contains("141.3509}")).findFirst().orElseThrow();
        java.time.OffsetDateTime dt = java.time.OffsetDateTime.parse(mapper.readTree(snapped).path("variables").path("dt").asText());
        assertThat(dt).isAfter(query(TravelMode.TRANSIT).departAt().toOffsetDateTime().plusMinutes(5));
    }

    private static String noItinerary(String code, String field) {
        return "{\"data\":{\"planConnection\":{\"routingErrors\":[{\"code\":\"" + code
                + "\",\"description\":\"x\",\"inputField\":\"" + field + "\"}],\"edges\":[]}}}";
    }

    private static String edgeOf(String planJson) {
        int start = planJson.indexOf("{\"node\"");
        int end = planJson.lastIndexOf("]}}}");
        return planJson.substring(start, end);
    }

    static byte[] fixture(String name) throws IOException {
        try (var in = Objects.requireNonNull(OtpRouteProviderTest.class.getResourceAsStream("/routing/" + name))) {
            return in.readAllBytes();
        }
    }

    @Test
    void GTFS_요금은_탈_것마다_두고_같은_사용_id는_처음_탄_구간에만_금액을_둔다() throws Exception {
        var legs = mapper.readTree("""
                [{"transitLeg": false},
                 {"transitLeg": true, "fareProducts": [
                   {"id": "u1", "product": {"riderCategory": null, "medium": {"id": "ic"},
                     "price": {"amount": 210.0, "currency": {"code": "JPY"}}}},
                   {"id": "u1", "product": {"riderCategory": null, "medium": null,
                     "price": {"amount": 220.0, "currency": {"code": "JPY"}}}},
                   {"id": "u1", "product": {"riderCategory": {"id": "child"}, "medium": null,
                     "price": {"amount": 110.0, "currency": {"code": "JPY"}}}}]},
                 {"transitLeg": true, "fareProducts": [
                   {"id": "u1", "product": {"riderCategory": null, "medium": null,
                     "price": {"amount": 220.0, "currency": {"code": "JPY"}}}}]},
                 {"transitLeg": true, "fareProducts": [
                   {"id": "u2", "product": {"riderCategory": null, "medium": null,
                     "price": {"amount": 300.0, "currency": {"code": "JPY"}}}}]}]""");

        var fares = OtpRouteProvider.fares(legs);
        assertThat(fares).hasSize(4);
        assertThat(fares.get(0)).isNull();
        assertThat(fares.get(1).amount()).isEqualByComparingTo("220");
        assertThat(fares.get(2).amount()).isEqualByComparingTo("0");
        assertThat(fares.get(3).amount()).isEqualByComparingTo("300");
        assertThat(fares.get(1).currency()).isEqualTo("JPY");
        assertThat(fares.get(1).kind()).isEqualTo(com.shg.trip.shgtrip.domain.routing.Fare.Kind.TICKET);
    }

    @Test
    void 요금이_없는_탈_것은_비워_둔다() throws Exception {
        var legs = mapper.readTree("""
                [{"transitLeg": true, "fareProducts": [
                   {"id": "u1", "product": {"riderCategory": null, "medium": null,
                     "price": {"amount": 220.0, "currency": {"code": "JPY"}}}}]},
                 {"transitLeg": true, "fareProducts": []}]""");

        var fares = OtpRouteProvider.fares(legs);
        assertThat(fares.get(0).amount()).isEqualByComparingTo("220");
        assertThat(fares.get(1)).isNull();
    }

    @Test
    void 탑승_상세를_노선_운행_정류장_id와_승강장_운행일로_읽는다() throws Exception {
        var leg = mapper.readTree("""
                {"transitLeg": true, "headsign": null, "serviceDate": "2026-12-09",
                 "from": {"stop": {"gtfsId": "jp-rail:1130101", "platformCode": "14"}},
                 "to": {"stop": {"gtfsId": "jp-rail:1130202", "platformCode": null}},
                 "route": {"gtfsId": "jp-rail:100042051", "type": 101,
                           "agency": {"gtfsId": "jp-rail:JR", "url": "https://www.jr.cyberstation.ne.jp/"}},
                 "trip": {"gtfsId": "jp-rail:t1", "tripHeadsign": "新大阪"}}""");

        var b = OtpRouteProvider.boarding(leg);

        assertThat(b.routeId()).isEqualTo("jp-rail:100042051");
        assertThat(b.tripId()).isEqualTo("jp-rail:t1");
        assertThat(b.routeType()).isEqualTo(101);
        assertThat(b.headsign()).as("구간 행선지가 없으면 운행 행선지").isEqualTo("新大阪");
        assertThat(b.fromStopId()).isEqualTo("jp-rail:1130101");
        assertThat(b.fromPlatform()).isEqualTo("14");
        assertThat(b.toPlatform()).isNull();
        assertThat(b.serviceDate()).isEqualTo("2026-12-09");
        assertThat(b.agencyUrl()).isEqualTo("https://www.jr.cyberstation.ne.jp/");
    }

    @Test
    void 옮긴_끝점은_정류장_id로_묻는다() throws IOException {
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection") && b.contains("141.3508")),
                anyMap(), any())).thenReturn(new RoutingHttp.Response(200, noItinerary("LOCATION_NOT_FOUND", "FROM")));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopsByBbox")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, "{\"data\":{\"stopsByBbox\":[{\"gtfsId\":\"jp:pier\","
                        + "\"name\":\"港\",\"lat\":43.0686,\"lon\":141.3509,\"vehicleMode\":\"FERRY\"}]}}"));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopLocationId")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8)));

        assertThat(provider(2000).route(query(TravelMode.TRANSIT)).status()).isEqualTo(RouteStatus.FOUND);
    }

    @Test
    void 같은_역의_먼_승강장에서_떠나는_편은_걸어서_닿지_못하면_버린다() throws IOException {
        // 가장 가까운 정류장은 1m 밖이지만 응답의 첫 구간은 1.3km 떨어진 승강장에서 9분 뒤 떠난다(걸어서 16분).
        String far = new String(fixture("otp-sapporo-otaru.json"), StandardCharsets.UTF_8)
                .replaceFirst("\"lat\": 43.0687", "\"lat\": 43.0570");
        when(http.postJson(any(), argThat(b -> b != null && b.contains("planConnection") && b.contains("141.3508")),
                anyMap(), any())).thenReturn(new RoutingHttp.Response(200, noItinerary("LOCATION_NOT_FOUND", "FROM")));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("stopsByBbox")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, "{\"data\":{\"stopsByBbox\":[{\"gtfsId\":\"jp:pier\","
                        + "\"name\":\"港\",\"lat\":43.0687,\"lon\":141.35081,\"vehicleMode\":\"FERRY\","
                        + "\"parentStation\":{\"gtfsId\":\"jp:station\"}}]}}"));
        when(http.postJson(any(), argThat(b -> b != null && b.contains("\"jp:station\"")), anyMap(), any()))
                .thenReturn(new RoutingHttp.Response(200, far));

        RouteResult r = provider(2000).route(query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.NOT_COVERED);
        assertThat(r.reason()).contains("no catchable departure");
    }
}
