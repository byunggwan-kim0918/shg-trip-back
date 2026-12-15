package com.shg.trip.shgtrip.domain.routing;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RoutingHttpTest {

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void 중단과_기한_만료_모두_자체_조회만_같은_요청_ID로_취소한다(boolean interrupt) throws Exception {
        var started = new CompletableFuture<String>();
        var cancel = new CompletableFuture<String>();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(pool);
            server.createContext("/otp/gtfs/v1", e -> {
                try (e) {
                    e.getRequestBody().readAllBytes();
                    var id = e.getRequestHeaders().getFirst("X-SHG-Cancel");
                    if (id != null) {
                        cancel.complete(id);
                        e.sendResponseHeaders(204, -1);
                    } else {
                        started.complete(e.getRequestHeaders().getFirst("X-SHG-Call"));
                        cancel.completeOnTimeout("missing", 5, TimeUnit.SECONDS).join();
                    }
                }
            });
            server.start();
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/otp/gtfs/v1");
            var caller = pool.submit(() -> new RoutingHttp().postJson(uri, "{}", Map.of("X-SHG-Call", "one"),
                    interrupt ? Duration.ofSeconds(10) : Duration.ofSeconds(1)));
            assertThat(started.get(3, TimeUnit.SECONDS)).isEqualTo("one");
            if (interrupt) caller.cancel(true);
            else assertThatThrownBy(() -> caller.get(3, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(RoutingHttp.CallFailed.class).hasRootCauseMessage("timeout");
            assertThat(cancel.get(3, TimeUnit.SECONDS)).isEqualTo("one");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void 원격은_https만_로컬만_http를_허용한다() {
        RoutingHttp.requireSafeBaseUrl("a", "https://api.tfl.gov.uk");
        RoutingHttp.requireSafeBaseUrl("a", "http://127.0.0.1:8091");
        assertThatThrownBy(() -> RoutingHttp.requireSafeBaseUrl("a", "http://example.com"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> RoutingHttp.requireSafeBaseUrl("a", "https://u:p@example.com"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> RoutingHttp.requireSafeBaseUrl("a", "https://example.com?k=v"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void closesTheConnectionWhenTheResponseBodyExceedsTheDeadline() throws Exception {
        var disconnected = new CompletableFuture<Boolean>();
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread upstream = Thread.startVirtualThread(() -> {
                try (var socket = server.accept()) {
                    var headers = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(),
                            StandardCharsets.US_ASCII));
                    for (String line; (line = headers.readLine()) != null && !line.isEmpty(); ) {
                        // 요청 헤더 끝까지 읽고 응답 본문을 열어 둔다.
                    }
                    socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\na")
                            .getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                    socket.setSoTimeout(2_500);
                    disconnected.complete(headers.read() == -1);
                } catch (java.net.SocketException e) {
                    disconnected.complete(true);
                } catch (Exception e) {
                    disconnected.completeExceptionally(e);
                }
            });
            assertThatThrownBy(() -> new RoutingHttp().get(
                    URI.create("http://127.0.0.1:" + server.getLocalPort() + "/"), Map.of(), Duration.ofMillis(650)))
                    .isInstanceOf(RoutingHttp.CallFailed.class).hasMessage("timeout");
            assertThat(disconnected.get(3, TimeUnit.SECONDS)).isTrue();
            assertThat(upstream.join(Duration.ofSeconds(1))).isTrue();
        }
    }

    @Test
    void 쿼리_값을_인코딩한다() {
        Map<String, String> q = new LinkedHashMap<>();
        q.put("serviceKey", "a+b/c=");
        q.put("origin", "126.97,37.55");

        assertThat(RoutingHttp.uri("https://h/", "/p", q).toString())
                .isEqualTo("https://h/p?serviceKey=a%2Bb%2Fc%3D&origin=126.97%2C37.55");
    }

    @Test
    void 출발지와_도착지가_한_영역에_모두_들고_수단이_맞아야_다룬다() {
        var s = RoutingTestSettings.settings("otp", java.util.Set.of(TravelMode.TRANSIT), 1, null, 0, null);

        AdminAreas none = AdminAreas.empty();
        assertThat(s.covers(RoutingTestSettings.query(TravelMode.TRANSIT), none)).isTrue();
        assertThat(s.covers(RoutingTestSettings.query(TravelMode.CAR), none)).isFalse();
        assertThat(s.covers(new RouteQuery(RoutingTestSettings.SAPPORO, new GeoPoint(35.68, 139.76),
                RoutingTestSettings.query(TravelMode.TRANSIT).departAt(), TravelMode.TRANSIT), none)).isFalse();
    }
}
