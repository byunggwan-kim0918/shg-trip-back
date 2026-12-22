package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import com.shg.trip.shgtrip.domain.routing.CallAllowance;
import com.shg.trip.shgtrip.domain.routing.Fare;
import com.shg.trip.shgtrip.domain.routing.ProviderAttempt;
import com.shg.trip.shgtrip.domain.routing.GeoPoint;
import com.shg.trip.shgtrip.domain.routing.LegMode;
import com.shg.trip.shgtrip.domain.routing.RouteBasis;
import com.shg.trip.shgtrip.domain.routing.RouteEngine;
import com.shg.trip.shgtrip.domain.routing.RouteItinerary;
import com.shg.trip.shgtrip.domain.routing.RouteLeg;
import com.shg.trip.shgtrip.domain.routing.RouteQuery;
import com.shg.trip.shgtrip.domain.routing.RouteResult;
import com.shg.trip.shgtrip.domain.routing.RouteSource;
import com.shg.trip.shgtrip.domain.routing.RouteStatus;
import com.shg.trip.shgtrip.domain.routing.TravelMode;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TripRoutesTest {

    private static final LocalDate WEDNESDAY = LocalDate.of(2027, 5, 19);
    private static final ZoneOffset SEOUL = ZoneOffset.ofHours(9);
    private static long nextId = 1;

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-28T00:00:00Z"));
    private final Clock clock = new Clock() {
        public ZoneOffset getZone() { return ZoneOffset.UTC; }
        public Clock withZone(java.time.ZoneId zone) { return this; }
        public Instant instant() { return now.get(); }
    };
    private RouteEngine engine;
    private final List<RouteQuery> asked = new ArrayList<>();
    private Function<RouteQuery, RouteResult> answer;

    private final PlaceCandidate hotel = place("해운대 호텔", "Travel and Transportation > Lodging > Hotel", null,
            35.1587, 129.1604, null);
    private final PlaceCandidate museum = place("부산시립미술관", "Arts and Entertainment > Museum", "SIGHT",
            35.1667, 129.1374, null);
    private final PlaceCandidate market = place("자갈치시장", "Retail > Market", "SIGHT", 35.0966, 129.0306, null);

    @BeforeEach
    void setUp() {
        engine = mock(RouteEngine.class);
        when(engine.enabled()).thenReturn(true);
        when(engine.route(any(RouteQuery.class), any(CallAllowance.class))).thenAnswer(inv -> {
            RouteQuery q = inv.getArgument(0);
            synchronized (asked) {
                asked.add(q);
            }
            return answer.apply(q);
        });
    }

    @Test
    void 숙소_복귀가_느려도_두번째_시내_이동은_조회한다() {
        var f = new DayBuilder.Frame(2, WEDNESDAY, 9 * 60, 21 * 60, 22 * 60, 19 * 60 + 30, 5 * 60 + 15,
                hotel, null, hotel, false, false, null, false, "transit", List.of(), List.of(), Integer.MAX_VALUE,
                1.0, null, "KR", 0);
        var draft = DayBuilder.build(f, List.of(sight(museum), sight(market)));
        var wanted = draft.hops().get(1);
        assertThat(draft.hops()).hasSize(3);
        assertThat(wanted.leg().mode()).isEqualTo("BUS");
        double[] pairEnd = CandidateGeo.coordsOf(wanted.to());
        var expected = new GeoPoint(pairEnd[0], pairEnd[1]);
        answer = q -> {
            if (q.destination().lat() == hotel.latitude().doubleValue()) {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return RouteResult.of(RouteStatus.UNAVAILABLE, "otp-kr", "timeout");
            }
            return bus(q, 3, 31, 4, null);
        };
        var routes = new TripRoutes(engine, Clock.systemUTC());
        try {
            routes.resumeSession("KR", null, 1, null, 1200).route(f, draft);
            assertThat(asked)
                    .anyMatch(q -> q.destination().equals(expected));
        } finally {
            routes.close();
        }
    }

    @Test
    void 시간표가_없으면_가까운_검증된_도보를_선택하고_같은_이동을_다시_묻지_않는다() {
        var nearby = place("인접한 방문지", "Arts and Entertainment > Museum", "SIGHT", 35.1677, 129.1604, null);
        var estimate = new TransportLeg("BUS", 17, BigDecimal.valueOf(1.4), BigDecimal.valueOf(1500));
        answer = q -> q.mode() == TravelMode.WALK ? walk(q, 19)
                : RouteResult.of(RouteStatus.NOT_COVERED, null, "no timetable");
        var routes = new TripRoutes(engine, clock);
        try {
            var session = routes.session("JP");
            var need = new TripRoutes.Need("transit", false, false, true);
            TransportLeg first = session.legAt(WEDNESDAY, hotel, nearby, 600, estimate, need);
            var again = session.legAt(WEDNESDAY, hotel, nearby, 600, estimate, need);
            assertThat(first.mode()).isEqualTo("WALK");
            assertThat(first.durationMin()).isEqualTo(19);
            assertThat(first.cost()).isEqualByComparingTo(BigDecimal.ZERO);
            assertThat(first.route().choice().reason()).containsExactly("TRANSIT_TIMETABLE_UNVERIFIED");
            assertThat(again).isEqualTo(first);
            assertThat(asked).extracting(RouteQuery::mode).containsExactly(TravelMode.TRANSIT, TravelMode.WALK);
        } finally {
            routes.close();
        }
    }

    @Test
    void 짐이_있으면_도보로_바꾸지_않고_미확인_시내_버스_운임을_합계에서_뺀다() {
        var nearby = place("인접한 방문지", "Arts and Entertainment > Museum", "SIGHT", 35.1677, 129.1604, null);
        var estimate = new TransportLeg("BUS", 17, BigDecimal.valueOf(1.4), BigDecimal.valueOf(1500));
        answer = q -> RouteResult.of(RouteStatus.NOT_COVERED, null, "no timetable");
        var routes = new TripRoutes(engine, clock);
        try {
            var leg = routes.session("JP").legAt(WEDNESDAY, hotel, nearby, 600, estimate,
                    new TripRoutes.Need("transit", true, false, true));
            assertThat(leg.mode()).isEqualTo("BUS");
            assertThat(leg.cost()).isNull();
            assertThat(leg.route().fare().basis()).isEqualTo(TransportRoute.Fare.UNKNOWN);
            assertThat(asked).extracting(RouteQuery::mode).containsExactly(TravelMode.TRANSIT);
        } finally {
            routes.close();
        }
    }

    @Test void 환승_복구로_외부_호출과_처리시간을_늘리지_않는다() {
        var routes = new TripRoutes(engine, clock);
        try {
            var resumed = routes.resumeSession("KR", null, 2, 1, 8900);
            assertThat(resumed.remainingMillis()).isEqualTo(8900);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> routes.resumeSession("KR", null, 2, 1, 20001))
                    .isInstanceOf(IllegalStateException.class);
            when(engine.route(any(RouteQuery.class), any(CallAllowance.class))).thenAnswer(inv -> {
                CallAllowance calls = inv.getArgument(1);
                assertThat(calls.remaining()).isZero();
                return RouteResult.of(RouteStatus.NOT_COVERED, "test", "offline");
            });
            resumed.between(WEDNESDAY, "11:00", hotel, museum,
                    new GeoUtils.TransportLeg("CAR", 10, BigDecimal.ONE, null), "CAR");
            verify(engine, org.mockito.Mockito.atLeastOnce()).route(any(RouteQuery.class), any(CallAllowance.class));
        } finally {
            routes.close();
        }
    }

    private static PlaceCandidate place(String name, String category, String role, double lat, double lng,
                                        String hours) {
        return new PlaceCandidate(1, nextId++, name, null, category, List.of(), "Busan", "KR",
                BigDecimal.valueOf(lat), BigDecimal.valueOf(lng), null, null, 0.0, null, hours, null, null, false,
                null, null, null, null, role, null, false, null, null, null, null);
    }

    private DayBuilder.Frame frame() {
        return frame(2, WEDNESDAY);
    }

    private DayBuilder.Frame frame(int day, LocalDate date) {
        return new DayBuilder.Frame(day, date, 9 * 60, 21 * 60, 22 * 60, 19 * 60 + 30, 5 * 60 + 15, hotel, null,
                null, false, false, null, false, "transit", List.of(), List.of(), Integer.MAX_VALUE, 1.0, null, "KR", 0);
    }

    @Test
    void 환승_재개는_이미_확인된_다른_날을_다시_조회하지_않는다() {
        var ready = new AtomicBoolean(false);
        answer = q -> q.departAt().toLocalDate().equals(WEDNESDAY) && !ready.get()
                ? RouteResult.of(RouteStatus.UNAVAILABLE, "otp-kr", "preparing graph")
                : bus(q, 2, 20, 3, 1500);
        var firstFrame = frame(1, WEDNESDAY.minusDays(1));
        var secondFrame = frame();
        var firstStop = new DayBuilder.Stop(museum, "sight", "morning", List.of(), true);
        var secondStop = new DayBuilder.Stop(market, "sight", "morning", List.of(), true);
        var tripRoutes = new TripRoutes(engine, clock);
        try {
            var session = tripRoutes.session("KR", null, 2, 1);
            var first = session.route(firstFrame, DayBuilder.build(firstFrame, List.of(firstStop)), List.of(firstStop));
            var second = session.route(secondFrame, DayBuilder.build(secondFrame, List.of(secondStop)), List.of(secondStop));
            var steps = new ArrayList<>(first.built().steps());
            steps.addAll(second.built().steps());
            var prior = new DraftItineraryPlanner.Result(AlternativeBuilder.pruneUsedAndRenumber(steps),
                    List.of(hotel, museum, market), List.of(),
                    List.of(first.frame(), second.frame()),
                    List.of(List.of(new DraftItineraryPlanner.Placed(firstStop, 600)),
                            List.of(new DraftItineraryPlanner.Placed(secondStop, 600))), Map.of(), List.of(), session);
            var planner = mock(DraftItineraryPlanner.class, org.mockito.Mockito.CALLS_REAL_METHODS);
            int receivedBeforeResume = asked.size();

            ready.set(true);
            var resumed = planner.recheckConnections(prior, Set.of(WEDNESDAY));

            assertThat(resumed.routes()).isSameAs(session);
            assertThat(resumed.steps().stream().filter(step -> step.dayNumber() == 1).toList())
                    .isEqualTo(prior.steps().stream().filter(step -> step.dayNumber() == 1).toList());
            assertThat(resumed.steps().stream().filter(step -> step.dayNumber() == 2)
                    .map(StepData::transportationRoute).filter(java.util.Objects::nonNull))
                    .extracting(TransportRoute::status).contains("FOUND");
            assertThat(asked.subList(receivedBeforeResume, asked.size())).isNotEmpty()
                    .allSatisfy(q -> assertThat(q.departAt().toLocalDate()).isEqualTo(WEDNESDAY));
        } finally {
            tripRoutes.close();
        }
    }

    @Test
    void retryWaitsForChangedLegsEvenWhenListedFirst() {
        answer = query -> RouteResult.of(RouteStatus.NOT_COVERED, "otp-kr", "no provider data");
        var estimate = new com.shg.trip.shgtrip.global.util.GeoUtils.TransportLeg("BUS", 20, BigDecimal.ONE,
                BigDecimal.valueOf(1_500));
        var routes = new TripRoutes(engine, clock);
        try {
            var session = routes.editSession("KR");
            var retry = new TripRoutes.Session.EditLeg(WEDNESDAY, "12:00", hotel, market, estimate, "BUS", true);
            var changed = new TripRoutes.Session.EditLeg(WEDNESDAY, "11:00", hotel, museum, estimate, "BUS", false);

            assertThat(session.betweenAll(List.of(retry, changed), true))
                    .extracting(leg -> leg.route().toPlaceId()).containsExactly(market.placeId(), museum.placeId());
        } finally {
            routes.close();
        }
        assertThat(asked).extracting(q -> q.departAt().getHour()).containsExactly(11, 12);
    }

    @Test
    void 장거리_직통_편집은_출발지_시간대를_쓰고_미지원_시각을_추정이나_OTP로_채우지_않는다() {
        var from = SavedItineraryFacts.candidate(com.shg.trip.shgtrip.domain.place.entity.Place.builder()
                .id(3001L).name("London").country("GB").latitude(new BigDecimal("51.532"))
                .longitude(new BigDecimal("-0.127")).build());
        var to = SavedItineraryFacts.candidate(com.shg.trip.shgtrip.domain.place.entity.Place.builder()
                .id(3002L).name("Paris").country("FR").latitude(new BigDecimal("48.880"))
                .longitude(new BigDecimal("2.356")).build());
        when(engine.hasOfficialRailOrBusAccess(any())).thenReturn(true);
        when(engine.officialRailOrBus(any(), any())).thenAnswer(inv -> {
            RouteQuery q = inv.getArgument(0);
            assertThat(q.departAt().getZone().getId()).isEqualTo("Europe/London");
            return q.departAt().getHour() == 9 ? bus(q, 15, 220, 2, null)
                    : RouteResult.of(RouteStatus.NOT_COVERED, null, "no verified service");
        });
        var routes = new TripRoutes(engine, clock);
        try {
            assertThat(routes.canQueryOfficialRailOrBus(WEDNESDAY, from, to, "transit", null)).isTrue();
            for (String mode : List.of("car", "walk", "taxi", "bike")) {
                assertThat(routes.canQueryOfficialRailOrBus(WEDNESDAY, from, to, mode, null)).isFalse();
            }
            assertThat(routes.canQueryOfficialRailOrBus(WEDNESDAY, from, to, "transit", "FLIGHT")).isFalse();
            var session = routes.editSession("FR");
            var scheduled = new TripRoutes.Session.EditLeg(WEDNESDAY, "09:15", from, to, null, null, false);
            var missed = new TripRoutes.Session.EditLeg(WEDNESDAY, "23:15", from, to, null, null, false);
            var results = session.betweenAll(List.of(scheduled, scheduled, missed), true);
            assertThat(results.get(0).route().departAt()).startsWith(WEDNESDAY + "T09:15");
            assertThat(results.get(1)).isEqualTo(results.get(0));
            assertThat(results.get(2)).isNull();
            assertThat(session.betweenAll(List.of(missed), false).getFirst()).isNull();
        } finally {
            routes.close();
        }
        verify(engine, org.mockito.Mockito.times(1)).hasOfficialRailOrBusAccess(any());
        verify(engine, org.mockito.Mockito.times(2)).officialRailOrBus(any(), any());
        verify(engine, never()).route(any(RouteQuery.class), any(CallAllowance.class));
    }

    @Test
    void noChangedRouteCanReuseTheReservedTimeForOnePriorityLeg() {
        var queriesForPriority = new java.util.concurrent.atomic.AtomicInteger();
        answer = query -> query.departAt().getHour() == 11 && queriesForPriority.incrementAndGet() > 1
                ? bus(query, 0, 15, 5, 1500)
                : RouteResult.of(RouteStatus.UNAVAILABLE, "otp-kr", "timeout");
        var estimate = new com.shg.trip.shgtrip.global.util.GeoUtils.TransportLeg("BUS", 20, BigDecimal.ONE, null);
        var routes = new TripRoutes(engine, clock);
        try {
            var priority = new TripRoutes.Session.EditLeg(WEDNESDAY, "11:00", hotel, museum, estimate, "BUS", false);
            var other = new TripRoutes.Session.EditLeg(WEDNESDAY, "12:00", museum, market, estimate, "BUS", false);
            var answers = routes.editSession("KR").betweenAll(List.of(priority, other), true);
            assertThat(answers).extracting(leg -> leg.route().status()).containsExactly("FOUND", "UNAVAILABLE");
        } finally {
            routes.close();
        }
        assertThat(asked).hasSize(3);
        var deadlines = org.mockito.ArgumentCaptor.forClass(CallAllowance.class);
        verify(engine, org.mockito.Mockito.times(3)).route(any(RouteQuery.class), deadlines.capture());
        // 첫 묶음에서 결과를 수집하는 시점과 재사용할 공급자 질의가 만료되는 시점은 다르다.
        assertThat(deadlines.getAllValues()).extracting(CallAllowance::deadline)
                .containsOnly(now.get().plusSeconds(4));
    }

    @Test
    void slowerSecondLegCanStillBeSavedWhenTheFirstRetryFails() {
        var releaseSecond = new java.util.concurrent.CountDownLatch(1);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        answer = query -> {
            if (query.departAt().getHour() == 11) {
                if (attempts.incrementAndGet() == 2) releaseSecond.countDown();
                return RouteResult.of(RouteStatus.UNAVAILABLE, "otp", "timeout");
            }
            try {
                if (!releaseSecond.await(3, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("missing retry");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            return bus(query, 0, 15, 5, 1500);
        };
        var estimate = new com.shg.trip.shgtrip.global.util.GeoUtils.TransportLeg("BUS", 20, BigDecimal.ONE, null);
        var routes = new TripRoutes(engine, clock);
        org.springframework.test.util.ReflectionTestUtils.setField(routes, "editBudget", java.time.Duration.ofMillis(240));
        try {
            var first = new TripRoutes.Session.EditLeg(WEDNESDAY, "11:00", hotel, museum, estimate, "BUS", false);
            var second = new TripRoutes.Session.EditLeg(WEDNESDAY, "12:00", museum, market, estimate, "BUS", false);
            assertThat(routes.editSession("KR").betweenAll(List.of(first, second), true))
                    .extracting(leg -> leg.route().status()).containsExactly("UNAVAILABLE", "FOUND");
        } finally {
            releaseSecond.countDown();
            routes.close();
        }
        assertThat(asked).hasSize(3);
    }

    @Test
    void editReleasesAbandonedLookupsWithTheVerifiedLegStillAvailable() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        answer = query -> {
            if (query.departAt().getHour() == 11) {
                try {
                    entered.countDown();
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    interrupted.countDown();
                }
                return RouteResult.of(RouteStatus.UNAVAILABLE, "slow", "interrupted");
            }
            try {
                if (!entered.await(3, TimeUnit.SECONDS)) throw new AssertionError("slow route did not start");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            return bus(query, 0, 15, 5, 1500);
        };
        var estimate = new GeoUtils.TransportLeg("BUS", 20, BigDecimal.ONE, null);
        var routes = new TripRoutes(engine, Clock.systemUTC());
        org.springframework.test.util.ReflectionTestUtils.setField(routes, "editBudget", Duration.ofMillis(400));
        try {
            var slow = new TripRoutes.Session.EditLeg(WEDNESDAY, "11:00", hotel, museum, estimate, "BUS", false);
            var next = new TripRoutes.Session.EditLeg(WEDNESDAY, "12:00", museum, market, estimate, "BUS", false);
            assertThat(routes.editSession("KR").betweenAll(List.of(slow, next), true))
                    .extracting(leg -> leg.route().status()).containsExactly("UNAVAILABLE", "FOUND");
            assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(asked).hasSize(2);
        } finally {
            release.countDown();
            routes.close();
        }
    }

    @Test
    void queuedTransitDoesNotTakeTheRoadLookupSlot() throws Exception {
        var allQueued = new CountDownLatch(8);
        var release = new CountDownLatch(1);
        answer = query -> {
            if (query.mode() == TravelMode.WALK) return walk(query, 14);
            allQueued.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return RouteResult.of(RouteStatus.UNAVAILABLE, "otp", "interrupted");
        };
        var routes = new TripRoutes(engine, Clock.systemUTC());
        var transit = new GeoUtils.TransportLeg("BUS", 20, BigDecimal.ONE, null);
        var driving = new GeoUtils.TransportLeg("WALK", 20, BigDecimal.ONE, null);
        var edits = java.util.stream.IntStream.range(10, 18)
                .mapToObj(hour -> new TripRoutes.Session.EditLeg(
                        WEDNESDAY, hour + ":00", hotel, museum, transit, "BUS", false))
                .toList();
        Thread background = Thread.startVirtualThread(() -> routes.editSession("KR").betweenAll(edits, false));
        try {
            assertThat(allQueued.await(2, TimeUnit.SECONDS)).isTrue();
            var road = new TripRoutes.Session.EditLeg(WEDNESDAY, "14:00", hotel, museum, driving, "WALK", false);
            var checked = new java.util.concurrent.CompletableFuture<TransportLeg>();
            Thread worker = Thread.startVirtualThread(() -> checked.complete(
                    routes.editSession("KR").betweenAll(List.of(road), false).getFirst()));
            try {
                assertThat(checked.get(1, TimeUnit.SECONDS).route().status()).isEqualTo("FOUND");
            } finally {
                worker.interrupt();
            }
        } finally {
            release.countDown();
            background.join(Duration.ofSeconds(2));
            routes.close();
        }
    }

    @Test
    void 같은_시각과_장소라도_버스와_항공과_선박은_각각의_탑승_근거를_묻는다() {
        answer = q -> bus(q, 0, 15, 5, 1500);
        when(engine.boardingRoute(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> RouteResult.of(RouteStatus.NOT_COVERED, "schedule",
                        call.<LegMode>getArgument(5).name()));
        var routes = new TripRoutes(engine, clock);
        try {
            var session = routes.editSession("KR");
            var legs = List.of("BUS", "FLIGHT", "FERRY", "BUS").stream()
                    .map(mode -> new TripRoutes.Session.EditLeg(WEDNESDAY, "11:00", hotel, museum,
                            new GeoUtils.TransportLeg(mode, 20, BigDecimal.ONE, null), mode, false)).toList();
            var found = session.betweenAll(legs, false);
            assertThat(found).extracting(l -> l.route().status())
                    .containsExactly("FOUND", "NOT_COVERED", "NOT_COVERED", "FOUND");
            assertThat(found).extracting(TransportLeg::mode).containsExactly("BUS", "FLIGHT", "FERRY", "BUS");
            assertThat(asked).hasSize(1);
            verify(engine).boardingRoute(any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.eq(LegMode.AIR), any());
            verify(engine).boardingRoute(any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.eq(LegMode.FERRY), any());
        } finally {
            routes.close();
        }
    }

    @Test
    void temporaryFailureIsReusedInTheBatchAndCanBeCheckedInTheNextBatch() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        answer = query -> calls.incrementAndGet() == 1
                ? RouteResult.of(RouteStatus.UNAVAILABLE, "otp", "timeout") : bus(query, 0, 15, 5, 1500);
        var routes = new TripRoutes(engine, clock);
        var estimate = new GeoUtils.TransportLeg("BUS", 20, BigDecimal.ONE, null);
        var first = new TripRoutes.Session.EditLeg(WEDNESDAY, "11:00", hotel, museum, estimate, "BUS", false);
        var retry = new TripRoutes.Session.EditLeg(WEDNESDAY, "11:00", hotel, museum, estimate, "BUS", true);
        try {
            var session = routes.editSession("KR");
            assertThat(session.betweenAll(List.of(first, retry), false))
                    .extracting(leg -> leg.route().status()).containsExactly("UNAVAILABLE", "UNAVAILABLE");
            assertThat(session.betweenAll(List.of(retry), false).getFirst().route().status()).isEqualTo("FOUND");
            assertThat(calls.get()).isEqualTo(2);
        } finally {
            routes.close();
        }
    }

    @Test
    void cancelledGenerationStopsItsRouteBatch() throws Exception {
        var active = new AtomicBoolean(true);
        var interrupted = new CountDownLatch(1);
        answer = query -> {
            active.set(false);
            try {
                Thread.sleep(20_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                interrupted.countDown();
            }
            return RouteResult.of(RouteStatus.UNAVAILABLE, "slow", "interrupted");
        };
        var routes = new TripRoutes(engine, Clock.systemUTC());
        try {
            var session = routes.session("KR");
            var estimate = new TransportLeg("BUS", 20, BigDecimal.ONE, null);
            var need = new TripRoutes.Need("transit", false, false, true);
            assertThatThrownBy(() -> TripRoutes.whileActive(active::get,
                    () -> session.legAt(WEDNESDAY, hotel, museum, 660, estimate, need)))
                    .isInstanceOf(CancellationException.class);
            assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(asked).hasSize(1);
        } finally {
            routes.close();
        }
    }

    @Test
    void editOnlyQueriesWhenTheWallTimeHasAnIdentifiableInstant() {
        answer = query -> RouteResult.of(RouteStatus.NOT_COVERED, "otp", "no provider data");
        var estimate = new com.shg.trip.shgtrip.global.util.GeoUtils.TransportLeg("BUS", 20, BigDecimal.ONE, null);
        var transition = LocalDate.of(2027, 3, 28);
        var routes = new TripRoutes(engine, clock);
        try {
            assertThat(routes.editSession("US").between(transition, "08:30", hotel, museum, estimate, "BUS").route())
                    .isNull();
            var london = routes.editSession("GB");
            assertThat(london.between(transition, "01:30", hotel, museum, estimate, "BUS").route()).isNull();
            london.between(transition, "02:30", hotel, museum, estimate, "BUS");
        } finally {
            routes.close();
        }
        assertThat(asked).extracting(q -> q.departAt().toInstant())
                .containsExactly(Instant.parse("2027-03-28T01:30:00Z"));
    }

    @Test
    void reusedWalkingRouteDoesNotKeepTheOldOffsetAcrossAClockChange() {
        String before = "2027-03-28T00:15Z";
        String beforeArrival = "2027-03-28T00:30Z";
        var walk = new TransportRoute("ESTIMATED", "ROAD_NETWORK", "FOUND", "local", null, 1L, 2L,
                before, beforeArrival, null, null, List.of(new TransportRoute.Leg("WALK", null, null,
                "A", "B", before, beforeArrival, 15)), null, null, null, null);
        var day = LocalDate.of(2027, 3, 28);

        assertThat(TripRoutes.reuseWalkingRoute(walk, day, "01:30", "GB")).isNull();
        var changed = TripRoutes.reuseWalkingRoute(walk, day, "02:30", "GB");
        assertThat(changed.departAt()).isEqualTo("2027-03-28T02:30+01:00");
        assertThat(changed.arriveAt()).isEqualTo("2027-03-28T02:45+01:00");
        assertThat(changed.legs().getFirst().arriveAt()).isEqualTo(changed.arriveAt());
    }

    /** 요청 시각에서 waitMinutes 뒤 떠나 rideMinutes 타고 walkMinutes 걷는 버스 경로. */
    private static RouteResult bus(RouteQuery q, int waitMinutes, int rideMinutes, int walkMinutes, Integer fareWon) {
        OffsetDateTime boards = q.departAt().toOffsetDateTime().plusMinutes(waitMinutes);
        OffsetDateTime alights = boards.plusMinutes(rideMinutes);
        OffsetDateTime arrives = alights.plusMinutes(walkMinutes);
        List<RouteLeg> legs = List.of(
                new RouteLeg(LegMode.BUS, "해운대", "시립미술관", q.origin(), q.destination(), boards, alights,
                        rideMinutes * 60, 3000, "1003", "부산버스", false),
                new RouteLeg(LegMode.WALK, "시립미술관", null, q.destination(), q.destination(), alights, arrives,
                        walkMinutes * 60, 300, null, null, false));
        RouteSource source = new RouteSource("otp-kr", RouteBasis.GTFS_SCHEDULE, true, "TAGO",
                Instant.parse("2026-11-28T00:00:00Z"), null,
                new RouteSource.ScheduleValidity(null, Instant.parse("2027-06-30T00:00:00Z"), true, q.departAt().toLocalDate()));
        List<Fare> fares = fareWon == null ? List.of() : List.of(new Fare(BigDecimal.valueOf(fareWon), "KRW",
                Fare.Kind.TICKET));
        return RouteResult.found("otp-kr", List.of(new RouteItinerary(q.departAt().toOffsetDateTime(), arrives,
                (int) java.time.Duration.between(q.departAt().toOffsetDateTime(), arrives).toSeconds(), 0, legs, fares,
                source))).withAttempts(List.of(new com.shg.trip.shgtrip.domain.routing.ProviderAttempt("otp-kr",
                RouteStatus.FOUND, null, false, "2026-11-27T18:01:47")));
    }

    private static RouteResult taxi(RouteQuery q, int minutes, int fareWon) {
        OffsetDateTime at = q.departAt().toOffsetDateTime();
        RouteLeg leg = new RouteLeg(LegMode.TAXI, null, null, q.origin(), q.destination(), at, at.plusMinutes(minutes),
                minutes * 60, 4200, null, null, false);
        return RouteResult.found("valhalla", List.of(new RouteItinerary(at, at.plusMinutes(minutes), minutes * 60, 0,
                List.of(leg), List.of(new Fare(BigDecimal.valueOf(fareWon), "KRW", Fare.Kind.TAXI_ESTIMATE)),
                new RouteSource("valhalla", RouteBasis.ROAD_NETWORK, false, "OSM", null, null))));
    }

    private TripRoutes.Day routeDay(List<DayBuilder.Stop> stops) {
        DayBuilder.Frame f = frame();
        return new TripRoutes(engine, clock).session("KR").route(f, DayBuilder.build(f, stops));
    }

    private static DayBuilder.Stop sight(PlaceCandidate p) {
        return new DayBuilder.Stop(p, "sight", "morning", List.of(), true);
    }

    private static StepData stepOf(DayBuilder.Built built, PlaceCandidate p) {
        return built.steps().stream().filter(s -> s.place().name().equals(p.name())).findFirst().orElseThrow();
    }

    @Test
    void 대중교통_경로를_받으면_기다리는_시간까지_이동_시간으로_쓰고_근거를_남긴다() {
        answer = q -> bus(q, 12, 23, 5, 1550);

        DayBuilder.Built built = routeDay(List.of(sight(museum))).built();

        StepData step = stepOf(built, museum);
        assertThat(step.transportationMode()).isEqualTo("BUS");
        assertThat(step.transportationDuration()).isEqualTo(40);
        assertThat(step.startTime()).isEqualTo("09:40");
        assertThat(step.transportationCost()).isEqualByComparingTo("1550");
        TransportRoute r = step.transportationRoute();
        assertThat(r.confidence()).isEqualTo("GTFS_SCHEDULE");
        assertThat(r.provider()).isEqualTo("otp-kr");
        assertThat(r.dataVersion()).isEqualTo("2026-11-27T18:01:47");
        assertThat(r.waitMinutes()).isEqualTo(12);
        assertThat(r.departAt()).isEqualTo("2027-05-19T09:00+09:00");
        assertThat(r.validUntil()).isEqualTo("2027-06-30T00:00:00Z");
        assertThat(r.fare().basis()).as("GTFS 요금표로 낸 운임").isEqualTo("PUBLIC_DATA");
        assertThat(r.fare().per()).isEqualTo(TransportRoute.Fare.PERSON);
        assertThat(r.fare().currency()).isEqualTo("KRW");
        assertThat(r.legs()).extracting(TransportRoute.Leg::line).containsExactly("1003", null);
        assertThat(r.estimated()).isFalse();
    }

    @Test
    void 다시_맞춘_뒤_떠나는_시각으로_다음_구간을_묻고_저장한_출발_시각이_앞_스텝_끝과_같다() {
        answer = q -> bus(q, 10, 50, 5, null);

        DayBuilder.Built built = routeDay(List.of(sight(museum), sight(market))).built();

        List<StepData> steps = built.steps();
        for (int i = 1; i < steps.size(); i++) {
            TransportRoute r = steps.get(i).transportationRoute();
            assertThat(r).isNotNull();
            assertThat(r.departAt().substring(11, 16)).isEqualTo(steps.get(i - 1).endTime());
            assertThat(r.confidence()).isEqualTo("GTFS_SCHEDULE");
        }
        assertThat(stepOf(built, museum).startTime()).isEqualTo("10:05");
    }

    /** 걷는 경로. 도로망 경로라 출발 시각과 상관없이 같은 시간이 걸린다. */
    private static RouteResult walk(RouteQuery q, int minutes) {
        OffsetDateTime at = q.departAt().toOffsetDateTime();
        RouteLeg leg = new RouteLeg(LegMode.WALK, null, null, q.origin(), q.destination(), at, at.plusMinutes(minutes),
                minutes * 60, 900, null, null, false);
        return RouteResult.found("valhalla", List.of(new RouteItinerary(at, at.plusMinutes(minutes), minutes * 60, 0,
                List.of(leg), List.of(), new RouteSource("valhalla", RouteBasis.ROAD_NETWORK, false, "OSM", null, null))));
    }

    @Test
    void 첫_방문에_대기가_있으면_확인된_접근_뒤_열차와_첫_이동을_함께_묻는다() {
        var lunch = place("점심", "Dining and Drinking > Restaurant > Korean Restaurant", "MEAL",
                35.1710, 129.1150, null);
        var next = place("다음 숙소", "Travel and Transportation > Lodging > Hotel", null, 35.87, 128.60, null);
        var f = new DayBuilder.Frame(1, WEDNESDAY, 9 * 60, 21 * 60, 22 * 60, 19 * 60 + 30, 5 * 60 + 15,
                hotel, null, next, false, false, null, false, "transit", List.of(), List.of(), Integer.MAX_VALUE,
                1.0, new TransportLeg("TRAIN", 80, BigDecimal.valueOf(100), null), "KR", 0);
        var day = DayBuilder.build(f, List.of(new DayBuilder.Stop(lunch, "meal", "lunch", List.of(), true),
                new DayBuilder.Stop(market, "sight", "afternoon", List.of(), true)), true);
        var first = day.hops().getFirst();
        assertThat(ScheduleTimes.toMinutesOrZero(stepOf(day, lunch).startTime()))
                .isGreaterThan(first.departMin() + first.leg().durationMin());
        var askedFirst = new CountDownLatch(1);
        var overlapped = new AtomicBoolean();
        answer = q -> {
            if (q.destination().lat() == lunch.latitude().doubleValue()) {
                askedFirst.countDown();
                return bus(q, 0, first.leg().durationMin(), 0, null);
            }
            if (q.destination().lat() == next.latitude().doubleValue()) {
                try {
                    overlapped.set(askedFirst.await(2, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return bus(q, 0, 80, 0, null);
            }
            return bus(q, 0, 51, 0, null);
        };
        var router = new TripRoutes(engine, clock);
        try {
            var result = router.session("KR").route(f, day).built();
            assertThat(asked.getFirst().destination().lat()).isEqualTo(market.latitude().doubleValue());
            assertThat(overlapped).isTrue();
            assertThat(asked.stream().filter(q -> q.destination().lat() == lunch.latitude().doubleValue())).hasSize(1);
            assertThat(stepOf(result, lunch).transportationRoute().estimated()).isFalse();
        } finally {
            router.close();
        }
    }

    @Test
    void 확인된_접근과_열차_뒤에만_남은_예산을_재분배하고_다음날_몫은_남긴다() {
        var destination = place("숙소", "Travel and Transportation > Lodging > Hotel", null, 35.87, 128.60, null);
        var frame = new DayBuilder.Frame(1, WEDNESDAY, 9 * 60, 21 * 60, 22 * 60, 19 * 60 + 30, 5 * 60 + 15,
                hotel, null, destination, false, false, null, false, "transit", List.of(), List.of(), Integer.MAX_VALUE,
                1.0, new TransportLeg("TRAIN", 80, BigDecimal.valueOf(100), null), "KR", 0);
        var day = DayBuilder.build(frame, List.of(sight(museum), sight(market)), true);
        var start = now.get();
        var routes = new TripRoutes(engine, clock);
        try {
            var session = routes.resumeSession("KR", null, 2, 1, 12_500);
            answer = q -> {
                if (q.destination().lat() == market.latitude().doubleValue()) {
                    now.set(start.plusMillis(2_500));
                    return bus(q, 2, 51, 5, null);
                }
                if (q.destination().lat() == destination.latitude().doubleValue()) {
                    now.set(start.plusMillis(10_040));
                    var at = q.departAt().toOffsetDateTime();
                    var rail = new RouteLeg(LegMode.RAIL, "가", "나", q.origin(), q.destination(), at, at.plusMinutes(80),
                            4800, 100000, "R", "철도", false);
                    return RouteResult.found("otp", List.of(new RouteItinerary(at, at.plusMinutes(80), 4800, 0,
                            List.of(rail), List.of(), new RouteSource("otp", RouteBasis.GTFS_SCHEDULE, false, "t", null, null))));
                }
                now.set(start.plusMillis(11_500));
                return bus(q, 0, day.hops().getFirst().leg().durationMin(), 0, null);
            };
            var result = session.route(frame, day).built();
            var calls = org.mockito.ArgumentCaptor.forClass(CallAllowance.class);
            verify(engine, org.mockito.Mockito.times(3)).route(any(RouteQuery.class), calls.capture());
            assertThat(calls.getAllValues()).extracting(CallAllowance::deadline)
                    .containsExactly(start.plusSeconds(10), start.plusMillis(10_500), start.plusMillis(11_680));
            assertThat(session.remainingMillis()).isEqualTo(1_000);
            assertThat(result.steps().getLast().transportationRoute().basis()).isEqualTo("GTFS_SCHEDULE");
            assertThat(stepOf(result, museum).transportationRoute().estimated()).isFalse();
        } finally {
            routes.close();
        }
    }

    @Test
    void 앞_구간과_연결편을_순차_조회해도_다음_날의_몫을_남긴다() {
        var destination = place("숙소", "Travel and Transportation > Lodging > Hotel", null, 35.87, 128.60, null);
        var rail = new TransportLeg("TRAIN", 80, BigDecimal.valueOf(100), null);
        var frame = new DayBuilder.Frame(1, WEDNESDAY, 9 * 60, 21 * 60, 22 * 60, 19 * 60 + 30, 5 * 60 + 15,
                hotel, null, destination, false, false, null, false, "transit", List.of(), List.of(), Integer.MAX_VALUE,
                1.0, rail, "KR", 0);
        var day = DayBuilder.build(frame, List.of(sight(museum), sight(market)), true);
        var start = now.get();
        var routes = new TripRoutes(engine, clock);
        try {
            var session = routes.session("KR", null, 2, 1);
            answer = q -> {
                if (q.destination().lat() == destination.latitude().doubleValue()) now.set(start.plusSeconds(16));
                return bus(q, 5, 40, 5, null);
            };
            session.route(frame, day);
            var calls = org.mockito.ArgumentCaptor.forClass(CallAllowance.class);
            verify(engine, org.mockito.Mockito.atLeast(2)).route(any(RouteQuery.class), calls.capture());
            assertThat(calls.getAllValues()).extracting(CallAllowance::deadline).containsOnly(start.plusSeconds(16));
            assertThat(session.remainingMillis()).isEqualTo(4_000L);
        } finally {
            routes.close();
        }
    }

    @Test
    void 도시를_옮기는_숙소행_열차는_앞_구간을_맞춘_출발시각에_한번만_묻는다() {
        var nextHotel = place("다음 숙소", "Travel and Transportation > Lodging > Hotel", null, 35.87, 128.60, null);
        var train = new TransportLeg("TRAIN", 80, BigDecimal.valueOf(100), null);
        var f = new DayBuilder.Frame(2, WEDNESDAY, 9 * 60, 21 * 60, 22 * 60, 19 * 60 + 30, 5 * 60 + 15,
                hotel, null, nextHotel, false, false, null, false, "transit", List.of(), List.of(), Integer.MAX_VALUE,
                1.0, train, "KR", 0);
        var built = DayBuilder.build(f, List.of(sight(museum), sight(market)), true);
        var oldDeparture = built.hops().getLast().departMin();
        var approach = built.hops().get(built.hops().size() - 2);
        var first = built.hops().getFirst();
        answer = q -> {
            if (q.destination().lat() == first.to().latitude().doubleValue()) {
                return bus(q, 0, first.leg().durationMin(), 0, null);
            }
            return bus(q, 2, q.destination().lat() > 35.5 ? 73 : 51, 5, null);
        };
        var routes = new TripRoutes(engine, clock);
        try {
            var day = routes.session("KR").route(f, built).built();
            var connection = day.hops().getLast();
            assertThat(asked.getFirst().destination().lat()).isEqualTo(approach.to().latitude().doubleValue());
            assertThat(asked.get(1).destination().lat()).isEqualTo(nextHotel.latitude().doubleValue());
            assertThat(connection.departMin()).isNotEqualTo(oldDeparture);
            var queries = asked.stream().filter(q -> q.destination().lat() > 35.5).toList();
            assertThat(queries).singleElement().satisfies(q -> {
                assertThat(q.mode()).isEqualTo(TravelMode.TRANSIT);
                assertThat(q.departAt().toLocalTime().toSecondOfDay() / 60).isEqualTo(connection.departMin());
            });
            assertThat(day.steps().getLast().transportationRoute().estimated()).isFalse();
        } finally {
            routes.close();
        }
    }

    @Test
    void 다시_쓴_도보_구간도_근거의_출발_시각은_그_구간이_떠나는_시각이다() {
        PlaceCandidate gallery = place("가까운 전시관", "Arts and Entertainment > Museum", "SIGHT", 35.1600, 129.1590, null);
        PlaceCandidate beach = place("해변 산책로", "Arts and Entertainment > Museum", "SIGHT", 35.1590, 129.1630, null);
        answer = q -> walk(q, 25);
        DayBuilder.Frame f = new DayBuilder.Frame(2, WEDNESDAY, 9 * 60, 21 * 60, 22 * 60, 19 * 60 + 30, 5 * 60 + 15,
                hotel, null, hotel, false, false, null, false, "walk", List.of(), List.of(), Integer.MAX_VALUE, 1.0,
                null, "KR", 0);
        TripRoutes.Session session = new TripRoutes(engine, clock).session("KR");

        DayBuilder.Built built = session.route(f, DayBuilder.build(f, List.of(sight(gallery), sight(beach)))).built();

        List<StepData> steps = built.steps();
        for (int i = 1; i < steps.size(); i++) {
            TransportRoute r = steps.get(i).transportationRoute();
            assertThat(r.departAt().substring(11, 16)).as(steps.get(i).place().name()).isEqualTo(steps.get(i - 1).endTime());
            assertThat(r.arriveAt().substring(11, 16)).isEqualTo(steps.get(i).startTime());
        }
    }

    @Test
    void 출발이_바뀐_도보_추정은_세부_경로도_같이_옮긴다() {
        answer = q -> walk(q, 15);
        var router = new TripRoutes(engine, clock);
        try {
            var session = router.session("KR");
            var f = frame();
            var built = session.route(f, DayBuilder.build(f, List.of(sight(museum)))).built();
            var hop = built.hops().getFirst();
            var step = stepOf(built, museum);
            var original = step.transportationRoute();
            var moved = new DayBuilder.Hop(hop.from(), hop.to(), hop.departMin() - 3,
                    new TransportLeg("WALK", 15, step.transportationDistance(), null, original), hop.step());
            var missing = new java.util.HashMap<DayBuilder.Hop, TransportLeg>();
            missing.put(moved, null);
            var route = session.settled(f, built, missing).steps().get(hop.step()).transportationRoute();
            assertThat(route.estimated()).isTrue();
            assertThat(route.departAt()).isEqualTo("2027-05-19T08:57+09:00");
            assertThat(route.legs().getFirst().departAt()).isEqualTo(route.departAt());
            assertThat(route.legs().getLast().arriveAt()).isEqualTo(route.arriveAt());
        } finally {
            router.close();
        }
    }

    @Test
    void 이미_출발한_버스의_도착을_새_출발시각에서_계산하지_않는다() {
        answer = q -> bus(q, 5, 20, 5, null);
        TripRoutes.Session session = new TripRoutes(engine, clock).session("KR");
        DayBuilder.Frame f = frame();
        DayBuilder.Built built = session.route(f, DayBuilder.build(f, List.of(sight(museum)))).built();
        DayBuilder.Hop hop = built.hops().get(0);
        DayBuilder.Hop later = new DayBuilder.Hop(hop.from(), hop.to(), hop.departMin() + 15,
                new TransportLeg(hop.leg().mode(), 30, hop.leg().distanceKm(), hop.leg().cost(),
                        stepOf(built, museum).transportationRoute()), hop.step());
        java.util.Map<DayBuilder.Hop, TransportLeg> noAnswer = new java.util.HashMap<>();
        noAnswer.put(later, null);

        TransportRoute r = session.settled(f, built, noAnswer).steps().get(later.step()).transportationRoute();

        assertThat(r.departAt()).isEqualTo("2027-05-19T09:15+09:00");
        assertThat(r.arriveAt()).isNull();
        assertThat(r.estimated()).isTrue();
        assertThat(r.status()).isEqualTo("UNAVAILABLE");
        assertThat(r.unreachable()).isFalse();
        assertThat(r.note()).contains("missed");
        assertThat(r.legs()).isEmpty();
    }

    private static final OffsetDateTime QUERY = WEDNESDAY.atTime(15, 44).atOffset(SEOUL);

    private static TransportRoute.Leg timedPart(String mode, int start, int seconds, String trip) {
        var t = QUERY.plusSeconds(start);
        return new TransportRoute.Leg(mode, null, null, null, null, t.toString(), t.plusSeconds(seconds).toString(),
                (seconds + 59) / 60, null, null, trip, null, null, null, null, null,
                trip == null ? null : WEDNESDAY.toString(), null, 100, null, null, null, null, null, seconds, false,
                null, "shape-" + start);
    }

    private TransportRoute scheduled(List<TransportRoute.Leg> legs) {
        return new TransportRoute("GTFS_SCHEDULE", "GTFS_SCHEDULE", "FOUND", "otp", "v1",
                hotel.placeId(), museum.placeId(), QUERY.toString(), QUERY.plusMinutes(25).toString(), 9, 1,
                legs, null, now.get().toString(), "2027-06-30T00:00:00Z", null);
    }

    private TransportRoute mixed() {
        return scheduled(List.of(timedPart("WALK", 175, 365, null), timedPart("RAIL", 540, 240, "a"),
                timedPart("RAIL", 1140, 60, "b"), timedPart("WALK", 1200, 297, null)));
    }

    private StepData shift(TransportRoute route, int minute, String start) {
        var router = new TripRoutes(engine, clock);
        try {
            var leg = new TransportLeg("TRAIN", 25, BigDecimal.TEN, null, route);
            var hop = new DayBuilder.Hop(hotel, museum, minute, leg, 0);
            var step = new StepData(1, 2, start, "18:00", null, List.of(), "TRAIN", 25, BigDecimal.TEN,
                    null, null, null, route);
            var built = new DayBuilder.Built(List.of(step), List.of(), List.of(), List.of(), List.of(hop));
            return router.session("KR").settled(frame(), built, java.util.Collections.singletonMap(hop, null))
                    .steps().getFirst();
        } finally {
            router.close();
        }
    }

    @Test
    void 시각재검증_고정편은_출발을_당겨도_승하차와_도착을_옮기지_않는다() {
        var original = mixed();
        var step = shift(original, 15 * 60 + 42, "17:30");
        var r = TransportRoute.fromJson(step.transportationRoute().toJson());
        assertThat(step.transportationDuration()).isEqualTo(27);
        assertThat(r.waitMinutes()).isEqualTo(11);
        assertThat(r.arriveAt()).isEqualTo(QUERY.plusMinutes(25).toString());
        assertThat(r.legs()).isEqualTo(original.legs());
        assertThat(r.transfers()).isEqualTo(1);
        assertThat(r.estimated()).isTrue();
        assertThat(step.startTime()).isEqualTo("17:30");
    }

    @Test
    void 시각재검증_접근_시작_55초_전은_가능하지만_5초_후는_보류한다() {
        var before = shift(mixed(), 15 * 60 + 46, "16:09");
        assertThat(before.transportationDuration()).isEqualTo(23);
        assertThat(before.transportationRoute().waitMinutes()).isEqualTo(7);
        var after = shift(mixed(), 15 * 60 + 47, "17:30");
        assertThat(after.transportationRoute().status()).isEqualTo("UNAVAILABLE");
        assertThat(after.transportationRoute().unreachable()).isFalse();
    }

    @Test
    void 시각재검증_예약과_충돌하는_구간은_실제_소요를_줄이지_않는다() {
        var step = shift(mixed(), 15 * 60 + 42, "16:08");
        assertThat(step.transportationDuration()).isEqualTo(27);
        assertThat(step.transportationRoute().status()).isEqualTo("UNAVAILABLE");
        assertThat(step.transportationRoute().note()).contains("visit");
    }

    @Test
    void 시각재검증_만료와_판변경은_미운행으로_단정하지_않는다() {
        var original = mixed();
        when(engine.dataVersion("otp")).thenReturn("v2");
        assertThat(shift(original, 942, "17:30").transportationRoute().status()).isEqualTo("UNAVAILABLE");
        when(engine.dataVersion("otp")).thenReturn("v1");
        now.set(Instant.parse("2027-06-30T00:00:00Z"));
        assertThat(shift(original, 942, "17:30").transportationRoute().status()).isEqualTo("UNAVAILABLE");
    }

    @Test
    void 시각재검증_다른_날이나_시차가_다른_출발은_재사용하지_않는다() {
        var original = mixed();
        for (var other : List.of(QUERY.minusDays(1), QUERY.withOffsetSameInstant(ZoneOffset.UTC))) {
            var changed = original.movedTo(other.toString(), other.plusMinutes(25).toString(), original.legs());
            assertThat(shift(changed, 942, "17:30").transportationRoute().status()).isEqualTo("UNAVAILABLE");
        }
    }

    @Test
    void 시각재검증_환승시각_역전과_접근_근거_누락을_보류한다() {
        var parts = new ArrayList<>(mixed().legs());
        parts.set(2, timedPart("RAIL", 779, 60, "b"));
        assertThat(shift(scheduled(parts), 942, "17:30").transportationRoute().status()).isEqualTo("UNAVAILABLE");
        parts.set(0, new TransportRoute.Leg("WALK", null, null, null, null, null, null, 6));
        assertThat(shift(scheduled(parts), 942, "17:30").transportationRoute().status()).isEqualTo("UNAVAILABLE");
    }

    @Test
    void 시각재검증_첫_버스_출발과_같은_시각까지_탑승하고_이후에는_보류한다() {
        var source = scheduled(List.of(timedPart("BUS", 480, 665, "a"), timedPart("RAIL", 1200, 297, "b")));
        var first = shift(source, 15 * 60 + 52, "17:30");
        assertThat(first.transportationDuration()).isEqualTo(17);
        assertThat(first.transportationRoute().waitMinutes()).isEqualTo(1);
        assertThat(first.transportationRoute().legs()).isEqualTo(source.legs());
        assertThat(shift(source, 15 * 60 + 53, "17:30").transportationRoute().status()).isEqualTo("UNAVAILABLE");
    }

    @Test
    void 시각재검증_실시간과_추정_근거는_고정편으로_재사용하지_않는다() {
        var source = mixed();
        var live = TransportRoute.fromJson(source.toJson().replace("\"realtime\":false", "\"realtime\":true"));
        assertThat(live.legs().getFirst().realtime()).isTrue();
        for (var r : List.of(source.downgraded("expired"), live)) {
            var route = shift(r, 942, "17:30").transportationRoute();
            assertThat(route.status()).isEqualTo("UNAVAILABLE");
            assertThat(route.unreachable()).isFalse();
        }
    }

    private DayBuilder.Frame anyModeFrame() {
        return new DayBuilder.Frame(2, WEDNESDAY, 9 * 60, 21 * 60, 22 * 60, 19 * 60 + 30, 5 * 60 + 15, hotel, null,
                null, false, false, null, false, "any", List.of(), List.of(), Integer.MAX_VALUE, 1.0, null, "KR", 0);
    }

    @Test
    void 수단을_정하지_않은_여행은_그_시각_대중교통이_없으면_택시로_바꾸고_이유를_남긴다() {
        answer = q -> q.mode() == TravelMode.TRANSIT
                ? RouteResult.of(RouteStatus.NO_CONNECTION, "otp-kr", "no itinerary after last bus")
                : taxi(q, 14, 9200);
        TripRoutes.Session session = new TripRoutes(engine, clock).session("KR");
        DayBuilder.Frame f = anyModeFrame();

        DayBuilder.Built built = session.route(f, DayBuilder.build(f, List.of(sight(market)))).built();

        StepData step = stepOf(built, market);
        assertThat(step.transportationMode()).isEqualTo("TAXI");
        assertThat(step.transportationDuration()).isEqualTo(14);
        assertThat(step.transportationCost()).isEqualByComparingTo("9200");
        assertThat(step.transportationRoute().note()).startsWith("no transit connection");
        assertThat(session.notes()).anyMatch(n -> n.contains("택시로 계산"));
        assertThat(session.stats().summary()).containsEntry("taxiFallbacks", 1L);
    }

    @Test
    void 대중교통만_다니는_여행은_편이_없는_장소를_그_시각에_넣지_않고_택시로_바꾸지_않는다() {
        PlaceCandidate later = place("저녁 전망대", "Arts and Entertainment > Museum", "SIGHT", 35.1700, 129.1400, null);
        answer = q -> q.mode() != TravelMode.TRANSIT ? taxi(q, 14, 9200)
                : q.destination().lat() == 35.17 ? RouteResult.of(RouteStatus.NO_CONNECTION, "otp-kr", "no itinerary")
                : bus(q, 5, 20, 5, null);
        TripRoutes.Session session = new TripRoutes(engine, clock).session("KR");
        DayBuilder.Frame f = frame();

        DayBuilder.Built built = session.route(f, DayBuilder.build(f, List.of(sight(museum), sight(later)))).built();

        assertThat(built.steps()).noneMatch(s -> "TAXI".equals(s.transportationMode()));
        assertThat(asked).noneMatch(q -> q.mode() == TravelMode.TAXI);
        assertThat(built.missed()).extracting(DayBuilder.Drop::reason).containsExactly(DayBuilder.NO_TRANSIT);
        assertThat(built.missed().get(0).cause()).isEqualTo(DraftItineraryPlanner.MissCause.TRANSIT);
    }

    @Test
    void 실제_경로로_점심이_빠지면_확인한_대안_식당으로_끼니를_살린다() {
        String restaurant = "Dining and Drinking > Restaurant > Korean Restaurant";
        PlaceCandidate first = place("첫 식당", restaurant, "MEAL", 35.2000, 129.1500, "수요일: 11:00 ~ 15:00");
        PlaceCandidate alternate = place("대안 식당", restaurant, "MEAL", 35.1800, 129.1550, "수요일: 11:00 ~ 15:00");
        answer = q -> q.destination().lat() == 35.2000
                ? RouteResult.of(RouteStatus.NO_CONNECTION, "otp-kr", "no itinerary")
                : bus(q, 1, 8, 3, 1500);
        List<DayBuilder.Stop> stops = List.of(sight(museum), new DayBuilder.Stop(first, "meal", "lunch", List.of(alternate)));
        DayBuilder.Frame frame = frame();
        DayBuilder.Built estimated = DayBuilder.build(frame, stops);
        assertThat(estimated.placed()).contains(first);

        DayBuilder.Built routed = new TripRoutes(engine, clock).session("KR").route(frame, estimated, stops).built();

        assertThat(routed.placed()).contains(museum, alternate).doesNotContain(first);
        assertThat(DayBuilder.hasLunch(routed)).isTrue();
        assertThat(stepOf(routed, alternate).transportationRoute().estimated()).isFalse();
    }

    @Test
    void 대중교통만_다니는_여행의_숙소_구간에_편이_없으면_요청하지_않은_장소부터_덜어_더_일찍_떠난다() {
        PlaceCandidate spare = place("들러도 되는 곳", "Arts and Entertainment > Museum", "SIGHT", 35.1650, 129.1380, null);
        answer = q -> {
            int at = q.departAt().getHour() * 60 + q.departAt().getMinute();
            boolean toHotel = q.destination().lat() == hotel.latitude().doubleValue();
            if (toHotel && at > 12 * 60) return RouteResult.of(RouteStatus.NO_CONNECTION, "otp-kr", "no itinerary");
            return bus(q, 5, 20, 5, null);
        };
        DayBuilder.Frame f = new DayBuilder.Frame(2, WEDNESDAY, 9 * 60, 21 * 60, 22 * 60, 19 * 60 + 30, 5 * 60 + 15,
                hotel, null, hotel, false, false, null, false, "transit", List.of(), List.of(), Integer.MAX_VALUE, 1.0,
                null, "KR", 0);
        List<DayBuilder.Stop> stops = List.of(sight(museum),
                new DayBuilder.Stop(spare, "sight", "afternoon", List.of(), false));

        DayBuilder.Built built = new TripRoutes(engine, clock).session("KR").route(f, DayBuilder.build(f, stops))
                .built();

        assertThat(built.placed()).contains(museum).doesNotContain(spare);
        assertThat(built.drops()).anyMatch(d -> d.stop().place() == spare && DayBuilder.NO_TRANSIT.equals(d.reason()));
        StepData lodging = built.steps().get(built.steps().size() - 1);
        assertThat(lodging.transportationRoute().unreachable()).isFalse();
    }

    @Test
    void 대중교통이_택시보다_크게_느리면_택시로_가고_대중교통만_다니는_여행은_그대로_둔다() {
        answer = q -> q.mode() == TravelMode.TRANSIT ? bus(q, 40, 70, 10, null) : taxi(q, 25, 18000);
        DayBuilder.Frame any = new DayBuilder.Frame(2, WEDNESDAY, 9 * 60, 21 * 60, 22 * 60, 19 * 60 + 30, 5 * 60 + 15,
                hotel, null, null, false, false, null, false, "any", List.of(), List.of(), Integer.MAX_VALUE, 1.0,
                null, "KR", 0);

        StepData taxiStep = stepOf(new TripRoutes(engine, clock).session("KR")
                .route(any, DayBuilder.build(any, List.of(sight(market)))).built(), market);
        StepData busStep = stepOf(routeDay(List.of(sight(market))).built(), market);

        assertThat(taxiStep.transportationMode()).isEqualTo("TAXI");
        assertThat(taxiStep.transportationDuration()).isEqualTo(25);
        assertThat(taxiStep.transportationRoute().choice().reason()).contains("FASTEST");
        assertThat(taxiStep.transportationRoute().choice().alternatives()).singleElement().satisfies(o -> {
            assertThat(o.mode()).isEqualTo("TRANSIT");
            assertThat(o.minutes()).isEqualTo(120);
            assertThat(o.why()).isEqualTo("SLOWER");
        });
        assertThat(busStep.transportationMode()).as("대중교통만 다니는 여행").isEqualTo("BUS");
        assertThat(busStep.transportationDuration()).isEqualTo(120);
    }

    @Test
    void 첫차까지의_긴_대기도_반영하고_허용된_택시만_비교한다() {
        answer = q -> q.mode() == TravelMode.TRANSIT ? bus(q, 200, 20, 5, null) : taxi(q, 15, 11000);
        DayBuilder.Frame any = anyModeFrame();

        StepData byTaxi = stepOf(new TripRoutes(engine, clock).session("KR")
                .route(any, DayBuilder.build(any, List.of(sight(market)))).built(), market);
        DayBuilder.Built transitOnly = routeDay(List.of(sight(museum))).built();

        assertThat(byTaxi.transportationMode()).isEqualTo("TAXI");
        assertThat(byTaxi.transportationRoute().choice().alternatives()).anyMatch(o -> o.minutes() == 225);
        assertThat(stepOf(transitOnly, museum).transportationDuration()).isEqualTo(225);
    }

    @Test
    void 택시가_빨라도_하루_예산_몫을_넘는_요금이면_대중교통으로_간다() {
        answer = q -> q.mode() == TravelMode.TRANSIT ? bus(q, 40, 70, 10, null) : taxi(q, 25, 18000);
        DayBuilder.Frame any = anyModeFrame();

        StepData step = stepOf(new TripRoutes(engine, clock).session("KR", BigDecimal.valueOf(100_000), 1, null)
                .route(any, DayBuilder.build(any, List.of(sight(market)))).built(), market);

        assertThat(step.transportationMode()).as("하루 10만 원의 15% = 15,000원 < 18,000원").isEqualTo("BUS");
    }

    @Test
    void 대중교통으로_물었는데_걷기만_오래_나오면_택시와_견주되_대중교통_여행은_장소를_빼지_않고_추정으로_둔다() {
        answer = q -> q.mode() == TravelMode.TRANSIT ? walk(q, 137) : taxi(q, 20, 15000);
        DayBuilder.Frame any = anyModeFrame();

        StepData byTaxi = stepOf(new TripRoutes(engine, clock).session("KR")
                .route(any, DayBuilder.build(any, List.of(sight(market)))).built(), market);
        DayBuilder.Built transitOnly = routeDay(List.of(sight(market))).built();

        assertThat(byTaxi.transportationMode()).isEqualTo("TAXI");
        assertThat(byTaxi.transportationRoute().note()).startsWith("only walking 137 min");
        assertThat(transitOnly.placed()).contains(market);
        StepData kept = stepOf(transitOnly, market);
        assertThat(kept.transportationMode()).isEqualTo("BUS");
        assertThat(kept.transportationRoute().unreachable()).isFalse();
        assertThat(kept.transportationRoute().status()).isEqualTo("NOT_COVERED");
    }

    @Test
    void 시내_대중교통의_다음_구간은_앞_구간을_반영한_출발로_한_번만_묻는다() {
        var f = frame();
        var draft = DayBuilder.build(f, List.of(sight(museum), sight(market)));
        var target = draft.hops().get(1);
        answer = q -> bus(q, 3, 31, 4, null);
        var result = new TripRoutes(engine, clock).session("KR").route(f, draft).built();
        var settled = result.hops().get(1);
        assertThat(settled.departMin()).isNotEqualTo(target.departMin());
        double[] end = CandidateGeo.coordsOf(target.to());
        assertThat(asked.stream().filter(q -> q.destination().equals(new GeoPoint(end[0], end[1])))
                .map(q -> q.departAt().toLocalTime().toSecondOfDay() / 60)).containsExactly(settled.departMin());
        assertThat(stepOf(result, target.to()).transportationRoute().basis()).isEqualTo("GTFS_SCHEDULE");
    }

    @Test
    void 시작_대기가_있는_방문보다_도착_즉시_시작하는_방문_뒤의_출발을_먼저_맞춘다() {
        var f = frame();
        var lunch = place("점심", "Dining and Drinking > Restaurant > Korean Restaurant", "MEAL",
                35.1710, 129.1150, null);
        var draft = DayBuilder.build(f, List.of(new DayBuilder.Stop(lunch, "meal", "lunch", List.of(), true),
                new DayBuilder.Stop(market, "sight", "afternoon", List.of(), true),
                new DayBuilder.Stop(museum, "sight", "afternoon", List.of(), true)), true);
        assertThat(draft.hops()).extracting(h -> h.leg().mode()).containsExactly("BUS", "BUS", "BUS");
        var first = draft.hops().getFirst();
        assertThat(ScheduleTimes.toMinutesOrZero(stepOf(draft, lunch).startTime()))
                .isGreaterThan(first.departMin() + first.leg().durationMin());
        answer = q -> bus(q, 3, 31, 4, null);
        var router = new TripRoutes(engine, clock);
        try {
            var result = router.session("KR").route(f, draft).built();
            var last = result.hops().getLast();
            assertThat(last.to()).isSameAs(museum);
            assertThat(last.departMin()).isNotEqualTo(draft.hops().getLast().departMin());
            double[] end = CandidateGeo.coordsOf(museum);
            assertThat(asked.stream().filter(q -> q.destination().equals(new GeoPoint(end[0], end[1])))
                    .map(q -> q.departAt().toLocalTime().toSecondOfDay() / 60)).containsExactly(last.departMin());
            assertThat(stepOf(result, museum).transportationRoute().basis()).isEqualTo("GTFS_SCHEDULE");
        } finally {
            router.close();
        }
    }

    @Test
    void 시간표가_거리_추정보다_세_배_넘게_걸려도_조회한_이동시간을_쓴다() {
        answer = q -> bus(q, 5, 220, 5, null);
        DayBuilder.Frame f = frame();
        DayBuilder.Built estimate = DayBuilder.build(f, List.of(sight(market)));
        int estimated = stepOf(estimate, market).transportationDuration();

        StepData step = stepOf(new TripRoutes(engine, clock).session("KR").route(f, estimate).built(), market);

        assertThat(step.transportationDuration()).isEqualTo(230).isGreaterThan(3 * estimated);
        assertThat(step.transportationRoute().basis()).isEqualTo("GTFS_SCHEDULE");
        assertThat(step.transportationRoute().legs()).isNotEmpty();
    }

    /** 요청 시각에서 waitMinutes 뒤 떠나 rideMinutes 타는 배. */
    private static RouteResult ferry(RouteQuery q, int waitMinutes, int rideMinutes) {
        OffsetDateTime boards = q.departAt().toOffsetDateTime().plusMinutes(waitMinutes);
        OffsetDateTime arrives = boards.plusMinutes(rideMinutes);
        RouteLeg leg = new RouteLeg(LegMode.FERRY, "항구", "섬", q.origin(), q.destination(), boards, arrives,
                rideMinutes * 60, 12000, "추자 항로", "여객선", false);
        return RouteResult.found("otp-kr", List.of(new RouteItinerary(q.departAt().toOffsetDateTime(), arrives,
                (int) java.time.Duration.between(q.departAt().toOffsetDateTime(), arrives).toSeconds(), 0, List.of(leg),
                List.of(), new RouteSource("otp-kr", RouteBasis.UNVERIFIED_SCHEDULE, true, "KTDB", null, null))));
    }

    @Test
    void 배는_하루_몇_편이라_오래_기다려도_운행_끊김으로_보지_않고_택시로_바꾸지_않는다() {
        answer = q -> q.mode() == TravelMode.TRANSIT ? ferry(q, 150, 60) : taxi(q, 5, 9000);

        StepData step = stepOf(new TripRoutes(engine, clock).session("KR")
                .route(anyModeFrame(), DayBuilder.build(anyModeFrame(), List.of(sight(market)))).built(), market);

        assertThat(step.transportationMode()).isEqualTo("FERRY");
        assertThat(step.transportationDuration()).isEqualTo(210);
        assertThat(asked).noneMatch(q -> q.mode() == TravelMode.TAXI);
    }

    @Test
    void 바다_건너_엉터리로_빠른_택시_답은_대신하지_않고_그_시각_갈_수_없다고_표시한다() {
        answer = q -> q.mode() == TravelMode.TRANSIT ? RouteResult.of(RouteStatus.NO_CONNECTION, "otp-kr", "none")
                : taxi(q, 2, 4800);

        DayBuilder.Built built = new TripRoutes(engine, clock).session("KR")
                .route(anyModeFrame(), DayBuilder.build(anyModeFrame(), List.of(sight(market)))).built();

        assertThat(built.steps()).noneMatch(x -> "TAXI".equals(x.transportationMode()));
        assertThat(built.missed()).extracting(DayBuilder.Drop::reason).containsExactly(DayBuilder.NO_TRANSIT);
    }

    @Test
    void 저녁_식당_뒤_숙소_구간에_편이_없으면_관광지를_덜지_않고_충돌로_남긴다() {
        PlaceCandidate dinner = place("저녁 식당", "Dining and Drinking > Restaurant > Korean Restaurant", "MEAL",
                35.1700, 129.1300, null);
        answer = q -> {
            int at = q.departAt().getHour() * 60 + q.departAt().getMinute();
            boolean toHotel = q.destination().lat() == hotel.latitude().doubleValue();
            if (toHotel && at > 18 * 60) return RouteResult.of(RouteStatus.NO_CONNECTION, "otp-kr", "no itinerary");
            return bus(q, 5, 20, 5, null);
        };
        DayBuilder.Frame f = new DayBuilder.Frame(2, WEDNESDAY, 9 * 60, 21 * 60, 22 * 60, 19 * 60 + 30, 5 * 60 + 15,
                hotel, null, hotel, false, false, null, false, "transit", List.of(), List.of(), Integer.MAX_VALUE, 1.0,
                null, "KR", 0);
        List<DayBuilder.Stop> stops = List.of(new DayBuilder.Stop(museum, "sight", "morning", List.of(), false),
                new DayBuilder.Stop(market, "sight", "afternoon", List.of(), false),
                new DayBuilder.Stop(dinner, "meal", "dinner", List.of(), false));

        DayBuilder.Built built = new TripRoutes(engine, clock).session("KR").route(f, DayBuilder.build(f, stops))
                .built();

        assertThat(built.placed()).contains(museum, market, dinner);
        assertThat(built.drops()).noneMatch(d -> DayBuilder.NO_TRANSIT.equals(d.reason()));
        StepData lodging = built.steps().get(built.steps().size() - 1);
        assertThat(lodging.transportationRoute().unreachable()).isTrue();
        assertThat(TripPlanner.unreachableLegs(built.steps())).singleElement().asString().contains("대중교통 편이 없어요");
    }

    @Test
    void 갈_수_없다는_답은_물어_본_출발_시각_둘레에서만_쓴다() {
        DayBuilder.Frame f = frame();
        TransportRoute askedAtNine = new TransportRoute("UNAVAILABLE", null, "NO_CONNECTION", "otp-kr", null, null,
                null, "2027-05-19T09:00+09:00", null, null, null, List.of(), null, null, null, null, null, true);
        TransportLeg leg = new TransportLeg("BUS", 20, BigDecimal.ONE, BigDecimal.ZERO, askedAtNine);

        assertThat(f.unreachableAt(leg, 9 * 60 + 20)).isTrue();
        assertThat(f.unreachableAt(leg, 10 * 60)).isFalse();
        assertThat(f.unreachableAt(leg, 8 * 60 + 20)).isFalse();
    }

    @Test
    void 시간표로_확인한_허브_구간은_출발_여유를_두지_않고_추정_구간만_여유를_둔다() {
        TransportRoute timetable = new TransportRoute("GTFS_SCHEDULE", "GTFS_SCHEDULE", "FOUND", "otp-jp-kyushu", null,
                null, null, null, null, 5, 1, List.of(), null, null, null, null);
        TransportRoute road = new TransportRoute("ESTIMATED", "ROAD_NETWORK", "FOUND", "valhalla", null, null, null,
                null, null, null, 0, List.of(), null, null, null, null);

        assertThat(TripHubs.legSlack(248, timetable)).isZero();
        assertThat(TripHubs.legSlack(248, road)).isEqualTo(TripHubs.estimatedLegSlack(248)).isPositive();
        assertThat(TripHubs.legSlack(248, null)).isEqualTo(TripHubs.estimatedLegSlack(248));
        assertThat(TripHubs.latestLeaveOn(12 * 60, new TransportLeg("TRAIN", 248, BigDecimal.TEN, null, timetable)))
                .isEqualTo(12 * 60 - 248);
    }

    @Test
    void 출발_마감_전에_닿는_편으로_거리_추정에서_빠진_필수_방문을_유지한다() {
        PlaceCandidate airport = place("공항", "Travel and Transportation > Transport Hub > Airport", "TRANSIT",
                35.185, 128.930, null);
        var f = new DayBuilder.Frame(2, WEDNESDAY, 9 * 60, 11 * 60, 21 * 60, 19 * 60, 5 * 60,
                hotel, null, airport, true, true, null, false, "transit", List.of(), List.of(),
                4, 1.0, null, "KR", 12 * 60);
        var stops = List.of(new DayBuilder.Stop(museum, "sight", "morning", List.of(), true));
        answer = q -> q.arriveBy()
                ? bus(new RouteQuery(q.origin(), q.destination(), q.departAt().minusMinutes(38), q.mode()),
                        0, 30, 5, 1500)
                : RouteResult.of(RouteStatus.UNAVAILABLE, "otp-kr", "timeout");

        assertThat(DayBuilder.build(f, stops).placed()).doesNotContain(museum);
        var session = new TripRoutes(engine, clock).session("KR");
        var primed = session.withHubLegs(f, stops);
        long initialQueries = asked.stream().filter(RouteQuery::arriveBy).count();
        var repeated = session.withHubLegs(f, stops);
        assertThat(repeated.deadlineRoutes()).isEqualTo(primed.deadlineRoutes());
        assertThat(asked.stream().filter(RouteQuery::arriveBy).count()).isEqualTo(initialQueries);
        var built = session.route(primed, DayBuilder.build(primed, stops)).built();

        assertThat(built.placed()).containsExactly(museum);
        StepData departure = built.steps().getLast();
        assertThat(departure.startTime()).isEqualTo("11:57");
        assertThat(departure.transportationRoute().confidence()).isEqualTo("GTFS_SCHEDULE");
        assertThat(asked).anyMatch(q -> q.arriveBy() && q.departAt().getHour() == 12);
    }

    @Test
    void reusesTheVerifiedDeadlineRouteWhenTheActualDepartureMatches() {
        PlaceCandidate airport = place("공항", "Travel and Transportation > Transport Hub > Airport", "TRANSIT",
                35.185, 128.930, null);
        var f = new DayBuilder.Frame(2, WEDNESDAY, 9 * 60, 11 * 60, 21 * 60, 19 * 60, 5 * 60,
                hotel, null, airport, true, true, null, false, "transit", List.of(), List.of(),
                4, 1.0, null, "KR", 12 * 60);
        var stops = List.of(new DayBuilder.Stop(museum, "sight", "morning", List.of(), true));
        answer = q -> q.arriveBy()
                ? bus(new RouteQuery(q.origin(), q.destination(), q.departAt().minusMinutes(38), q.mode()),
                        0, 30, 5, 1500)
                : RouteResult.of(RouteStatus.UNAVAILABLE, "otp-kr", "unexpected forward query");
        var routes = new TripRoutes(engine, clock);
        try {
            var session = routes.session("KR");
            var primed = session.withHubLegs(f, stops);
            var known = primed.deadlineLeg(museum, airport);
            var hop = new DayBuilder.Hop(museum, airport, known.departureMinute(), known.leg(), -1);
            var built = new DayBuilder.Built(List.of(), List.of(), List.of(), List.of(), List.of(hop));
            int initial = asked.size();

            session.route(primed, built);

            assertThat(asked).hasSize(initial);
            assertThat(session.stats().summary()).containsEntry("deadlineReuses", 1L);
        } finally {
            routes.close();
        }
    }

    @Test
    void 데이터가_없는_지역은_거리_추정을_그대로_두고_추정이라고_적는다() {
        answer = q -> RouteResult.of(RouteStatus.NOT_COVERED, null, "no provider for area and mode");
        DayBuilder.Frame f = frame();
        DayBuilder.Built estimate = DayBuilder.build(f, List.of(sight(museum)));

        DayBuilder.Built built = new TripRoutes(engine, clock).session("KR").route(f, estimate).built();

        StepData step = stepOf(built, museum);
        assertThat(step.transportationDuration()).isEqualTo(stepOf(estimate, museum).transportationDuration());
        assertThat(step.startTime()).isEqualTo(stepOf(estimate, museum).startTime());
        assertThat(step.transportationRoute().status()).isEqualTo("NOT_COVERED");
        assertThat(step.transportationRoute().estimated()).isTrue();
    }

    @Test
    void 늦어진_도착으로_문_닫는_시각을_넘기면_그_장소를_빼고_이유를_남긴다() {
        PlaceCandidate shortHours = place("오전만 여는 전시관", "Arts and Entertainment > Museum", "SIGHT",
                35.1667, 129.1374, "수요일: 오전 9:00 ~ 오전 10:30");
        answer = q -> bus(q, 10, 40, 5, null);

        DayBuilder.Built built = routeDay(List.of(sight(shortHours))).built();

        assertThat(built.placed()).doesNotContain(shortHours);
        assertThat(built.missed()).extracting(d -> d.stop().place().name()).containsExactly("오전만 여는 전시관");
    }

    @Test
    void 같은_구간_같은_출발_시각은_일정_안에서_한_번만_묻는다() {
        answer = q -> bus(q, 5, 20, 5, null);
        TripRoutes.Session session = new TripRoutes(engine, clock).session("KR");
        DayBuilder.Frame f = frame();
        TripRoutes.Day first = session.route(f, DayBuilder.build(f, List.of(sight(museum))));
        int calls = asked.size();

        session.route(first.frame(), DayBuilder.build(first.frame(), first.built().stops(), true));

        assertThat(asked).hasSize(calls);
        assertThat((Long) session.stats().summary().get("memoHits")).isPositive();
    }

    @Test
    void 경로_엔진이_꺼져_있으면_거리_추정으로_지은_하루를_그대로_쓴다() {
        when(engine.enabled()).thenReturn(false);
        DayBuilder.Frame f = frame();
        DayBuilder.Built estimate = DayBuilder.build(f, List.of(sight(museum)));

        TripRoutes.Day day = new TripRoutes(engine, clock).session("KR").route(f, estimate);

        assertThat(day.built()).isSameAs(estimate);
        verify(engine, never()).route(any(RouteQuery.class), any(CallAllowance.class));
    }

    @Test
    void 경로_조회에_쓴_시간이_상한에_닿으면_남은_날은_묻지_않고_추정으로_둔다() {
        answer = q -> {
            now.set(now.get().plus(TripRoutes.TRIP_BUDGET).plusSeconds(1));
            return bus(q, 5, 20, 5, null);
        };
        TripRoutes.Session session = new TripRoutes(engine, clock).session("KR");
        DayBuilder.Frame f = frame();
        session.route(f, DayBuilder.build(f, List.of(sight(museum))));
        int calls = asked.size();

        DayBuilder.Built nextDay = session.route(f, DayBuilder.build(f, List.of(sight(market)))).built();

        assertThat(asked).hasSize(calls);
        assertThat(stepOf(nextDay, market).transportationRoute().note()).isEqualTo("trip route budget exceeded");
    }

    @Test
    void 편집에서_만료된_시간표나_읽을_수_없는_만료_시각은_재조회한다() {
        var router = new TripRoutes(engine, clock);
        try {
            var due = new TransportRoute("GTFS_SCHEDULE", "GTFS_SCHEDULE", "FOUND", "otp-kr", null, 1L, 2L,
                    null, null, null, null, List.of(), null, null, now.get().plusSeconds(30).toString(), null);
            var invalid = new TransportRoute("GTFS_SCHEDULE", "GTFS_SCHEDULE", "FOUND", "otp-kr", null, 1L, 2L,
                    null, null, null, null, List.of(), null, null, "invalid", null);

            assertThat(router.isRouteEvidenceOutdated(due)).isFalse();
            now.set(now.get().plusSeconds(30));
            assertThat(router.isRouteEvidenceOutdated(due)).isTrue();
            assertThat(router.isRouteEvidenceOutdated(invalid)).isTrue();
        } finally {
            router.close();
        }
    }

    @Test
    void 같은_구간을_다시_물어도_교체한_그래프의_응답만_재사용한다() {
        var active = new java.util.concurrent.atomic.AtomicReference<>("2026-11-27T18:01:47");
        when(engine.dataVersion("otp-kr")).thenAnswer(invocation -> active.get());
        answer = q -> bus(q, 1, 18, 1, 1500).withAttempts(List.of(
                new com.shg.trip.shgtrip.domain.routing.ProviderAttempt("otp-kr", RouteStatus.FOUND, null, false,
                        active.get())));
        var router = new TripRoutes(engine, clock);
        try {
            var session = router.session("KR");
            var estimate = new TransportLeg("BUS", 20, BigDecimal.ONE, null);
            var need = new TripRoutes.Need("transit", false, false, false);
            assertThat(session.legAt(WEDNESDAY, hotel, museum, 600, estimate, need).route().dataVersion())
                    .isEqualTo(active.get());
            active.set("replacement");
            assertThat(session.legAt(WEDNESDAY, hotel, museum, 600, estimate, need).route().dataVersion())
                    .isEqualTo("replacement");
            assertThat(asked).hasSize(2);
        } finally {
            router.close();
        }
    }

    @Test
    void 다일_일정과_다음날_편집이_해당_날의_경로와_필수_장소를_보존한다() {
        LocalDate next = WEDNESDAY.plusDays(1);
        PlaceCandidate lunch = place("점심", "Dining and Drinking > Restaurant > Korean Restaurant", "MEAL",
                35.1710, 129.1150, null);
        answer = q -> bus(q, 1, q.departAt().toLocalDate().equals(next) ? 18 : 8, 1, 1500);
        // 실제 TripRoutes의 일정 세션과 편집 세션을 한 여행의 이틀에 적용한다.
        var router = new TripRoutes(engine, clock);
        try {
            var session = router.session("KR", BigDecimal.valueOf(60000), 2, 1);
            for (LocalDate date : List.of(WEDNESDAY, next)) {
                int dayNumber = date.equals(next) ? 2 : 1;
                var frame = new DayBuilder.Frame(dayNumber, date, 9 * 60, 21 * 60, 22 * 60,
                        19 * 60 + 30, 5 * 60, hotel, null, hotel, false, false, null, false, "transit",
                        List.of(), List.of(), Integer.MAX_VALUE, 1.0, null, "KR", 0);
                var stops = List.of(new DayBuilder.Stop(museum, "sight", "morning", List.of(), true),
                        new DayBuilder.Stop(lunch, "meal", "lunch", List.of(), true));
                var built = session.route(frame, DayBuilder.build(frame, stops), stops).built();

                assertThat(built.placed()).contains(museum, lunch);
                assertThat(built.steps().getLast().place().name()).isEqualTo(hotel.name());
                assertThat(stepOf(built, museum).transportationRoute().departAt()).startsWith(date.toString());
            }
            var edited = router.editSession("KR").between(next, "10:00", hotel, museum,
                    new GeoUtils.TransportLeg("BUS", 20, BigDecimal.ONE, null), "BUS");
            assertThat(edited.route().departAt()).startsWith(next + "T10:00");
            assertThat(edited.durationMin()).isEqualTo(20);
            assertThat(asked.stream().map(q -> q.departAt().toLocalDate())).contains(WEDNESDAY, next);
        } finally {
            router.close();
        }
    }

    @Test
    void 장소를_고르는_시간은_조회_상한에_넣지_않는다() {
        answer = q -> bus(q, 5, 20, 5, null);
        TripRoutes.Session session = new TripRoutes(engine, clock).session("KR");
        now.set(now.get().plus(TripRoutes.TRIP_BUDGET).plusSeconds(1));
        DayBuilder.Frame f = frame();

        DayBuilder.Built built = session.route(f, DayBuilder.build(f, List.of(sight(museum)))).built();

        assertThat(asked).isNotEmpty();
        assertThat(stepOf(built, museum).transportationRoute().confidence()).isEqualTo("GTFS_SCHEDULE");
    }

    @Test
    void 도시_간_구간은_수단_이름을_두고_실제로_탄_수단은_근거에_둔다() {
        RouteQuery q = new RouteQuery(new GeoPoint(37.55, 126.97), new GeoPoint(35.11, 129.04),
                WEDNESDAY.atStartOfDay(SEOUL).plusHours(9), TravelMode.TRANSIT);
        RouteItinerary highwayBus = bus(q, 10, 260, 5, null).itineraries().get(0);

        assertThat(TripRoutes.modeOf("TRAIN", TravelMode.TRANSIT, highwayBus)).isEqualTo("TRAIN");
        assertThat(TripRoutes.modeOf("BUS", TravelMode.TRANSIT, highwayBus)).isEqualTo("BUS");
        assertThat(TripRoutes.modeOf("CAR", TravelMode.CAR, highwayBus)).as("차 경로에 낀 배").isEqualTo("CAR");
        assertThat(TripRoutes.travelMode("FLIGHT")).isEqualTo(TravelMode.TRANSIT);
        assertThat(TripRoutes.travelMode("DRIVE")).isEqualTo(TravelMode.CAR);
    }

    @Test
    void 항공과_선박은_등록된_장소로_조회하고_미확인_요금을_넣지_않는다() {
        when(engine.boardingRoute(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(RouteResult.of(RouteStatus.NOT_COVERED, null, "no reviewed boarding route"));
        var routes = new TripRoutes(engine, clock);
        try {
            for (String mode : List.of("FLIGHT", "FERRY")) {
                var estimate = new TransportLeg(mode, 70, BigDecimal.TEN, BigDecimal.TEN);
                var result = routes.session("KR").legAt(WEDNESDAY, hotel, market, 600, estimate, TripRoutes.Need.FIXED);
                assertThat(result.mode()).isEqualTo(mode);
                assertThat(result.route().status()).isEqualTo("NOT_COVERED");
                assertThat(result.route().fare().basis()).isEqualTo(TransportRoute.Fare.UNKNOWN);
                assertThat(result.cost()).isNull();
                verify(engine).boardingRoute(any(), any(), org.mockito.ArgumentMatchers.eq(hotel.placeId()),
                        org.mockito.ArgumentMatchers.eq(market.placeId()), any(),
                        org.mockito.ArgumentMatchers.eq("FLIGHT".equals(mode) ? LegMode.AIR : LegMode.FERRY), any());
            }
            assertThat(asked).isEmpty();
        } finally {
            routes.close();
        }
    }

    private static RouteResult taxiTable(RouteQuery q, int minutes, Integer fareWon) {
        OffsetDateTime at = q.departAt().toOffsetDateTime();
        RouteLeg leg = new RouteLeg(LegMode.TAXI, null, null, q.origin(), q.destination(), at, at.plusMinutes(minutes),
                minutes * 60, 9000, null, null, false);
        List<Fare> fares = fareWon == null ? List.of()
                : List.of(new Fare(BigDecimal.valueOf(fareWon), "KRW", Fare.Kind.TAXI_TABLE));
        return RouteResult.found("valhalla", List.of(new RouteItinerary(at, at.plusMinutes(minutes), minutes * 60, 0,
                List.of(leg), fares, new RouteSource("valhalla", RouteBasis.ROAD_NETWORK, false, "OSM", null, null))));
    }

    private StepData marketStep(Integer partySize, BigDecimal dayBudget) {
        DayBuilder.Frame any = anyModeFrame();
        return stepOf(new TripRoutes(engine, clock).session("KR", dayBudget, 1, partySize)
                .route(any, DayBuilder.build(any, List.of(sight(market)))).built(), market);
    }

    @Test
    void 택시가_더_드는_금액은_일행_전체로_잰다() {
        answer = q -> q.mode() == TravelMode.TRANSIT ? bus(q, 40, 70, 10, 1500) : taxiTable(q, 25, 18000);

        assertThat(marketStep(1, BigDecimal.valueOf(100_000)).transportationMode())
                .as("혼자면 택시가 16,500원 더 들어 하루 몫 15,000원을 넘는다").isEqualTo("BUS");
        assertThat(marketStep(4, BigDecimal.valueOf(100_000)).transportationMode())
                .as("넷이면 택시 한 대 18,000원과 버스 6,000원의 차가 12,000원이다").isEqualTo("TAXI");
    }

    @Test
    void 예산이_있는데_택시_요금을_모르면_택시로_바꾸지_않는다() {
        answer = q -> q.mode() == TravelMode.TRANSIT ? bus(q, 40, 70, 10, 1500) : taxiTable(q, 25, null);

        assertThat(marketStep(2, BigDecimal.valueOf(500_000)).transportationMode()).isEqualTo("BUS");
        assertThat(marketStep(2, null).transportationMode()).as("예산을 모르면 시간으로만 견준다").isEqualTo("TAXI");
    }

    @Test
    void 요금_데이터가_없는_대중교통_구간은_금액을_지어내지_않고_모름으로_둔다() {
        answer = q -> bus(q, 5, 20, 5, null);

        StepData step = stepOf(routeDay(List.of(sight(museum))).built(), museum);

        assertThat(step.transportationCost()).isNull();
        assertThat(step.transportationRoute().fare().basis()).isEqualTo(TransportRoute.Fare.UNKNOWN);
        assertThat(step.transportationRoute().fare().known()).isFalse();
        assertThat(step.transportationRoute().confidence()).as("경로 근거는 요금과 따로다").isEqualTo("GTFS_SCHEDULE");
    }

    @Test
    void 심야_택시는_요금표에_할증이_없어_추정으로_낮추고_빠진_항목을_적는다() {
        answer = q -> q.mode() == TravelMode.TRANSIT
                ? RouteResult.of(RouteStatus.NO_CONNECTION, "otp-kr", "after last bus") : taxiTable(q, 20, 12000);
        TransportLeg estimate = new TransportLeg("BUS", 45, BigDecimal.valueOf(13), BigDecimal.valueOf(1500));

        TransportLeg late = new TripRoutes(engine, clock).session("KR").legAt(WEDNESDAY, hotel, market, 23 * 60,
                estimate, new TripRoutes.Need("any", false, false, true));

        assertThat(late.mode()).isEqualTo("TAXI");
        TransportRoute.Fare fare = late.route().fare();
        assertThat(fare.basis()).isEqualTo("ESTIMATED");
        assertThat(fare.per()).isEqualTo(TransportRoute.Fare.VEHICLE);
        assertThat(fare.excludes()).contains("NIGHT_SURCHARGE", "TIME_CHARGE", "TOLL");
        assertThat(late.cost()).isEqualByComparingTo("12000");
    }

    @Test
    void 대중교통_접근에_긴_걷기가_필요하면_해당_시간과_구간을_보존한다() {
        answer = q -> {
            OffsetDateTime at = q.departAt().toOffsetDateTime();
            List<RouteLeg> legs = List.of(
                    new RouteLeg(LegMode.RAIL, "가", "나", q.origin(), q.destination(), at.plusMinutes(10),
                            at.plusMinutes(40), 1800, 30000, "1", "철도", false),
                    new RouteLeg(LegMode.WALK, "나", null, q.destination(), q.destination(), at.plusMinutes(40),
                            at.plusMinutes(100), 3600, 4500, null, null, false));
            return RouteResult.found("otp-kr", List.of(new RouteItinerary(at, at.plusMinutes(100), 6000, 0, legs,
                    List.of(), new RouteSource("otp-kr", RouteBasis.GTFS_SCHEDULE, false, "t", null, null))));
        };
        TransportLeg estimate = new TransportLeg("BUS", 40, BigDecimal.valueOf(13), BigDecimal.valueOf(1500));

        TransportLeg leg = new TripRoutes(engine, clock).session("KR").legAt(WEDNESDAY, hotel, market, 10 * 60,
                estimate, new TripRoutes.Need("transit", false, false, true));

        assertThat(leg.durationMin()).isEqualTo(100);
        assertThat(leg.route().basis()).isEqualTo("GTFS_SCHEDULE");
        assertThat(leg.route().legs()).anyMatch(part -> "WALK".equals(part.mode()) && part.minutes() == 60);
    }

    @Test
    void 긴_걷기_없이_두_배_남짓_걸리는_지방_버스는_그대로_쓴다() {
        TransportRoute route = new TransportRoute("ESTIMATED", "UNVERIFIED_SCHEDULE", "FOUND", "otp-kr", null, null,
                null, null, null, 40, 1, List.of(new TransportRoute.Leg("WALK", null, null, null, null, null, null, 8),
                new TransportRoute.Leg("BUS", "1", null, null, null, null, null, 50)), null, null, null, null);
        TransportLeg rural = new TransportLeg("BUS", 98, BigDecimal.TEN, null, route);
        TransportLeg estimate = new TransportLeg("CAR", 35, BigDecimal.TEN, null);

        assertThat(TripRoutes.Session.substantialDetour(rural, estimate)).isFalse();
        assertThat(TripRoutes.Session.substantialDetour(new TransportLeg("BUS", 110, BigDecimal.TEN, null, route),
                estimate)).isTrue();
    }

    @Test
    void 하루_시각을_정하는_숙소_구간과_요청_장소_구간을_먼저_묻는다() {
        DayBuilder.Frame f = new DayBuilder.Frame(2, WEDNESDAY, 9 * 60, 21 * 60, 22 * 60, 19 * 60 + 30, 5 * 60 + 15,
                hotel, null, hotel, false, false, null, false, "transit", List.of(), List.of(), Integer.MAX_VALUE, 1.0,
                null, "KR", 0);
        DayBuilder.Built built = DayBuilder.build(f, List.of(
                new DayBuilder.Stop(museum, "sight", "morning", List.of(), false), sight(market)));

        List<Integer> ranks = built.hops().stream().map(h -> TripRoutes.Session.rank(f, built, h)).toList();
        java.util.Map<String, Integer> byTarget = new java.util.HashMap<>();
        for (int i = 0; i < built.hops().size(); i++) byTarget.put(built.hops().get(i).to().name(), ranks.get(i));

        assertThat(byTarget).containsEntry(hotel.name(), 0).containsEntry(market.name(), 1)
                .containsEntry(museum.name(), 2);
    }

    @Test
    void 이어_붙인_경로는_토막마다_온_승차권을_모두_더한다() {
        answer = q -> {
            OffsetDateTime at = q.departAt().toOffsetDateTime();
            List<RouteLeg> legs = List.of(new RouteLeg(LegMode.BUS, "가", "나", q.origin(), q.destination(),
                    at.plusMinutes(5), at.plusMinutes(20), 900, 4000, "1", "버스", false),
                    new RouteLeg(LegMode.RAIL, "나", "다", q.origin(), q.destination(), at.plusMinutes(25),
                            at.plusMinutes(45), 1200, 9000, "2", "철도", false));
            return RouteResult.found("otp-jp", List.of(new RouteItinerary(at, at.plusMinutes(45), 2700, 1, legs,
                    List.of(new Fare(BigDecimal.valueOf(230), "JPY", Fare.Kind.TICKET),
                            new Fare(BigDecimal.valueOf(330), "JPY", Fare.Kind.TICKET)),
                    new RouteSource("otp-jp", RouteBasis.GTFS_SCHEDULE, false, "t", null, null))));
        };
        TransportLeg estimate = new TransportLeg("BUS", 40, BigDecimal.valueOf(13), BigDecimal.valueOf(1500));

        TransportLeg leg = new TripRoutes(engine, clock).session("KR").legAt(WEDNESDAY, hotel, market, 10 * 60,
                estimate, new TripRoutes.Need("transit", false, false, true));

        assertThat(leg.route().fare().amount()).isEqualByComparingTo("560");
        assertThat(leg.route().fare().currency()).isEqualTo("JPY");
    }

    @Test
    void 사용자별_편집_경로_한도를_넘으면_묻지_않는다() {
        var counters = org.mockito.Mockito.mock(com.shg.trip.shgtrip.domain.routing.ProviderCallBudget.class);
        when(counters.tryAcquireQuietly(org.mockito.ArgumentMatchers.eq("edit-routes-user:7"),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(), any()))
                .thenReturn(true, false);
        TripRoutes routes = new TripRoutes(engine, clock, counters);

        assertThat(routes.editRoutingAllowed(7L)).isTrue();
        assertThat(routes.editRoutingAllowed(7L)).isFalse();
        when(engine.enabled()).thenReturn(false);
        assertThat(routes.editRoutingAllowed(8L)).as("엔진이 꺼져 있으면 묻지 않는다").isFalse();
    }

    @Test
    void 받지_못한_답은_기억하지_않아_같은_구간을_다음에_다시_묻는다() {
        java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
        answer = q -> n.getAndIncrement() == 0
                ? RouteResult.of(RouteStatus.UNAVAILABLE, "otp-kr", "route deadline exceeded")
                : bus(q, 5, 20, 5, null);
        TransportLeg estimate = new TransportLeg("BUS", 40, BigDecimal.valueOf(13), BigDecimal.valueOf(1500));
        TripRoutes.Session session = new TripRoutes(engine, clock).session("KR");

        TransportLeg first = session.legAt(WEDNESDAY, hotel, market, 10 * 60, estimate, new TripRoutes.Need("transit", false, false, true));
        TransportLeg again = session.legAt(WEDNESDAY, hotel, market, 10 * 60, estimate, new TripRoutes.Need("transit", false, false, true));

        assertThat(first.route().status()).isEqualTo("UNAVAILABLE");
        assertThat(again.route().status()).isEqualTo("FOUND");
        assertThat(asked).hasSize(2);
    }

    private final PlaceCandidate pier = place("영도 선착장", "Retail > Market", "SIGHT", 35.1000, 129.0300, null);
    private final PlaceCandidate nearPier = place("영도 카페", "Retail > Market", "SIGHT", 35.1080, 129.0300, null);
    private final PlaceCandidate farFromPier = place("남포동", "Retail > Market", "SIGHT", 35.1250, 129.0300, null);

    private static RouteResult taxiWithoutFare(RouteQuery q, int minutes) {
        OffsetDateTime at = q.departAt().toOffsetDateTime();
        RouteLeg leg = new RouteLeg(LegMode.TAXI, null, null, q.origin(), q.destination(), at, at.plusMinutes(minutes),
                minutes * 60, 2800, null, null, false);
        return RouteResult.found("valhalla", List.of(new RouteItinerary(at, at.plusMinutes(minutes), minutes * 60, 0,
                List.of(leg), List.of(), new RouteSource("valhalla", RouteBasis.ROAD_NETWORK, false, "OSM", null, null))));
    }

    @Test
    void 수단을_정하지_않은_혼자_여행은_택시로_잡은_가까운_구간도_대중교통이_나으면_대중교통이다() {
        answer = q -> q.mode() == TravelMode.TRANSIT ? bus(q, 3, 10, 3, 1500) : taxi(q, 14, 9000);
        TransportLeg estimate = new TransportLeg("TAXI", 14, BigDecimal.valueOf(3.0), BigDecimal.valueOf(9000));

        TransportLeg leg = new TripRoutes(engine, clock).session("KR").legAt(WEDNESDAY, pier, farFromPier, 10 * 60,
                estimate, new TripRoutes.Need("any", false, false, true));

        assertThat(leg.mode()).isEqualTo("BUS");
        assertThat(leg.route().choice().alternatives()).extracting(TransportRoute.Option::mode).containsExactly("TAXI");
        assertThat(asked).extracting(RouteQuery::mode).doesNotContain(TravelMode.WALK);
    }

    @Test
    void 대중교통_여행도_가까운_구간은_기다리고_내는_대중교통보다_걷는다() {
        answer = q -> q.mode() == TravelMode.WALK ? walk(q, 11) : bus(q, 8, 4, 2, 1500);
        TransportLeg estimate = new TransportLeg("BUS", 14, BigDecimal.valueOf(1.1), BigDecimal.valueOf(1500));

        TransportLeg leg = new TripRoutes(engine, clock).session("KR").legAt(WEDNESDAY, pier, nearPier, 10 * 60,
                estimate, new TripRoutes.Need("transit", false, false, true));

        assertThat(leg.mode()).isEqualTo("WALK");
        assertThat(leg.route().choice().reason()).contains("SHORT_WALK");
        assertThat(asked).extracting(RouteQuery::mode).doesNotContain(TravelMode.TAXI);
    }

    @Test
    void 자동차_여행은_다른_수단과_견주지_않는다() {
        answer = q -> taxi(q, 6, 5000);
        TransportLeg estimate = new TransportLeg("CAR", 6, BigDecimal.valueOf(1.1), BigDecimal.valueOf(330));

        TransportLeg leg = new TripRoutes(engine, clock).session("KR").legAt(WEDNESDAY, pier, nearPier, 10 * 60,
                estimate, new TripRoutes.Need("car", false, false, true));

        assertThat(leg.mode()).isEqualTo("CAR");
        assertThat(leg.route().choice()).isNull();
        assertThat(asked).extracting(RouteQuery::mode).containsOnly(TravelMode.CAR);
    }

    @Test
    void 예산이_있는데_택시_요금을_모르면_택시로_잡은_구간도_대중교통으로_간다() {
        answer = q -> q.mode() == TravelMode.TRANSIT ? bus(q, 5, 15, 3, 1500) : taxiWithoutFare(q, 12);
        TransportLeg estimate = new TransportLeg("TAXI", 12, BigDecimal.valueOf(3.0), BigDecimal.valueOf(9000));

        TransportLeg leg = new TripRoutes(engine, clock).session("KR", BigDecimal.valueOf(300_000), 1, 2)
                .legAt(WEDNESDAY, pier, farFromPier, 10 * 60, estimate, new TripRoutes.Need("any", false, false, true));

        assertThat(leg.mode()).isEqualTo("BUS");
        assertThat(leg.route().choice().alternatives()).singleElement()
                .satisfies(o -> assertThat(o.why()).isEqualTo("FARE_UNKNOWN"));
    }

    @Test
    void 택시를_물을지_미리_볼_때는_시외_구간을_시내_속도로_잡지_않는다() {
        TransportLeg far = TripRoutes.Session.screeningTaxi(new TransportLeg("BUS", 111, BigDecimal.valueOf(45), null));
        TransportLeg near = TripRoutes.Session.screeningTaxi(new TransportLeg("BUS", 20, BigDecimal.valueOf(2), null));

        assertThat(far.durationMin()).isEqualTo(57);
        assertThat(near.durationMin()).isEqualTo(6);
        assertThat(far.cost()).isEqualByComparingTo(DayBuilder.taxiLeg(BigDecimal.valueOf(45)).cost());
    }

    @Test
    void 병행_조회_뒤_다음날에_남길_시간을_시내_요청에_다시_배분하지_않는다() {
        var lunch = place("점심", "Dining and Drinking > Restaurant > Korean Restaurant", "MEAL",
                35.1710, 129.1150, null);
        var next = place("다음 숙소", "Travel and Transportation > Lodging > Hotel", null, 35.87, 128.60, null);
        var f = new DayBuilder.Frame(1, WEDNESDAY, 9 * 60, 21 * 60, 22 * 60, 19 * 60 + 30, 5 * 60 + 15,
                hotel, null, next, false, false, null, false, "transit", List.of(), List.of(), Integer.MAX_VALUE,
                1.0, new TransportLeg("TRAIN", 80, BigDecimal.valueOf(100), null), "KR", 0);
        var day = DayBuilder.build(f, List.of(new DayBuilder.Stop(lunch, "meal", "lunch", List.of(), true),
                new DayBuilder.Stop(museum, "sight", "afternoon", List.of(), true),
                new DayBuilder.Stop(market, "sight", "afternoon", List.of(), true)), true);
        assertThat(day.hops()).hasSize(4);
        var first = day.hops().getFirst();
        assertThat(ScheduleTimes.toMinutesOrZero(stepOf(day, lunch).startTime()))
                .isGreaterThan(first.departMin() + first.leg().durationMin());
        var start = now.get();
        var routes = new TripRoutes(engine, clock);
        var firstStarted = new CountDownLatch(1);
        var overlap = new AtomicBoolean();
        try {
            var session = routes.resumeSession("KR", null, 2, 1, 12_500);
            answer = q -> {
                double lat = q.destination().lat();
                if (lat == market.latitude().doubleValue()) {
                    now.set(start.plusMillis(2_500));
                    return bus(q, 0, day.hops().get(2).leg().durationMin(), 0, null);
                }
                if (lat == lunch.latitude().doubleValue()) {
                    firstStarted.countDown();
                    return bus(q, 0, first.leg().durationMin(), 0, null);
                }
                if (lat == next.latitude().doubleValue()) {
                    try {
                        overlap.set(firstStarted.await(2, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                    now.set(start.plusMillis(10_040));
                    var at = q.departAt().toOffsetDateTime();
                    var rail = new RouteLeg(LegMode.RAIL, "가", "나", q.origin(), q.destination(), at, at.plusMinutes(80),
                            4800, 100000, "R", "철도", false);
                    return RouteResult.found("otp", List.of(new RouteItinerary(at, at.plusMinutes(80), 4800, 0,
                            List.of(rail), List.of(), new RouteSource("otp", RouteBasis.GTFS_SCHEDULE, false, "t", null, null))));
                }
                return bus(q, 0, day.hops().get(1).leg().durationMin(), 0, null);
            };
            var result = session.route(f, day).built();
            var queries = org.mockito.ArgumentCaptor.forClass(RouteQuery.class);
            var calls = org.mockito.ArgumentCaptor.forClass(CallAllowance.class);
            verify(engine, org.mockito.Mockito.atLeast(1)).route(queries.capture(), calls.capture());
            var railDeadlines = new ArrayList<Instant>();
            var deadlines = new ArrayList<Instant>();
            for (int i = 0; i < queries.getAllValues().size(); i++) {
                double lat = queries.getAllValues().get(i).destination().lat();
                if (lat == next.latitude().doubleValue()) {
                    railDeadlines.add(calls.getAllValues().get(i).deadline());
                }
                if (lat == museum.latitude().doubleValue()) {
                    deadlines.add(calls.getAllValues().get(i).deadline());
                }
            }
            assertThat(overlap).isTrue();
            assertThat(result.steps().getLast().transportationRoute().basis()).isEqualTo("GTFS_SCHEDULE");
            assertThat(railDeadlines).containsExactly(start.plusMillis(10_500));
            assertThat(deadlines).as("병행 조회 다음에 시내 요청의 기한을 다시 연장하지 않는다")
                    .containsExactlyElementsOf(railDeadlines);
        } finally {
            routes.close();
        }
    }

    @Test
    void 시내_재조회_장애에도_이전_도보의_경로선을_유지한다() { checkRetimedWalk(true); }
    @Test
    void 시내_재조회에_성공하면_새_경로선을_우선한다() { checkRetimedWalk(false); }

    private void checkRetimedWalk(boolean fail) {
        var near = place("가상 전시관", "Arts and Entertainment > Museum",
                "SIGHT", 35.1607, 129.1604, null);
        var f = frame();
        var draft = DayBuilder.build(f, List.of(sight(near), sight(museum)));
        var first = draft.hops().get(0);
        var second = draft.hops().get(1);
        assertThat(first.leg().mode()).isEqualTo("WALK");
        assertThat(second.leg().mode()).isEqualTo("BUS");
        assertThat(first.leg().durationMin()).isNotEqualTo(14);
        var times = new java.util.concurrent.CopyOnWriteArrayList<OffsetDateTime>();
        String oldLine = "wf`abA_lijuF?n|k@_vJ?";
        String newLine = "wf`abA_lijuF_vJ??n|k@";
        when(engine.dataVersion("valhalla")).thenReturn("v233");
        answer = q -> {
            if (q.mode() == TravelMode.WALK &&
                    q.destination().equals(new GeoPoint(35.1607, 129.1604)))
                return walk(q, 14);
            if (q.mode() != TravelMode.TRANSIT ||
                    !q.origin().equals(new GeoPoint(35.1607, 129.1604)) ||
                    !q.destination().equals(new GeoPoint(35.1667, 129.1374)))
                return bus(q, 3, 18, 2, null);
            var at = q.departAt().toOffsetDateTime();
            times.add(at);
            boolean retry = times.size() > 1;
            if (retry && fail)
                return RouteResult.of(RouteStatus.UNAVAILABLE, "valhalla", "retry failed")
                        .withAttempts(List.of(new ProviderAttempt("valhalla", RouteStatus.UNAVAILABLE, "retry failed",
                                false, "v233", ProviderAttempt.Origin.CALLED)));
            int sec = retry ? 2220 : 2100;
            var leg = new RouteLeg(LegMode.WALK, null, null, q.origin(), q.destination(),
                    at, at.plusSeconds(sec), sec, retry ? 2840 : 2770, null, null,
                    false, false, null, null, null, retry ? newLine : oldLine);
            var src = new RouteSource("valhalla", RouteBasis.ROAD_NETWORK, false,
                    "OSM", null, null);
            return RouteResult.found("valhalla", List.of(new RouteItinerary(
                    at, at.plusSeconds(sec), sec, 0, List.of(leg), List.of(), src)))
                    .withAttempts(List.of(new com.shg.trip.shgtrip.domain.routing.ProviderAttempt(
                            "valhalla", RouteStatus.FOUND, null, false, "v233")));
        };
        var routes = new TripRoutes(engine, clock);
        try {
            var built = routes.session("KR").route(f, draft).built();
            var s = stepOf(built, museum);
            var r = s.transportationRoute();
            assertThat(stepOf(built, near).transportationDuration()).isEqualTo(14);
            assertThat(times).hasSize(2);
            assertThat(times.get(0).toLocalTime().toSecondOfDay() / 60).isEqualTo(second.departMin());
            assertThat(times.get(1)).isAfter(times.get(0));
            assertThat(times.get(1).toLocalTime().toString()).isEqualTo(stepOf(built, near).endTime());
            assertThat(s.transportationMode()).isEqualTo("WALK");
            assertThat(asked).hasSize(3);
            assertThat(r.status()).isEqualTo("FOUND");
            assertThat(r.confidence()).isEqualTo("ESTIMATED");
            if (fail) assertThat(r.note()).contains("recheck unavailable");
            assertThat(r.legs().getFirst().departAt()).isEqualTo(r.departAt());
            assertThat(r.legs().getFirst().arriveAt()).isEqualTo(r.arriveAt());
            assertThat(s.startTime()).isEqualTo(fail ? "11:19" : "11:21");
            assertThat(r.basis()).isEqualTo("ROAD_NETWORK");
            assertThat(r.dataVersion()).isEqualTo("v233");
            assertThat(OffsetDateTime.parse(r.departAt())).isEqualTo(times.get(1));
            assertThat(s.transportationDistance()).isEqualByComparingTo(fail ? "2.77" : "2.84");
            assertThat(r.legs().getFirst().durationSeconds()).isEqualTo(fail ? 2100 : 2220);
            assertThat(r.legs().getFirst().polyline6()).isEqualTo(fail ? oldLine : newLine);
        } finally {
            routes.close();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "NO_CONNECTION", "NOT_COVERED", "version", "expired", "live", "initial", "seconds", "missingVersion", "noShape",
            "differentProvider", "unissued"
    })
    void 시내_재조회에서_다른_판이나_불완전한_도보를_쓰지_않는다(String reason) {
        var near = place("가상 전시관", "Arts and Entertainment > Museum",
                "SIGHT", 35.1607, 129.1604, null);
        var f = frame();
        var draft = DayBuilder.build(f, List.of(sight(near), sight(museum)));
        var times = new java.util.concurrent.CopyOnWriteArrayList<OffsetDateTime>();
        when(engine.dataVersion("valhalla")).thenAnswer(i ->
                reason.equals("version") && times.size() > 1 ? "v234" : "v233");
        answer = q -> {
            if (q.mode() == TravelMode.WALK) return walk(q, 14);
            var at = q.departAt().toOffsetDateTime();
            times.add(at);
            if (times.size() > 1 || reason.equals("initial")) {
                var status = switch (reason) {
                    case "NO_CONNECTION" -> RouteStatus.NO_CONNECTION;
                    case "NOT_COVERED" -> RouteStatus.NOT_COVERED;
                    default -> RouteStatus.UNAVAILABLE;
                };
                String provider = switch (reason) {
                    case "differentProvider" -> "other";
                    case "unissued" -> null;
                    default -> "valhalla";
                };
                var result = RouteResult.of(status, provider, reason);
                if (provider == null || status != RouteStatus.UNAVAILABLE) return result;
                return result.withAttempts(List.of(new ProviderAttempt(provider, status, reason,
                        false, "v233", ProviderAttempt.Origin.CALLED)));
            }
            var leg = new RouteLeg(LegMode.WALK, null, null, q.origin(), q.destination(), at,
                    at.plusMinutes(35), reason.equals("seconds") ? 1800 : 2100, 2770,
                    null, null, reason.equals("live"), false, null, null, null,
                    reason.equals("noShape") ? null : "wf`abA_lijuF?n|k@_vJ?");
            var src = new RouteSource("valhalla", RouteBasis.ROAD_NETWORK, false, "OSM", null,
                    reason.equals("expired") ? clock.instant().minusSeconds(1) : null);
            return RouteResult.found("valhalla", List.of(new RouteItinerary(
                    at, at.plusMinutes(35), 2100, 0, List.of(leg), List.of(), src)))
                    .withAttempts(List.of(new com.shg.trip.shgtrip.domain.routing.ProviderAttempt(
                            "valhalla", RouteStatus.FOUND, null, false, reason.equals("missingVersion") ? null : "v233")));
        };
        var routes = new TripRoutes(engine, clock);
        try {
            var built = routes.session("KR").route(f, draft).built();
            assertThat(times).hasSize(2);
            assertThat(times.get(1)).isAfter(times.get(0));
            assertThat(asked).extracting(RouteQuery::mode)
                    .containsExactlyInAnyOrder(TravelMode.WALK, TravelMode.TRANSIT, TravelMode.TRANSIT);
            if (reason.equals("NO_CONNECTION")) {
                assertThat(built.missed()).extracting(DayBuilder.Drop::reason).containsExactly(DayBuilder.NO_TRANSIT);
            } else {
                var s = stepOf(built, museum);
                assertThat(s.transportationMode()).isEqualTo("BUS");
                assertThat(s.transportationRoute().status())
                        .isEqualTo(reason.equals("NOT_COVERED") ? "NOT_COVERED" : "UNAVAILABLE");
            }
        } finally {
            routes.close();
        }
    }
}
