package com.shg.trip.shgtrip.domain.routing;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.shg.trip.shgtrip.domain.routing.RoutingTestSettings.query;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RouteEngineTest {

    private RouteCache cache;
    private ProviderCallBudget budget;

    @BeforeEach
    void setUp() {
        cache = mock(RouteCache.class);
        budget = mock(ProviderCallBudget.class);
        when(cache.get(any(), any(), any())).thenReturn(Optional.empty());
        when(budget.tryAcquire(anyString(), anyInt(), anyInt(), anyInt(), any())).thenReturn(true);
    }

    private RouteEngine engine(boolean enabled, RouteProvider... providers) {
        RoutingProperties props = new RoutingProperties(enabled, 4, Map.of(), null, null, null, null, null, false, null, null, null);
        return new RouteEngine(new RouteProviderRegistry(List.of(providers)), cache, budget, props);
    }

    @Test
    void 먼저_시작한_편집의_기한이_지나면_남은_생성끼리_다시_공유한다() throws Exception {
        var entered = new CountDownLatch(1);
        var q = query(TravelMode.TRANSIT);
        Fake provider = new Fake("p", 1, found("p")) {
            @Override
            public RouteResult route(RouteQuery query) {
                calls.incrementAndGet();
                entered.countDown();
                Duration left = RoutingHttp.clamp(Duration.ofSeconds(5));
                try {
                    Thread.sleep(left.compareTo(Duration.ofMillis(700)) < 0 ? left.plusMillis(5) : Duration.ofMillis(700));
                    RoutingHttp.clamp(Duration.ofSeconds(5));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return RouteResult.of(RouteStatus.UNAVAILABLE, id, "interrupted");
                } catch (RoutingHttp.CallFailed e) {
                    return RouteResult.of(RouteStatus.UNAVAILABLE, id, e.getMessage());
                }
                return found(id, query);
            }
        };
        RouteEngine e = engine(true, provider);
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> e.route(q,
                    CallAllowance.unlimited().until(Instant.now().plusMillis(450))));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var other = pool.submit(() -> e.route(q));
            var third = pool.submit(() -> e.route(q));
            assertThat(first.get(2, TimeUnit.SECONDS).status()).isEqualTo(RouteStatus.UNAVAILABLE);
            assertThat(other.get(2, TimeUnit.SECONDS).status()).isEqualTo(RouteStatus.FOUND);
            assertThat(third.get(2, TimeUnit.SECONDS).status()).isEqualTo(RouteStatus.FOUND);
            assertThat(provider.calls.get()).isEqualTo(2);
        }
    }

    @Test
    void 일정의_정확한_승강장_쌍은_직통편을_사용하고_운행일이_다르면_다음_공급자를_확인한다(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path folder) throws Exception {
        var q = query(TravelMode.TRANSIT);
        var dep = q.departAt().plusMinutes(5);
        byte[] payload = """
                {"feed":"rail","sha256":"%s","attribution":"fixture","serviceDate":"%s","zone":"Asia/Tokyo",
                "stops":{"from":{"lat":43.0687,"lng":141.3508},"to":{"lat":43.1990,"lng":141.0020}},
                "walkStops":["from","to"],"boardingPlaces":{"from":101,"to":102},
                "services":[{"origin":"from","destination":"to","trip":"trip","route":"line","type":2,
                "start":%d,"end":%d},
                {"origin":"from","destination":"to","trip":"boat","route":"ferry","type":4,"service":"PASSENGER_BOAT",
                "start":%d,"end":%d},
                {"origin":"from","destination":"to","trip":"flight","route":"air","type":1100,"service":"DOMESTIC_FLIGHT",
                "start":%d,"end":%d}]}
                """.formatted("b".repeat(64), dep.toLocalDate(), dep.toEpochSecond(),
                dep.plusMinutes(35).toEpochSecond(), dep.plusHours(2).toEpochSecond(),
                dep.plusHours(3).toEpochSecond(), dep.plusHours(4).toEpochSecond(),
                dep.plusHours(5).toEpochSecond()).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(payload));
        var path = java.nio.file.Files.write(folder.resolve(digest + ".json"), payload);
        var settings = new RoutingProperties.ProviderSettings("direct-gtfs", true, 1, path.toUri().toString(), null,
                Set.of(TravelMode.TRANSIT), List.of(RoutingTestSettings.HOKKAIDO), null, Duration.ofSeconds(1), 0, 0,
                Duration.ofHours(1), Duration.ofSeconds(1), Duration.ofMinutes(1), true, "fixture", "Asia/Tokyo",
                0, false, null, null, 3, 0, true, false, null, null, null);
        var clock = java.time.Clock.fixed(q.departAt().minusHours(1).toInstant(), java.time.ZoneOffset.UTC);
        var direct = new com.shg.trip.shgtrip.domain.routing.provider.DirectTimetableProvider("direct", settings,
                new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules(), clock);
        var unavailable = new Fake("otp", 2, RouteResult.of(RouteStatus.UNAVAILABLE, "otp", "not ready"));
        var ready = new Fake("otp", 2, found("otp", q));
        var props = new RoutingProperties(true, 4, Map.of(), null, null, null, null, null, false, null, null, null);
        var beanFactory = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        var meters = beanFactory.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class);
        var first = new RouteEngine(new RouteProviderRegistry(List.of(direct, ready)), cache, budget, props,
                meters, clock, List.of());
        assertThat(first.route(q).providerId()).isEqualTo("direct");
        assertThat(ready.calls.get()).isZero();

        var fallback = new RouteEngine(new RouteProviderRegistry(List.of(direct, unavailable)), cache, budget, props,
                meters, clock, List.of());
        var result = fallback.route(q);
        assertThat(result.providerId()).isEqualTo("direct");
        assertThat(result.earliestArrival().orElseThrow().legs().getFirst().boarding().serviceDate())
                .isEqualTo(dep.toLocalDate().toString());
        var nearby = new RouteQuery(new GeoPoint(q.origin().lat() + 0.001, q.origin().lng()), q.destination(),
                q.departAt(), q.mode());
        assertThat(fallback.route(nearby).status()).isEqualTo(RouteStatus.UNAVAILABLE);
        var differentDay = new RouteQuery(q.origin(), q.destination(), q.departAt().plusDays(1), q.mode());
        assertThat(fallback.route(differentDay).status()).isEqualTo(RouteStatus.UNAVAILABLE);

        var walker = new Fake("walk", 1, RouteResult.of(RouteStatus.UNAVAILABLE, "walk", "test")) {
            @Override public RoutingProperties.ProviderSettings settings() {
                return RoutingTestSettings.settings("valhalla-cli", Set.of(TravelMode.WALK), 1, null, 0, "Asia/Tokyo");
            }

            @Override public RouteResult route(RouteQuery walk) {
                var start = walk.departAt().toOffsetDateTime();
                var end = start.plusMinutes(2);
                var leg = new RouteLeg(LegMode.WALK, null, null, walk.origin(), walk.destination(),
                        start, end, 120, 120, null, null, false);
                return RouteResult.found(id(), List.of(new RouteItinerary(start, end, 120, 0, List.of(leg), List.of(),
                        new RouteSource(id(), RouteBasis.ROAD_NETWORK, true, null, clock.instant(), null))));
            }
        };
        var withWalk = new RouteEngine(new RouteProviderRegistry(List.of(direct, walker, ready)), cache, budget, props,
                meters, clock, List.of());
        var allowedWalk = new JourneyConstraints(Set.of(), Set.of(), 240, 0, false, false, false, false, false);
        var endNear = new GeoPoint(q.destination().lat() + 0.001, q.destination().lng());
        var withAccess = new RouteQuery(nearby.origin(), endNear, q.departAt(), q.mode(), false, allowedWalk);
        var connected = withWalk.route(withAccess);
        assertThat(connected.earliestArrival().orElseThrow().legs()).extracting(RouteLeg::mode)
                .containsExactly(LegMode.WALK, LegMode.RAIL, LegMode.WALK);
        var planning = new RouteQuery(nearby.origin(), endNear, q.departAt(), q.mode());
        assertThat(withWalk.route(planning).earliestArrival().orElseThrow().legs()).extracting(RouteLeg::mode)
                .containsExactly(LegMode.WALK, LegMode.RAIL, LegMode.WALK);
        assertThat(connected.attempts()).extracting(ProviderAttempt::dataVersion).containsExactly(digest);
        for (LegMode mode : List.of(LegMode.AIR, LegMode.FERRY)) {
            var scheduled = withWalk.boardingRoute(nearby.origin(), endNear, 101L, 102L, q.departAt(), mode,
                    CallAllowance.unlimited());
            var legs = scheduled.earliestArrival().orElseThrow().legs();
            assertThat(legs).extracting(RouteLeg::mode).containsExactly(LegMode.WALK, mode, LegMode.WALK);
            assertThat(legs.get(1).conditions().operationVerified()).isNull();
            assertThat(legs.get(1).conditions().bookable()).isNull();
            assertThat(scheduled.attempts()).extracting(ProviderAttempt::dataVersion).containsExactly(digest);
            assertThat(withWalk.boardingRoute(nearby.origin(), endNear, 101L, 999L, q.departAt(), mode,
                    CallAllowance.unlimited()).status()).isEqualTo(RouteStatus.NOT_COVERED);
            assertThat(withWalk.boardingRoute(nearby.origin(), endNear, 101L, 102L, q.departAt().plusDays(1), mode,
                    CallAllowance.unlimited()).status()).isEqualTo(RouteStatus.NOT_COVERED);
        }
        assertThat(ready.calls.get()).isZero();

        var restrictWalk = new JourneyConstraints(Set.of(), Set.of(), 200, null, false, false, false, false, false);
        var restricted = new RouteQuery(nearby.origin(), endNear, q.departAt(), q.mode(), false, restrictWalk);
        assertThat(withWalk.route(restricted).providerId()).isEqualTo("otp");
        assertThat(ready.calls.get()).isOne();
    }

    @Test
    void 우선순위가_높은_공급자가_찾으면_그_결과를_쓴다() {
        Fake first = new Fake("a", 1, found("a"));
        Fake second = new Fake("b", 2, found("b"));

        RouteResult r = engine(true, second, first).route(query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.FOUND);
        assertThat(r.providerId()).isEqualTo("a");
        assertThat(second.calls.get()).isZero();
        verify(cache).put(any(), any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "Asia/Seoul, 37.5559, 126.9716, 35.1166, 129.0414, 2, RAIL",
            "Asia/Tokyo, 35.6812, 139.7671, 34.7025, 135.4959, 3, BUS"
    })
    void 장거리_편집은_공식_운행일과_검증된_접근점이_있는_철도와_버스만_조회한다(
            String zone, double aLat, double aLng, double bLat, double bLng, int type, LegMode ride,
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path folder) throws Exception {
        var departAt = query(TravelMode.TRANSIT).departAt().withZoneSameInstant(java.time.ZoneId.of(zone));
        var requested = new RouteQuery(new GeoPoint(aLat, aLng), new GeoPoint(bLat, bLng), departAt, TravelMode.TRANSIT);
        var clock = java.time.Clock.fixed(departAt.minusHours(1).toInstant(), java.time.ZoneOffset.UTC);
        assertThat(com.shg.trip.shgtrip.global.util.GeoUtils.haversine(aLat, aLng, bLat, bLng)).isGreaterThan(200);
        var board = departAt.plusMinutes(8);
        var payload = """
                {"feed":"direct-edit","sha256":"%s","attribution":"operator fixture","serviceDate":"%s","zone":"%s",
                "basis":"OFFICIAL_SCHEDULE","capturedAt":"%s","validUntil":"%s",
                "stops":{"from":{"lat":%s,"lng":%s},"to":{"lat":%s,"lng":%s}},
                "walkStops":["from","to"],
                "services":[{"origin":"from","destination":"to","trip":"ride","route":"operator","type":%d,
                "start":%d,"end":%d}]}
                """.formatted("a".repeat(64), departAt.toLocalDate(), zone, clock.instant(),
                board.plusHours(6).toInstant(), aLat - .001, aLng, bLat - .001, bLng, type,
                board.toEpochSecond(), board.plusHours(3).toEpochSecond()).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(payload));
        var path = java.nio.file.Files.write(folder.resolve(digest + ".json"), payload);
        var area = List.of(new RoutingProperties.Area(30, 120, 45, 145));
        var direct = new com.shg.trip.shgtrip.domain.routing.provider.DirectTimetableProvider("direct",
                new RoutingProperties.ProviderSettings("direct-gtfs", true, 1, path.toUri().toString(), null,
                        Set.of(TravelMode.TRANSIT), area, null, Duration.ofSeconds(1), 0, 0,
                        Duration.ofHours(1), Duration.ZERO, Duration.ofMinutes(20), true, "operator", zone,
                        0, false, null, null, 3, 0, true, false, null, null, null),
                new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules(), clock);
        var walk = new Fake("local-walk", 1, null) {
            @Override public RoutingProperties.ProviderSettings settings() {
                return new RoutingProperties.ProviderSettings("valhalla-cli", true, 1, "http://localhost", null,
                        Set.of(TravelMode.WALK), area, null, Duration.ofSeconds(1), 0, 0,
                        Duration.ofHours(1), Duration.ZERO, Duration.ofMinutes(1), false, "road", zone,
                        0, false, null, null, 0, 0, true, false, null, null, null);
            }
            @Override public RouteResult route(RouteQuery q) {
                calls.incrementAndGet();
                var start = q.departAt().toOffsetDateTime();
                var end = start.plusMinutes(1);
                var leg = new RouteLeg(LegMode.WALK, null, null, q.origin(), q.destination(),
                        start, end, 60, 130, null, null, false);
                return RouteResult.found(id(), List.of(new RouteItinerary(start, end, 60, 0, List.of(leg), List.of(),
                        new RouteSource(id(), RouteBasis.ROAD_NETWORK, true, null, clock.instant(), null))));
            }
        };
        var otp = new Fake("otp", 2, found("otp", requested)) {
            @Override public RoutingProperties.ProviderSettings settings() {
                return new RoutingProperties.ProviderSettings("otp", true, 2, "http://localhost", null,
                        Set.of(TravelMode.TRANSIT), area, null, Duration.ofSeconds(1), 0, 0,
                        Duration.ofHours(1), Duration.ZERO, Duration.ofMinutes(1), false, "OTP", zone,
                        0, false, null, null, 0, 0, true, false, null, null, null);
            }
        };
        var paid = new Fake("paid-walk", 0, null) {
            @Override public RoutingProperties.ProviderSettings settings() {
                return RoutingTestSettings.external(walk.settings(), true);
            }
        };
        var meters = new org.springframework.beans.factory.support.DefaultListableBeanFactory()
                .getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class);
        var props = new RoutingProperties(true, 4, Map.of(), null, null, null, null, null, false, null, null, null);
        var engine = new RouteEngine(new RouteProviderRegistry(List.of(direct, otp, paid, walk)), cache, budget, props,
                meters, clock, List.of());

        assertThat(engine.hasOfficialRailOrBusAccess(requested)).isTrue();
        assertThat(walk.calls.get()).isZero();
        var result = engine.officialRailOrBus(requested, CallAllowance.unlimited());
        assertThat(result.attempts()).extracting(ProviderAttempt::dataVersion).containsExactly(digest);
        var itinerary = result.earliestArrival().orElseThrow();
        assertThat(itinerary.source().basis()).isEqualTo(RouteBasis.OFFICIAL_SCHEDULE);
        assertThat(itinerary.legs()).extracting(RouteLeg::mode).containsExactly(LegMode.WALK, ride, LegMode.WALK);
        assertThat(itinerary.legs().get(1).departure().toInstant()).isEqualTo(board.toInstant());

        for (var missed : List.of(
                new RouteQuery(requested.origin(), requested.destination(), departAt.plusDays(1), TravelMode.TRANSIT),
                new RouteQuery(requested.origin(), requested.destination(), board.plusMinutes(1), TravelMode.TRANSIT),
                new RouteQuery(requested.origin(), new GeoPoint(bLat + .05, bLng), departAt, TravelMode.TRANSIT))) {
            assertThat(engine.hasOfficialRailOrBusAccess(missed)).isFalse();
            assertThat(engine.officialRailOrBus(missed, CallAllowance.unlimited()).status()).isEqualTo(RouteStatus.NOT_COVERED);
        }
        assertThat(walk.calls.get()).isEqualTo(2);
        assertThat(otp.calls.get()).isZero();
        assertThat(paid.calls.get()).isZero();
    }

    @Test
    void 앞_공급자가_연결_없음이면_다음_공급자에_묻는다() {
        Fake first = new Fake("a", 1, RouteResult.of(RouteStatus.NO_CONNECTION, "a", "none"));
        Fake second = new Fake("b", 2, found("b"));

        RouteResult r = engine(true, first, second).route(query(TravelMode.TRANSIT));

        assertThat(r.providerId()).isEqualTo("b");
        assertThat(r.attempts()).extracting(ProviderAttempt::status)
                .containsExactly(RouteStatus.NO_CONNECTION, RouteStatus.FOUND);
    }

    @Test
    void 앞_공급자가_답하지_못해_다음_공급자가_찾으면_대체_전환을_남긴다() {
        Fake first = new Fake("a", 1, RouteResult.of(RouteStatus.UNAVAILABLE, "a", "http 401"));
        Fake second = new Fake("b", 2, found("b"));
        RouteEngine e = engine(true, first, second);

        e.route(query(TravelMode.TRANSIT));

        ProviderHealth.Fallback f = e.health("b").lastFallback();
        assertThat(f.from()).isEqualTo("a");
        assertThat(f.reason()).isEqualTo("http 401");
        assertThat(e.health("a").state()).isEqualTo(ProviderHealth.State.AUTH_FAILED);
    }

    @Test
    void 앞_공급자가_데이터_밖이면_대체_전환이_아니다() {
        Fake first = new Fake("a", 1, RouteResult.of(RouteStatus.NOT_COVERED, "a", "outside"));
        Fake second = new Fake("b", 2, found("b"));
        RouteEngine e = engine(true, first, second);

        e.route(query(TravelMode.TRANSIT));

        assertThat(e.health("b").lastFallback()).isNull();
    }

    @Test
    void 하나라도_답을_못_받으면_연결_없음이라고_단정하지_않는다() {
        Fake first = new Fake("a", 1, RouteResult.of(RouteStatus.NO_CONNECTION, "a", "none"));
        Fake second = new Fake("b", 2, RouteResult.of(RouteStatus.UNAVAILABLE, "b", "timeout"));

        RouteResult r = engine(true, first, second).route(query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.UNAVAILABLE);
    }

    @Test
    void 준비되지_않은_환승_공급자가_응답하기_시작하면_같은_요청을_검증한다() {
        var q = query(TravelMode.TRANSIT);
        Fake direct = new Fake("direct", 1,
                RouteResult.of(RouteStatus.NOT_COVERED, "direct", "no matching direct service"));
        var ready = new java.util.concurrent.atomic.AtomicBoolean();
        Fake otp = new Fake("otp-kr", 2, twoLegs(RouteBasis.GTFS_SCHEDULE, "코레일")) {
            @Override
            public RouteResult route(RouteQuery query) {
                return ready.get() ? super.route(query)
                        : RouteResult.of(RouteStatus.UNAVAILABLE, id(), "graph is loading");
            }
        };
        RouteEngine routing = engine(true, direct, otp);

        RouteResult pending = routing.route(q);
        assertThat(pending.status()).isEqualTo(RouteStatus.UNAVAILABLE);
        assertThat(pending.itineraries()).isEmpty();

        ready.set(true);
        RouteResult resolved = routing.route(q);
        assertThat(resolved.status()).isEqualTo(RouteStatus.FOUND);
        assertThat(resolved.itineraries()).singleElement().satisfies(it -> assertThat(it.legs()).hasSize(2));
        assertThat(resolved.attempts().getLast().fromCache()).isFalse();
        assertThat(resolved.attempts()).extracting(ProviderAttempt::status)
                .containsExactly(RouteStatus.NOT_COVERED, RouteStatus.FOUND);
    }

    @Test
    void 공급자_준비는_일시_차단만_해제하고_경로_성공으로_집계하지_않는다() {
        var health = new ProviderHealth(1, Duration.ofMinutes(2), java.time.Clock.systemUTC());
        health.record("otp-kr", RouteStatus.UNAVAILABLE, "http 503");
        health.reopenAfterReadiness("otp-kr");
        assertThat(health.allows("otp-kr")).isTrue();
        assertThat(health.snapshot("otp-kr").successes()).isZero();

        health.record("otp-kr", RouteStatus.UNAVAILABLE, "http 429");
        health.reopenAfterReadiness("otp-kr");
        assertThat(health.allows("otp-kr")).isFalse();
    }

    @Test
    void 모두_찾아보고_없으면_연결_없음이다() {
        Fake first = new Fake("a", 1, RouteResult.of(RouteStatus.NO_CONNECTION, "a", "none"));
        Fake second = new Fake("b", 2, RouteResult.of(RouteStatus.NOT_COVERED, "b", "outside"));

        RouteResult r = engine(true, first, second).route(query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.NO_CONNECTION);
        assertThat(r.providerId()).isEqualTo("a");
    }

    @Test
    void 영역이나_수단을_다루는_공급자가_없으면_데이터_밖이다() {
        Fake carOnly = new Fake("car", 1, found("car"), Set.of(TravelMode.CAR));

        RouteResult r = engine(true, carOnly).route(query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.NOT_COVERED);
        assertThat(carOnly.calls.get()).isZero();
    }

    @Test
    void 호출_한도를_넘으면_공급자를_부르지_않고_조회_불가다() {
        Fake p = new Fake("a", 1, found("a"));
        when(budget.tryAcquire(anyString(), anyInt(), anyInt(), anyInt(), any())).thenReturn(false);

        RouteResult r = engine(true, p).route(query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.UNAVAILABLE);
        assertThat(p.calls.get()).isZero();
    }

    @Test
    void 공급자가_예외를_던져도_조회_불가로_바꾼다() {
        RouteProvider broken = new Fake("a", 1, null) {
            @Override
            public RouteResult route(RouteQuery q) {
                throw new IllegalStateException("boom");
            }
        };

        RouteResult r = engine(true, broken).route(query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.UNAVAILABLE);
    }

    @Test
    void 캐시에_있으면_공급자를_부르지_않는다() {
        Fake p = new Fake("a", 1, found("a"));
        when(cache.get(any(), any(), any())).thenReturn(Optional.of(found("a")));

        RouteResult r = engine(true, p).route(query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.FOUND);
        assertThat(r.attempts().getFirst().fromCache()).isTrue();
        assertThat(r.attempts().getFirst().origin()).isEqualTo(ProviderAttempt.Origin.CACHE);
        assertThat(p.calls.get()).isZero();
        verify(budget, never()).tryAcquire(anyString(), anyInt(), anyInt(), anyInt(), any());
    }

    @Test
    void 조회_전에_좌표를_설정_자릿수로_맞춘다() {
        List<RouteQuery> seen = new ArrayList<>();
        Fake p = new Fake("a", 1, found("a")) {
            @Override
            public RouteResult route(RouteQuery q) {
                seen.add(q);
                return super.route(q);
            }
        };
        RouteQuery q = new RouteQuery(new GeoPoint(43.068712345, 141.350812345), RoutingTestSettings.OTARU,
                query(TravelMode.TRANSIT).departAt(), TravelMode.TRANSIT);

        engine(true, p).route(q);

        assertThat(seen.getFirst().origin()).isEqualTo(new GeoPoint(43.0687, 141.3508));
    }

    @Test
    void 꺼져_있으면_묻지_않는다() {
        Fake p = new Fake("a", 1, found("a"));

        RouteResult r = engine(false, p).route(query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.NOT_COVERED);
        assertThat(p.calls.get()).isZero();
    }

    @Test
    void 일일_한도가_있는데_시간대가_없으면_기동하지_않는다() {
        var s = new RoutingProperties.ProviderSettings("kakao-car", true, 1, "https://example.com", "k",
                Set.of(TravelMode.CAR), List.of(RoutingTestSettings.HOKKAIDO), null, null, 100, 0, null, null, null, false,
                "t", null, null, false, null, null, null, 0, null, false, null, null, null);
        RoutingProperties props = new RoutingProperties(true, 4, Map.of("kakao-car", s), null, null, null, null, null, false, null, null, null);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new RouteProviderRegistry(props, null,
                new com.fasterxml.jackson.databind.ObjectMapper(), java.time.Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("timezone");
    }

    @Test
    void 역_대_역_경로에_지역_접근_도착_구간을_시각_순서대로_붙인다() {
        GeoPoint home = new GeoPoint(43.10, 141.30);
        GeoPoint stationA = new GeoPoint(43.0687, 141.3508);
        GeoPoint stationB = new GeoPoint(43.1977, 140.9937);
        GeoPoint hotel = new GeoPoint(43.20, 141.00);
        var t0 = query(TravelMode.TRANSIT).departAt();
        List<RouteQuery> railCalls = new ArrayList<>();
        RouteProvider rail = new Fake("rail", 30, null) {
            @Override
            public RoutingProperties.ProviderSettings settings() {
                return RoutingTestSettings.stopToStop(5000, Set.of());
            }

            @Override
            public RouteResult route(RouteQuery q) {
                railCalls.add(q);
                var dep = q.departAt().toOffsetDateTime().plusMinutes(5);
                return RouteResult.found("rail", List.of(itinerary("rail", LegMode.RAIL, stationA, stationB, dep, 35)));
            }
        };
        RouteProvider local = new Fake("local", 10, null) {
            @Override
            public RouteResult route(RouteQuery q) {
                var dep = q.departAt().toOffsetDateTime();
                return RouteResult.found("local", List.of(itinerary("local", LegMode.BUS, q.origin(), q.destination(), dep, 20)));
            }
        };

        RouteResult r = engine(true, rail, local).route(new RouteQuery(home, hotel, t0, TravelMode.TRANSIT));

        RouteItinerary it = r.itineraries().getFirst();
        assertThat(it.legs()).extracting(RouteLeg::mode).containsExactly(LegMode.BUS, LegMode.RAIL, LegMode.BUS);
        assertThat(railCalls.getLast().departAt().toOffsetDateTime()).isEqualTo(t0.toOffsetDateTime().plusMinutes(20 + 10));
        assertThat(it.legs().get(1).departure()).isAfterOrEqualTo(it.legs().get(0).arrival().plusMinutes(10));
        assertThat(it.legs().get(2).departure()).isEqualTo(it.legs().get(1).arrival());
        assertThat(it.departure()).isEqualTo(t0.toOffsetDateTime());
        assertThat(it.transfers()).isEqualTo(2);
        assertThat(r.reason()).contains("connected");
        assertThat(it.source().basis()).isEqualTo(RouteBasis.GTFS_SCHEDULE);
    }

    @Test
    void 도보만_있는_접근_구간은_이어_붙인_경로의_시간표_근거를_낮추지_않는다() {
        var dep = query(TravelMode.TRANSIT).departAt().toOffsetDateTime();
        RouteItinerary walk = new RouteItinerary(dep, dep.plusMinutes(5), 300, 0, List.of(new RouteLeg(LegMode.WALK, null,
                null, RoutingTestSettings.SAPPORO, RoutingTestSettings.OTARU, dep, dep.plusMinutes(5), 300, null, null, null,
                false)), List.of(), new RouteSource("local", RouteBasis.ROAD_NETWORK, true, "t", Instant.EPOCH, Instant.EPOCH));
        RouteItinerary train = itinerary("rail", LegMode.RAIL, RoutingTestSettings.SAPPORO, RoutingTestSettings.OTARU,
                dep.plusMinutes(15), 120);

        RouteItinerary joined = RouteEngine.join(walk, train, walk);

        assertThat(joined.source().basis()).isEqualTo(RouteBasis.GTFS_SCHEDULE);
    }

    @Test
    void 접근_구간을_못_구하면_역_대_역_열차를_확정하지_않는다() {
        RouteProvider rail = new Fake("rail", 30, found("rail")) {
            @Override
            public RoutingProperties.ProviderSettings settings() {
                return RoutingTestSettings.stopToStop(5000, Set.of());
            }
        };

        RouteResult r = engine(true, rail).route(new RouteQuery(new GeoPoint(43.10, 141.30),
                new GeoPoint(43.20, 141.00), query(TravelMode.TRANSIT).departAt(), TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.FOUND);
        assertThat(r.itineraries().getFirst().source().basis()).isEqualTo(RouteBasis.ESTIMATED);
        assertThat(RouteConfidence.of(r)).isEqualTo(RouteConfidence.ESTIMATED);
        assertThat(r.reason()).contains("access leg");
    }

    @Test
    void 접근_구간_뒤에_탈_열차가_없으면_앞서_찾은_열차를_내지_않는다() {
        GeoPoint stationA = new GeoPoint(43.0687, 141.3508);
        GeoPoint stationB = new GeoPoint(43.1977, 140.9937);
        AtomicInteger railCalls = new AtomicInteger();
        RouteProvider rail = new Fake("rail", 30, null) {
            @Override
            public RoutingProperties.ProviderSettings settings() {
                return RoutingTestSettings.stopToStop(5000, Set.of());
            }

            @Override
            public RouteResult route(RouteQuery q) {
                if (railCalls.incrementAndGet() > 1) return RouteResult.of(RouteStatus.NO_CONNECTION, "rail", "last train gone");
                var dep = q.departAt().toOffsetDateTime().plusMinutes(5);
                return RouteResult.found("rail", List.of(itinerary("rail", LegMode.RAIL, stationA, stationB, dep, 35)));
            }
        };
        RouteProvider local = new Fake("local", 10, null) {
            @Override
            public RouteResult route(RouteQuery q) {
                var dep = q.departAt().toOffsetDateTime();
                return RouteResult.found("local", List.of(itinerary("local", LegMode.BUS, q.origin(), q.destination(), dep, 20)));
            }
        };

        RouteResult r = engine(true, rail, local).route(new RouteQuery(new GeoPoint(43.10, 141.30),
                new GeoPoint(43.20, 141.00), query(TravelMode.TRANSIT).departAt(), TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.NO_CONNECTION);
        assertThat(r.itineraries()).isEmpty();
        assertThat(r.reason()).contains("no train after access arrival");
    }

    private static RouteItinerary itinerary(String id, LegMode mode, GeoPoint from, GeoPoint to,
                                            java.time.OffsetDateTime dep, int minutes) {
        RouteLeg leg = new RouteLeg(mode, null, null, from, to, dep, dep.plusMinutes(minutes), minutes * 60, null, null,
                null, false);
        return new RouteItinerary(dep, dep.plusMinutes(minutes), minutes * 60, 0, List.of(leg), List.of(),
                new RouteSource(id, RouteBasis.GTFS_SCHEDULE, true, id, Instant.EPOCH, Instant.EPOCH));
    }

    @Test
    void 연속으로_조회_불가면_잠시_묻지_않는다() {
        Fake p = new Fake("a", 1, RouteResult.of(RouteStatus.UNAVAILABLE, "a", "timeout"));
        RouteEngine e = engine(true, p);

        for (int i = 0; i < 5; i++) e.route(query(TravelMode.TRANSIT));
        RouteResult r = e.route(query(TravelMode.TRANSIT));

        assertThat(p.calls.get()).isEqualTo(5);
        assertThat(r.reason()).isEqualTo("circuit open");
    }

    @Test
    void OTP_수용_제한이_반복돼도_다음_정상_응답을_차단하지_않는다() {
        var query = query(TravelMode.TRANSIT);
        var p = mock(com.shg.trip.shgtrip.domain.routing.provider.OtpRouteProvider.class);
        when(p.id()).thenReturn("otp");
        when(p.settings()).thenReturn(RoutingTestSettings.settings(
                "otp", Set.of(TravelMode.TRANSIT), 1, null, 0, "Asia/Tokyo"));
        var calls = new AtomicInteger();
        when(p.route(any())).thenAnswer(c -> {
            int count = calls.incrementAndGet();
            return count <= 5 ? RouteResult.of(RouteStatus.UNAVAILABLE, "otp",
                    count % 2 == 0 ? "otp deadline in queue" : "otp queue full") : found("otp", query);
        });
        RouteEngine e = engine(true, p);

        for (int i = 0; i < 5; i++) assertThat(e.route(query).status()).isEqualTo(RouteStatus.UNAVAILABLE);

        assertThat(e.route(query).status()).isEqualTo(RouteStatus.FOUND);
        assertThat(calls.get()).isEqualTo(6);
    }

    @Test
    void 일정당_외부_호출_예산을_다_쓰면_외부_공급자를_부르지_않는다() {
        Fake ext = new Fake("ext", 1, found("ext")) {
            @Override
            public RoutingProperties.ProviderSettings settings() {
                return RoutingTestSettings.external(super.settings(), true);
            }
        };
        CallAllowance allowance = CallAllowance.of(1);
        RouteEngine e = engine(true, ext);

        assertThat(e.route(query(TravelMode.TRANSIT), allowance).status()).isEqualTo(RouteStatus.FOUND);
        RouteResult second = e.route(new RouteQuery(RoutingTestSettings.OTARU, RoutingTestSettings.SAPPORO,
                query(TravelMode.TRANSIT).departAt(), TravelMode.TRANSIT), allowance);

        assertThat(second.status()).isEqualTo(RouteStatus.UNAVAILABLE);
        assertThat(second.reason()).isEqualTo("trip call allowance exhausted");
        assertThat(second.providerId()).isEqualTo("ext");
        assertThat(second.attempts().getFirst().origin()).isEqualTo(ProviderAttempt.Origin.NOT_SENT);
        assertThat(ext.calls.get()).isEqualTo(1);
    }

    @Test
    void 같은_요청이_동시에_오면_공급자를_한_번만_부른다() throws Exception {
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Fake slow = new Fake("slow", 1, found("slow")) {
            @Override
            public RouteResult route(RouteQuery q) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                return super.route(q);
            }
        };
        RouteEngine e = engine(true, slow);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var a = pool.submit(() -> e.route(query(TravelMode.TRANSIT)));
        try {
            assertThat(entered.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var shortEdit = pool.submit(() -> e.route(query(TravelMode.TRANSIT),
                    CallAllowance.unlimited().until(Instant.now().plusMillis(80))));
            RouteResult expired = shortEdit.get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(expired.status()).isEqualTo(RouteStatus.UNAVAILABLE);
            assertThat(expired.attempts().getFirst().reason()).contains("shared query");
            assertThat(expired.attempts().getFirst().completedCall()).isFalse();
            assertThat(a.isDone()).isFalse();

            var b = pool.submit(() -> e.route(query(TravelMode.TRANSIT)));
            Thread.sleep(100);
            release.countDown();
            assertThat(a.get().status()).isEqualTo(RouteStatus.FOUND);
            assertThat(b.get().status()).isEqualTo(RouteStatus.FOUND);
            assertThat(a.get().attempts().getFirst().origin()).isEqualTo(ProviderAttempt.Origin.CALLED);
            assertThat(b.get().attempts().getFirst().origin()).isEqualTo(ProviderAttempt.Origin.SHARED);
            assertThat(slow.calls.get()).isEqualTo(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void sharedFailureAndCancelledWaiter() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var slow = new Fake("same", 1, RouteResult.of(RouteStatus.UNAVAILABLE, "same", "temporary")) {
            @Override public RouteResult route(RouteQuery q) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return super.route(q);
            }
        };
        var engine = engine(true, slow);
        var q = query(TravelMode.TRANSIT);
        var owner = CompletableFuture.supplyAsync(() -> engine.route(q));
        var cancelled = new CompletableFuture<RouteResult>();
        var joined = new CompletableFuture<RouteResult>();
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            var waiter = Thread.startVirtualThread(() -> cancelled.complete(engine.route(q)));
            awaitSharedWait(waiter);
            waiter.interrupt();
            var stopped = cancelled.get(3, TimeUnit.SECONDS);
            assertThat(stopped.status()).isEqualTo(RouteStatus.UNAVAILABLE);
            assertThat(stopped.attempts().getFirst().origin()).isEqualTo(ProviderAttempt.Origin.NOT_SENT);
            var follower = Thread.startVirtualThread(() -> joined.complete(engine.route(q)));
            awaitSharedWait(follower);
            release.countDown();
            var result = joined.get(3, TimeUnit.SECONDS);
            assertThat(result.providerId()).isEqualTo("same");
            assertThat(result.status()).isEqualTo(RouteStatus.UNAVAILABLE);
            assertThat(result.attempts().getFirst().origin()).isEqualTo(ProviderAttempt.Origin.SHARED);
            assertThat(owner.get(3, TimeUnit.SECONDS).attempts().getFirst().origin())
                    .isEqualTo(ProviderAttempt.Origin.CALLED);
            assertThat(slow.calls.get()).isOne();
        } finally {
            release.countDown();
        }
    }

    private static void awaitSharedWait(Thread thread) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < until) {
            if (thread.getState() == Thread.State.TIMED_WAITING && java.util.Arrays.stream(thread.getStackTrace())
                    .anyMatch(f -> f.getClassName().equals(RouteEngine.class.getName()) && f.getMethodName().equals("call"))) return;
            Thread.sleep(1);
        }
        throw new AssertionError("shared lookup did not start");
    }

    private static RouteEngine engineWith(List<ScheduleVerifier> verifiers, RouteCache cache, ProviderCallBudget budget,
                                          RouteProvider... providers) {
        RoutingProperties props = new RoutingProperties(true, 4, Map.of(), null, null, null, null, null, false, null, null, null);
        return new RouteEngine(new RouteProviderRegistry(List.of(providers)), cache, budget, props,
                new org.springframework.beans.factory.support.StaticListableBeanFactory().getBeanProvider(
                        io.micrometer.core.instrument.MeterRegistry.class), java.time.Clock.systemUTC(), verifiers);
    }

    private static Fake verified(RouteResult result) {
        return new Fake("otp-kr", 1, result) {
            @Override
            public RoutingProperties.ProviderSettings settings() {
                return RoutingTestSettings.withVerifiers(super.settings(), Set.of("KTDB"), List.of("v"));
            }
        };
    }

    private static RouteResult twoLegs(RouteBasis basis, String firstOperator) {
        var dep = query(TravelMode.TRANSIT).departAt().toOffsetDateTime();
        RouteLeg a = new RouteLeg(LegMode.RAIL, "서울", "대전", RoutingTestSettings.SAPPORO, RoutingTestSettings.OTARU, dep,
                dep.plusMinutes(60), 3600, null, "KTX", firstOperator, false);
        RouteLeg b = new RouteLeg(LegMode.BUS, "대전[대전]", "공주[공주]", RoutingTestSettings.OTARU, RoutingTestSettings.SAPPORO,
                dep.plusMinutes(70), dep.plusMinutes(110), 2400, null, "대전[대전]-공주[공주]_01", "KTDB", false, true);
        return RouteResult.found("otp-kr", List.of(new RouteItinerary(dep, dep.plusMinutes(110), 6600, 1, List.of(a, b),
                List.of(), new RouteSource("otp-kr", basis, false, "t", Instant.EPOCH, Instant.EPOCH))));
    }

    private static ScheduleVerifier verifier(java.util.function.Function<RouteLeg, ScheduleVerifier.Verdict> f) {
        return new ScheduleVerifier() {
            public String id() { return "v"; }
            public Verdict verify(RouteLeg leg) { return f.apply(leg); }
        };
    }

    private static ScheduleVerifier fareVerifier(java.util.function.Function<RouteLeg, BigDecimal> fare) {
        return new ScheduleVerifier() {
            public String id() { return "v"; }
            public Verdict verify(RouteLeg leg) { return check(leg).verdict(); }
            public Check check(RouteLeg leg) {
                BigDecimal won = fare.apply(leg);
                return new Check(Verdict.CONFIRMED, won == null ? null : new Fare(won, "KRW", Fare.Kind.TICKET));
            }
        };
    }

    @Test
    void 공식_운임은_그_탈_것에_붙이고_받지_못한_탈_것은_비워_둔다() {
        RouteResult all = engineWith(List.of(fareVerifier(l -> l.mode() == LegMode.RAIL ? BigDecimal.valueOf(23700)
                        : BigDecimal.valueOf(4700))), cache, budget,
                verified(twoLegs(RouteBasis.UNVERIFIED_SCHEDULE, "코레일"))).route(query(TravelMode.TRANSIT));
        RouteResult partial = engineWith(List.of(fareVerifier(l -> l.mode() == LegMode.RAIL ? BigDecimal.valueOf(23700)
                        : null)), cache, budget,
                verified(twoLegs(RouteBasis.UNVERIFIED_SCHEDULE, "코레일"))).route(query(TravelMode.TRANSIT));

        List<RouteLeg> allLegs = all.itineraries().getFirst().legs().stream().filter(l -> l.mode().isTransit()).toList();
        assertThat(allLegs).extracting(l -> l.fare().amount().intValue()).containsExactly(23700, 4700);
        List<RouteLeg> partLegs = partial.itineraries().getFirst().legs().stream().filter(l -> l.mode().isTransit()).toList();
        assertThat(partLegs.get(0).fare().amount()).isEqualByComparingTo("23700");
        assertThat(partLegs.get(1).fare()).isNull();
    }

    @Test
    void 모든_대중교통_구간이_공식_시간표와_맞으면_확정_시각으로_올린다() {
        RouteResult r = engineWith(List.of(verifier(l -> ScheduleVerifier.Verdict.CONFIRMED)), cache, budget,
                verified(twoLegs(RouteBasis.UNVERIFIED_SCHEDULE, "코레일"))).route(query(TravelMode.TRANSIT));

        assertThat(r.itineraries().getFirst().source().basis()).isEqualTo(RouteBasis.OFFICIAL_SCHEDULE);
        assertThat(RouteConfidence.of(r)).isEqualTo(RouteConfidence.OFFICIAL_SCHEDULE);
        assertThat(r.reason()).contains("confirmed 2/2");
    }

    @Test
    void 미검증_운영기관_구간을_확인하지_못하면_추정으로_남긴다() {
        RouteResult r = engineWith(List.of(verifier(l -> "KTDB".equals(l.operator())
                        ? ScheduleVerifier.Verdict.UNKNOWN : ScheduleVerifier.Verdict.CONFIRMED)), cache, budget,
                verified(twoLegs(RouteBasis.UNVERIFIED_SCHEDULE, "코레일"))).route(query(TravelMode.TRANSIT));

        assertThat(r.itineraries().getFirst().source().basis()).isEqualTo(RouteBasis.UNVERIFIED_SCHEDULE);
        assertThat(RouteConfidence.of(r)).isEqualTo(RouteConfidence.ESTIMATED);
    }

    @Test
    void 공식_시간표에_없는_편은_사유에_남기고_올리지_않는다() {
        RouteResult r = engineWith(List.of(verifier(l -> ScheduleVerifier.Verdict.NOT_IN_OFFICIAL)), cache, budget,
                verified(twoLegs(RouteBasis.UNVERIFIED_SCHEDULE, "코레일"))).route(query(TravelMode.TRANSIT));

        assertThat(r.itineraries().getFirst().source().basis()).isEqualTo(RouteBasis.UNVERIFIED_SCHEDULE);
        assertThat(r.reason()).contains("not in official timetable");
    }

    @Test
    void 운행일이_있는_시간표라도_공식_시간표에_없는_편이면_확정하지_않는다() {
        RouteResult r = engineWith(List.of(verifier(l -> ScheduleVerifier.Verdict.NOT_IN_OFFICIAL)), cache, budget,
                verified(found("otp-kr"))).route(query(TravelMode.TRANSIT));

        assertThat(r.itineraries().getFirst().source().basis()).isEqualTo(RouteBasis.UNVERIFIED_SCHEDULE);
        assertThat(RouteConfidence.of(r)).isEqualTo(RouteConfidence.ESTIMATED);
    }

    @Test
    void 미검증_표시_구간이_모두_확인되면_나머지_시간표_근거로_올린다() {
        RouteResult r = engineWith(List.of(verifier(l -> l.unverifiedSchedule()
                        ? ScheduleVerifier.Verdict.CONFIRMED : ScheduleVerifier.Verdict.UNKNOWN)), cache, budget,
                verified(twoLegs(RouteBasis.UNVERIFIED_SCHEDULE, "코레일"))).route(query(TravelMode.TRANSIT));

        assertThat(r.itineraries().getFirst().source().basis()).isEqualTo(RouteBasis.GTFS_SCHEDULE);
    }

    @Test
    void 운영기관_이름이_미검증_목록에_없어도_미검증_표시_구간은_올리지_않는다() {
        RouteResult r = engineWith(List.of(verifier(l -> ScheduleVerifier.Verdict.UNKNOWN)), cache, budget,
                verified(twoLegs(RouteBasis.UNVERIFIED_SCHEDULE, "코레일"))).route(query(TravelMode.TRANSIT));
        RouteResult noLegFlag = engineWith(List.of(verifier(l -> ScheduleVerifier.Verdict.UNKNOWN)), cache, budget,
                verified(RouteResult.found("otp-kr", List.of(withBasis(found("otp-kr"), RouteBasis.UNVERIFIED_SCHEDULE)))))
                .route(query(TravelMode.TRANSIT));

        assertThat(r.itineraries().getFirst().source().basis()).isEqualTo(RouteBasis.UNVERIFIED_SCHEDULE);
        assertThat(noLegFlag.itineraries().getFirst().source().basis()).isEqualTo(RouteBasis.UNVERIFIED_SCHEDULE);
    }

    private static RouteItinerary withBasis(RouteResult r, RouteBasis basis) {
        RouteItinerary it = r.itineraries().getFirst();
        RouteSource s = it.source();
        return new RouteItinerary(it.departure(), it.arrival(), it.durationSeconds(), it.transfers(), it.legs(), it.fares(),
                new RouteSource(s.providerId(), basis, false, s.attribution(), s.observedAt(), s.expiresAt()));
    }

    @Test
    void 빌린_시간표로_낸_추정은_공식_시간표와_맞아도_올리지_않는다() {
        RouteResult r = engineWith(List.of(verifier(l -> ScheduleVerifier.Verdict.CONFIRMED)), cache, budget,
                verified(twoLegs(RouteBasis.ESTIMATED, "코레일"))).route(query(TravelMode.TRANSIT));

        assertThat(r.itineraries().getFirst().source().basis()).isEqualTo(RouteBasis.ESTIMATED);
    }

    @Test
    void 이미_출발한_편은_한_구간이어도_다음_공급자로_넘긴다() {
        var q = query(TravelMode.TRANSIT);
        var late = new RouteQuery(q.origin(), q.destination(), q.departAt().plusSeconds(1), q.mode());
        var result = engine(true, new Fake("past", 1, found("past")), new Fake("next", 2, found("next", late))).route(late);
        assertThat(result.providerId()).isEqualTo("next");
        assertThat(result.attempts().getFirst().status()).isEqualTo(RouteStatus.NOT_COVERED);
    }

    @Test
    void 동시_질의_상한을_둔_공급자에는_그_수만큼만_동시에_묻는다() throws Exception {
        java.util.concurrent.atomic.AtomicInteger running = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger peak = new java.util.concurrent.atomic.AtomicInteger();
        RoutingProperties.ProviderSettings one = RoutingTestSettings.withMaxConcurrent(
                RoutingTestSettings.settings("fake", Set.of(TravelMode.TRANSIT), 1, null, 0, null), 1);
        Fake slow = new Fake("a", 1, found("a")) {
            @Override
            public RoutingProperties.ProviderSettings settings() {
                return one;
            }

            @Override
            public RouteResult route(RouteQuery q) {
                peak.accumulateAndGet(running.incrementAndGet(), Math::max);
                try {
                    Thread.sleep(30);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                running.decrementAndGet();
                calls.incrementAndGet();
                return found(id, q);
            }
        };
        RouteEngine e = engine(true, slow);
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            List<java.util.concurrent.Future<RouteResult>> all = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                RouteQuery q = query(TravelMode.TRANSIT);
                RouteQuery shifted = new RouteQuery(q.origin(), q.destination(), q.departAt().plusHours(i), q.mode());
                all.add(pool.submit(() -> e.route(shifted)));
            }
            for (var f : all) assertThat(f.get().status()).isEqualTo(RouteStatus.FOUND);
        }

        assertThat(peak.get()).isEqualTo(1);
        assertThat(slow.calls.get()).isEqualTo(4);
    }

    @Test
    void 일정의_조회_기한이_지나면_공급자를_부르지_않고_차단기도_열지_않는다() {
        Fake p = new Fake("a", 1, found("a"));
        RouteEngine e = engine(true, p);
        CallAllowance late = CallAllowance.of(12).until(java.time.Instant.now().minusSeconds(1));

        for (int i = 0; i < 6; i++) {
            RouteResult r = e.route(query(TravelMode.TRANSIT), late);
            assertThat(r.status()).isEqualTo(RouteStatus.UNAVAILABLE);
        }

        assertThat(p.calls.get()).isZero();
        assertThat(e.health("a").consecutiveFailures()).isZero();
    }

    @Test
    void 제한시간보다_짧게_줄인_일정_기한에_끊긴_질의만_장애로_세지_않는다() {
        Fake hangs = new Fake("a", 1, RouteResult.of(RouteStatus.UNAVAILABLE, "a", "timeout")) {
            @Override
            public RouteResult route(RouteQuery q) {
                try {
                    Thread.sleep(120);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return super.route(q);
            }
        };
        RouteEngine e = engine(true, hangs);

        e.route(query(TravelMode.TRANSIT), CallAllowance.of(12).until(java.time.Instant.now().plusMillis(50)));
        assertThat(e.health("a").consecutiveFailures()).as("공급자 제한시간 5초보다 짧은 기한").isZero();

        e.route(query(TravelMode.TRANSIT), CallAllowance.of(12).until(java.time.Instant.now().plusSeconds(30)));
        assertThat(e.health("a").consecutiveFailures()).as("기한이 넉넉한데 실패하면 장애다").isEqualTo(1);
    }

    @Test
    void cancelTheLastWaiterFreesTheProviderSlotWithoutOpeningTheCircuit() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var q = query(TravelMode.TRANSIT);
        var one = RoutingTestSettings.withMaxConcurrent(
                RoutingTestSettings.settings("fake", Set.of(TravelMode.TRANSIT), 1, null, 0, null), 1);
        Fake slow = new Fake("slow", 1, found("slow")) {
            @Override
            public RoutingProperties.ProviderSettings settings() {
                return one;
            }

            @Override
            public RouteResult route(RouteQuery query) {
                calls.incrementAndGet();
                if (query.departAt().equals(q.departAt())) {
                    entered.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        stopped.countDown();
                        return RouteResult.of(RouteStatus.UNAVAILABLE, id, "interrupted");
                    }
                }
                return found(id, query);
            }
        };
        Fake fallback = new Fake("fallback", 2, found("fallback"));
        RouteEngine engine = engine(true, slow, fallback);
        Thread owner = Thread.startVirtualThread(() -> engine.route(q));
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            owner.interrupt();
            assertThat(stopped.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(owner.join(Duration.ofSeconds(1))).isTrue();
            var next = new RouteQuery(q.origin(), q.destination(), q.departAt().plusHours(1), q.mode());
            assertThat(engine.route(next, CallAllowance.unlimited().until(Instant.now().plusSeconds(1))).providerId())
                    .isEqualTo("slow");
            assertThat(engine.health("slow").consecutiveFailures()).isZero();
            assertThat(fallback.calls.get()).isZero();
            assertThat(slow.calls.get()).isEqualTo(2);
        } finally {
            release.countDown();
        }
    }

    @Test
    void cancellingTheFirstWaiterKeepsTheSharedLookupForAnotherItinerary() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Fake slow = new Fake("slow", 1, found("slow")) {
            @Override
            public RouteResult route(RouteQuery q) {
                calls.incrementAndGet();
                entered.countDown();
                try {
                    release.await();
                    return found(id, q);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return RouteResult.of(RouteStatus.UNAVAILABLE, id, "interrupted");
                }
            }
        };
        RouteEngine engine = engine(true, slow);
        var q = query(TravelMode.TRANSIT);
        Thread first = Thread.startVirtualThread(() -> engine.route(q));
        var answer = new CompletableFuture<RouteResult>();
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            Thread other = Thread.startVirtualThread(() -> answer.complete(engine.route(q)));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (other.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < until) Thread.sleep(5);
            assertThat(other.getState()).isEqualTo(Thread.State.TIMED_WAITING);
            first.interrupt();
            assertThat(first.join(Duration.ofSeconds(1))).isTrue();
            release.countDown();
            assertThat(answer.get(1, TimeUnit.SECONDS).status()).isEqualTo(RouteStatus.FOUND);
            assertThat(slow.calls.get()).isEqualTo(1);
        } finally {
            release.countDown();
        }
    }

    @Test
    void 묶음마다_만든_기한은_호출_수를_함께_나눠_쓴다() {
        CallAllowance trip = CallAllowance.of(2);
        CallAllowance day1 = trip.until(java.time.Instant.now().plusSeconds(5));
        CallAllowance day2 = trip.until(java.time.Instant.now().plusSeconds(9));

        assertThat(day1.take()).isTrue();
        assertThat(day2.take()).isTrue();
        assertThat(trip.take()).isFalse();
        assertThat(day1.deadline()).isBefore(day2.deadline());
    }

    @Test
    void 조회하는_동안_그래프_판이_바뀌면_경로를_확정하거나_캐시에_넣지_않는다() {
        java.util.concurrent.atomic.AtomicReference<String> version = new java.util.concurrent.atomic.AtomicReference<>("v1");
        Fake p = new Fake("a", 1, found("a")) {
            @Override
            public RouteResult route(RouteQuery q) {
                version.set("v2");
                return super.route(q);
            }

            @Override
            public String dataVersion() {
                return version.get();
            }
        };

        RouteResult r = engine(true, p).route(query(TravelMode.TRANSIT));

        assertThat(r.status()).isEqualTo(RouteStatus.UNAVAILABLE);
        assertThat(r.itineraries()).isEmpty();
        assertThat(r.attempts().getFirst().dataVersion()).isNull();
        verify(cache, never()).put(any(), any(), any(), any());
    }

    @Test
    void 캐시를_읽다가_판이_바뀌면_다음_공급자의_경로를_쓴다() {
        var version = new java.util.concurrent.atomic.AtomicReference<>("v1");
        Fake first = new Fake("a", 1, found("a")) {
            @Override
            public String dataVersion() {
                return version.get();
            }
        };
        Fake second = new Fake("b", 2, found("b"));
        when(cache.get(org.mockito.ArgumentMatchers.eq(first), any(), org.mockito.ArgumentMatchers.eq("v1")))
                .thenAnswer(inv -> {
                    version.set("v2");
                    return Optional.of(found("a"));
                });

        RouteResult result = engine(true, first, second).route(query(TravelMode.TRANSIT));

        assertThat(result.providerId()).isEqualTo("b");
        assertThat(result.attempts()).extracting(ProviderAttempt::status)
                .containsExactly(RouteStatus.UNAVAILABLE, RouteStatus.FOUND);
        assertThat(first.calls.get()).isZero();
    }

    @Test
    void 응답한_그래프_판을_시도_기록에_남긴다() {
        Fake p = new Fake("a", 1, found("a")) {
            @Override
            public String dataVersion() {
                return "2026-11-27T15:25:12";
            }
        };

        RouteResult r = engine(true, p).route(query(TravelMode.TRANSIT));

        assertThat(r.attempts().getFirst().dataVersion()).isEqualTo("2026-11-27T15:25:12");
    }

    @Test
    void 요금을_모르는_탈_것이_섞인_경로는_아는_토막만_더한_요금을_두지_않는다() {
        RouteItinerary bus = withFare(found("a").itineraries().getFirst(), new Fare(BigDecimal.valueOf(230), "JPY",
                Fare.Kind.TICKET));
        RouteItinerary rail = found("rail").itineraries().getFirst();

        assertThat(RouteEngine.join(bus, rail).fares()).isEmpty();
        assertThat(RouteEngine.join(bus, bus).fares()).hasSize(2);
    }

    private static RouteItinerary withFare(RouteItinerary it, Fare fare) {
        return new RouteItinerary(it.departure(), it.arrival(), it.durationSeconds(), it.transfers(), it.legs(),
                List.of(fare), it.source(), it.endpointGapMeters());
    }

    static RouteResult found(String id) {
        return found(id, query(TravelMode.TRANSIT));
    }

    static RouteResult found(String id, RouteQuery q) {
        var dep = q.departAt().toOffsetDateTime();
        RouteLeg leg = new RouteLeg(LegMode.RAIL, "札幌", "小樽", q.origin(), q.destination(), dep, dep.plusMinutes(35),
                2100, null, "エアポート", null, false);
        RouteSource src = new RouteSource(id, RouteBasis.GTFS_SCHEDULE, false, "test", Instant.EPOCH,
                Instant.EPOCH.plus(Duration.ofHours(1)));
        return RouteResult.found(id, List.of(new RouteItinerary(dep, dep.plusMinutes(35), 2100, 0, List.of(leg),
                List.of(), src)));
    }

    static class Fake implements RouteProvider {
        final String id;
        final RoutingProperties.ProviderSettings settings;
        final RouteResult result;
        final AtomicInteger calls = new AtomicInteger();

        Fake(String id, int priority, RouteResult result) {
            this(id, priority, result, Set.of(TravelMode.TRANSIT));
        }

        Fake(String id, int priority, RouteResult result, Set<TravelMode> modes) {
            this.id = id;
            this.settings = RoutingTestSettings.settings("fake", modes, priority, null, 0, null);
            this.result = result;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public RoutingProperties.ProviderSettings settings() {
            return settings;
        }

        @Override
        public RouteResult route(RouteQuery q) {
            calls.incrementAndGet();
            return result;
        }
    }
}
