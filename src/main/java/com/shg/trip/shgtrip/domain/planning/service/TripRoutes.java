package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.planning.dto.PlaceCandidate;
import com.shg.trip.shgtrip.domain.planning.dto.StepData;
import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import com.shg.trip.shgtrip.domain.routing.CallAllowance;
import com.shg.trip.shgtrip.domain.routing.Fare;
import com.shg.trip.shgtrip.domain.routing.GeoPoint;
import com.shg.trip.shgtrip.domain.routing.JourneyConstraints;
import com.shg.trip.shgtrip.domain.routing.LegMode;
import com.shg.trip.shgtrip.domain.routing.ProviderAttempt;
import com.shg.trip.shgtrip.domain.routing.RouteBasis;
import com.shg.trip.shgtrip.domain.routing.RouteConfidence;
import com.shg.trip.shgtrip.domain.routing.RouteEngine;
import com.shg.trip.shgtrip.domain.routing.RouteItinerary;
import com.shg.trip.shgtrip.domain.routing.RouteLeg;
import com.shg.trip.shgtrip.domain.routing.RouteQuery;
import com.shg.trip.shgtrip.domain.routing.RouteResult;
import com.shg.trip.shgtrip.domain.routing.RouteSource;
import com.shg.trip.shgtrip.domain.routing.RouteStatus;
import com.shg.trip.shgtrip.domain.routing.TravelMode;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * 일정에 들어간 이동만 경로 엔진에 묻고, 받은 이동 시간으로 그날 시각을 다시 맞춘다. 후보를 고르는 단계는 거리 추정을
 * 그대로 쓴다. 경로를 받지 못한 구간은 추정으로 두고 추정이라고 남긴다. 조회 실패는 방문할 수 없다는 뜻이 아니다.
 */
@Slf4j
@Component
public class TripRoutes {

    /** 일정 하나가 경로 조회에 쓰는 시간 상한. 넘으면 남은 구간은 거리 추정으로 둔다. */
    static final Duration TRIP_BUDGET = Duration.ofSeconds(20);
    /** 편집 한 번이 경로 조회에 쓰는 시간 상한. 사용자가 응답을 기다리는 동안 묻는다. */
    @org.springframework.beans.factory.annotation.Value("${routing.edit-time-budget:4s}")
    private Duration editBudget = Duration.ofSeconds(4);
    /** 일정 하나가 부르는 외부 API 수. 자체 서버(OTP·Valhalla)와 캐시 적중은 세지 않는다. */
    static final int EXTERNAL_CALLS = 12;
    /** 편집 한 번(바뀐 앞뒤 구간과 택시 견주기)이 부르는 외부 API 수. 미리보기는 사용자가 거듭 누른다. */
    static final int EDIT_EXTERNAL_CALLS = 4;
    /** 시각을 다시 맞추고 다시 묻는 횟수 상한. 대개 두 번째에 이동 시간이 더 바뀌지 않는다. */
    static final int MAX_ROUNDS = 3;
    private static final int MAX_DEPARTURE_ORIGINS = 4;
    private static final int LONG_ARRIVAL_LEG_MINUTES = 45;
    /** 택시가 대중교통보다 더 드는 금액(일행 전체)이 여행 하루 예산의 이 몫을 넘으면 택시로 가지 않는다. */
    static final double TAXI_DAY_BUDGET_SHARE = 0.15;
    /** 택시 한 대에 타는 여행자 수(중형 승용 정원). */
    static final int TAXI_SEATS = 4;
    /** 렌터카·자가용 한 대에 타는 여행자 수. */
    static final int CAR_SEATS = 5;
    /** 택시 심야 할증이 붙는 현지 시각. 요금표에 할증이 없어 이 시각 택시 요금은 추정으로 낮춘다. */
    static final int NIGHT_FARE_FROM_MIN = 22 * 60;
    static final int NIGHT_FARE_UNTIL_MIN = 5 * 60;
    /** 대중교통으로 물었는데 걷기만 이보다 오래 나오면 이을 탈 것을 못 찾은 것이다(밤늦은 도착이거나 노선 데이터 공백). */
    static final int WALK_ONLY_MAX_MINUTES = 45;
    /** 이 직선거리(km) 안이면 대중교통 경로를 걷기와 견준다. 도보 추정이 대중교통을 고르는 1km 경계보다 조금 넓다. */
    static final double WALK_CANDIDATE_KM = 1.6;
    /** 택시를 물을지 미리 볼 때 쓰는 도로 평균 속도(km/h)와 출발 전 시간(분). 시외 간선 속도라 이길 택시를 놓치지 않는다. */
    static final double SCREENING_TAXI_KMH = 50;
    static final int SCREENING_TAXI_START_MINUTES = 3;
    /** 거리 추정과 시간표가 크게 어긋난 구간은 진단에 남긴다. 배차·환승 대기도 일정의 일부다. */
    static final int DETOUR_FACTOR = 3;
    static final int DETOUR_MIN_EXTRA_MINUTES = 60;
    /** 직선거리로 이보다 빠른 도로 경로는 끝점이 엉뚱한 도로로 붙은 답이다(섬 좌표가 바다 건너 도로에 붙는 경우). */
    static final double MAX_ROAD_KMH = 150;
    /** 끝점을 정류장으로 옮긴 간격은 소요 시간에 없어서 걷는 시간으로 더한다(m/분). */
    static final double GAP_WALK_METERS_PER_MINUTE = 70;
    private static final int NOTE_MAX = 200;
    private static final String BUDGET_EXCEEDED = "trip route budget exceeded";
    /** 요금을 차 한 대마다 내는 수단. */

    /**
     * 사용자 한 명이 편집·미리보기로 경로를 묻는 횟수 한도. 미리보기는 일정을 바꾸지 않아 거듭 눌러도 일정 한도에 걸리지
     * 않으므로 사용자마다 따로 센다. 넘으면 그 편집은 거리 추정으로 둔다.
     */
    static final int EDIT_ROUTES_PER_MINUTE = 10;
    static final int EDIT_ROUTES_PER_DAY = 200;
    private static final String EDIT_COUNTER = "edit-routes-user:";

    private final RouteEngine engine;
    private final Clock clock;
    private final com.shg.trip.shgtrip.domain.routing.ProviderCallBudget userCounters;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    @org.springframework.beans.factory.annotation.Autowired
    public TripRoutes(RouteEngine engine, Clock clock,
                      com.shg.trip.shgtrip.domain.routing.ProviderCallBudget userCounters) {
        this.engine = engine;
        this.clock = clock;
        this.userCounters = userCounters;
    }

    /** 사용자 한도를 세지 않는다. 평가·시험용이다. */
    public TripRoutes(RouteEngine engine, Clock clock) {
        this(engine, clock, null);
    }

    /** 이 사용자가 편집·미리보기에서 경로를 더 물어도 되는지. 한 번 묻는 것으로 센다. */
    public boolean editRoutingAllowed(Long userId) {
        if (!engine.enabled()) return false;
        if (userCounters == null || userId == null) return true;
        return userCounters.tryAcquireQuietly(EDIT_COUNTER + userId, EDIT_ROUTES_PER_DAY, EDIT_ROUTES_PER_MINUTE,
                java.time.ZoneOffset.UTC);
    }

    public boolean editRoutingEnabled() {
        return engine.enabled();
    }

    /** 추정할 수 없는 편집 구간도 출발일의 확인된 철도·버스 승하차점이 있으면 경로 조회 대상으로 둔다. */
    public boolean canQueryOfficialRailOrBus(LocalDate date, PlaceCandidate from, PlaceCandidate to,
                                            String preference, String modeHint) {
        if (preference != null && !"any".equals(preference) && !"transit".equals(preference)) return false;
        if (modeHint != null && !"TRAIN".equals(modeHint) && !"BUS".equals(modeHint)) return false;
        RouteQuery query = officialRailOrBusQuery(date, 0, from, to, modeHint);
        return query != null && engine.hasOfficialRailOrBusAccess(query);
    }

    private static RouteQuery officialRailOrBusQuery(LocalDate date, int minute, PlaceCandidate from,
                                                     PlaceCandidate to, String modeHint) {
        double[] origin = CandidateGeo.coordsOf(from);
        double[] destination = CandidateGeo.coordsOf(to);
        if (date == null || !validCoordinates(origin) || !validCoordinates(destination)) return null;
        ZonedDateTime departAt = TripCalendar.atLocalMinute(date, minute, TripCalendar.zoneOf(from.country()));
        if (departAt == null) return null;
        Set<LegMode> excluded = "TRAIN".equals(modeHint) ? Set.of(LegMode.BUS)
                : "BUS".equals(modeHint) ? Set.of(LegMode.RAIL) : Set.of();
        var constraints = new JourneyConstraints(excluded, Set.of(), null, 0, false, false, false, false, false);
        return new RouteQuery(new GeoPoint(origin[0], origin[1]), new GeoPoint(destination[0], destination[1]),
                departAt, TravelMode.TRANSIT, false, constraints);
    }

    private static boolean validCoordinates(double[] point) {
        return point != null && Math.abs(point[0]) <= 90 && Math.abs(point[1]) <= 180;
    }

    /** 기존 저장본에 판 정보가 없으면 호환하고, 현재 공급자 판이 확인된 경우에만 대조한다. */
    private boolean isRouteVersionOutdated(TransportRoute route) {
        if (route.provider() == null || route.dataVersion() == null) return false;
        String active = engine.dataVersion(route.provider());
        return active != null && !active.equals(route.dataVersion());
    }

    public boolean isRouteEvidenceOutdated(TransportRoute route) {
        if (route == null) return false;
        if (isRouteVersionOutdated(route) || route.legs().stream().anyMatch(l ->
                Boolean.TRUE.equals(l.realtime()) || l.conditions() != null && l.conditions().live())) return true;
        if (route.validUntil() == null) return false;
        try {
            return !Instant.parse(route.validUntil()).isAfter(clock.instant());
        } catch (java.time.format.DateTimeParseException e) {
            return true;
        }
    }

    public static TransportRoute reuseWalkingRoute(TransportRoute route, LocalDate date, String time, String country) {
        Integer minute = ScheduleTimes.toMinutesOrNull(time);
        return route == null || minute == null ? null
                : route.walkAt(TripCalendar.atLocalMinute(date, minute, TripCalendar.zoneOf(country)));
    }

    /**
     * 일정 하나의 조회 묶음. 시간 상한·외부 호출 수·같은 구간 결과를 함께 쓴다. 엔진이 꺼져 있으면 추정만 쓴다.
     *
     * @param dayBudgetWon 여행 하루 예산(원, 일행 전체). 택시로 바꿀 때 더 드는 금액 상한을 정한다. null이면 요금으로 막지 않는다
     * @param dayCount     여행 일수. 시간 상한을 날마다 나눠 앞날이 뒷날 몫을 다 쓰지 않게 한다
     * @param partySize    여행 인원. 모르면 null이고 한 명으로 견준다
     */
    public Session session(String country, BigDecimal dayBudgetWon, int dayCount, Integer partySize) {
        return engine.enabled()
                ? new Session(this, country, TRIP_BUDGET, EXTERNAL_CALLS, taxiCap(dayBudgetWon), dayBudgetWon, dayCount,
                partySize)
                : estimatesOnly(country);
    }

    /** 재시작은 이미 소비한 시간과 외부 API 한도를 되돌리지 않는다. */
    Session resumeSession(String country, BigDecimal dayBudgetWon, int dayCount, Integer partySize, long remainingMs) {
        if (!engine.enabled() || remainingMs <= 0 || remainingMs > TRIP_BUDGET.toMillis() || dayCount <= 0) {
            throw new IllegalStateException("invalid transfer budget");
        }
        return new Session(this, country, Duration.ofMillis(remainingMs), 0, taxiCap(dayBudgetWon),
                dayBudgetWon, dayCount, partySize);
    }

    public Session session(String country) {
        return session(country, null, 1, null);
    }

    /** 편집은 저장된 여행 조건이 없어 수단을 바꾸지 않는다(택시 대안 없음). */
    public Session editSession(String country) {
        return engine.enabled() ? new Session(this, country, editBudget, EDIT_EXTERNAL_CALLS, 0, null, 1, null)
                : estimatesOnly(country);
    }

    private static long taxiCap(BigDecimal dayBudgetWon) {
        return dayBudgetWon == null || dayBudgetWon.signum() <= 0 ? Long.MAX_VALUE
                : Math.round(dayBudgetWon.doubleValue() * TAXI_DAY_BUDGET_SHARE);
    }

    @jakarta.annotation.PreDestroy
    void close() {
        executor.close();
    }

    /** 거리 추정만 쓰는 묶음. 경로 엔진이 꺼져 있으면 생성·편집이 모두 이것을 쓴다. */
    public static Session estimatesOnly(String country) {
        return new Session(null, country, Duration.ZERO, 0, 0, null, 1, null);
    }

    /**
     * 구간 하나를 가는 조건. 수단을 견줄지와 견줄 때의 부담을 정한다.
     *
     * @param pref         여행 이동 방법(walk·car·transit·taxi·any). 모르면 null
     * @param burdened     짐을 들었거나 느린 동행이 있다
     * @param timeCritical 늦으면 안 되는 구간(출발 허브로 가는 구간)
     * @param compare      다른 수단과 견줄지. 편집처럼 조건을 모르면 false다
     */
    record Need(String pref, boolean burdened, boolean timeCritical, boolean compare) {
        static final Need FIXED = new Need(null, false, false, false);

        static Need of(DayBuilder.Frame f, DayBuilder.Hop h) {
            boolean toHub = h.to() == f.endAt() && f.endIsHub();
            boolean luggage = toHub || f.arrivalHub() != null && h.from() == f.arrivalHub();
            return new Need(f.modeFrom(h.from()), f.slowWalk() || luggage, toHub, true);
        }

        boolean taxiAllowed() {
            return compare && Session.unrestricted(pref);
        }

        /** 도보는 대중교통·상관없음·택시 여행에서만 대안이다. 자동차 여행은 차를 지킨다. */
        boolean walkAllowed() {
            return compare && !"car".equals(pref);
        }

        String key() {
            return compare ? pref + ":" + burdened + ":" + timeCritical : "fixed";
        }
    }

    /** 조회 한 묶음(하루·편집 한 번)의 기한과 호출 수. */
    private static final long CANCELLATION_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final ThreadLocal<RoutingActivity> ACTIVITY = new ThreadLocal<>();

    static <T> T whileActive(BooleanSupplier active, Supplier<T> work) {
        var outer = ACTIVITY.get();
        ACTIVITY.set(new RoutingActivity(active));
        try {
            return work.get();
        } finally {
            if (outer == null) ACTIVITY.remove();
            else ACTIVITY.set(outer);
        }
    }

    private static final class RoutingActivity {
        private final BooleanSupplier active;
        private long checkedAt = System.nanoTime() - CANCELLATION_POLL_NANOS;

        RoutingActivity(BooleanSupplier active) {
            this.active = active;
        }

        void check() {
            long now = System.nanoTime();
            if (now - checkedAt < CANCELLATION_POLL_NANOS) return;
            if (!active.getAsBoolean()) throw new CancellationException();
            checkedAt = now;
        }
    }

    /** 묶음에서 답을 더 쓰지 않으면 실제 실행을 멈춘다. 완료된 구간은 세션에서 재사용한다. */
    private static final class Batch {
        private final Instant until;
        private final CallAllowance calls;
        private final List<FutureTask<?>> tasks = new ArrayList<>();
        private boolean closed;

        Batch(Instant until, CallAllowance calls) {
            this.until = until;
            this.calls = calls;
        }

        Instant until() {
            return until;
        }

        CallAllowance calls() {
            return calls;
        }

        <T> CompletableFuture<T> submit(ExecutorService executor, Supplier<T> lookup) {
            var result = new CompletableFuture<T>();
            var task = new FutureTask<T>(lookup::get) {
                @Override
                protected void done() {
                    try {
                        result.complete(get());
                    } catch (CancellationException e) {
                        result.cancel(false);
                    } catch (ExecutionException e) {
                        result.completeExceptionally(e.getCause());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        result.completeExceptionally(e);
                    }
                }
            };
            synchronized (this) {
                if (closed) {
                    task.cancel(false);
                } else {
                    tasks.add(task);
                    try {
                        executor.execute(task);
                    } catch (java.util.concurrent.RejectedExecutionException e) {
                        result.completeExceptionally(e);
                        task.cancel(false);
                    }
                }
            }
            return result;
        }

        void close() {
            synchronized (this) {
                closed = true;
            }
            tasks.forEach(task -> task.cancel(true));
            tasks.clear();
        }
    }

    /** 다시 맞춘 하루. frame은 물어 본 구간을 담고 있어 편집으로 다시 지을 때 그대로 쓴다. */
    record Day(DayBuilder.Frame frame, DayBuilder.Built built) {}

    public static final class Session {

        private final TripRoutes owner;
        private final ZoneId zone;
        /** 경로 조회에 쓸 수 있는 시간. 플래너가 장소를 고르는 시간은 넣지 않는다. */
        private final Duration budget;
        private final AtomicLong spentMillis = new AtomicLong();
        /** 지금 묻는 묶음(하루·편집 한 번)이 끝나야 하는 시각. */
        private volatile Instant deadline = Instant.MIN;
        private final CallAllowance allowance;
        /** 지금 묶음의 호출 수·기한. 조회는 만들 때의 묶음을 들고 가서 뒤 묶음 기한으로 돌지 않는다. */
        private volatile Batch batch;
        /** 택시로 바꿀 때 대중교통보다 더 드는 금액 상한(원, 일행 전체). 0이면 바꾸지 않고, Long.MAX_VALUE면 예산을 모른다. */
        private final long taxiFareCapWon;
        private final BigDecimal dayBudgetWon;
        private final int dayCount;
        private final Integer partySize;
        private final java.util.concurrent.atomic.AtomicInteger daysRouted = new java.util.concurrent.atomic.AtomicInteger();
        private record LegLookup(Batch batch, CompletableFuture<TransportLeg> result) {}

        private final Map<String, LegLookup> memo = new ConcurrentHashMap<>();
        private final Map<DeadlineQuery, DayBuilder.DeadlineLeg> deadlineMemo = new ConcurrentHashMap<>();
        private record EstimateKey(LocalDate date, String hop) {}

        /** 재배치로 원래 추정이 사라진 경우에만 같은 날 같은 구간의 추정을 보완한다. */
        private final Map<EstimateKey, TransportLeg> estimates = new ConcurrentHashMap<>();
        private final Stats stats = new Stats();
        private final List<String> notes = java.util.Collections.synchronizedList(new ArrayList<>());

        private Session(TripRoutes owner, String country, Duration budget, int externalCalls, long taxiFareCapWon,
                        BigDecimal dayBudgetWon, int dayCount, Integer partySize) {
            this.owner = owner;
            this.zone = TripCalendar.zoneOf(country);
            this.budget = budget;
            this.allowance = CallAllowance.of(externalCalls).observingQueue(stats.routeQueueNanos::addAndGet);
            this.taxiFareCapWon = taxiFareCapWon;
            this.dayBudgetWon = dayBudgetWon;
            this.dayCount = Math.max(1, dayCount);
            this.partySize = partySize;
            this.batch = new Batch(Instant.MIN, allowance);
        }

        private Instant begin() {
            return begin(remaining());
        }

        /** @param share 이번 묶음이 쓸 수 있는 시간. 남은 상한보다 길면 남은 상한이다 */
        private Instant begin(Duration share) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            var activity = ACTIVITY.get();
            if (activity != null) activity.check();
            Instant now = owner.clock.instant();
            Duration left = remaining();
            deadline = now.plus(share.compareTo(left) < 0 ? share : left);
            batch = new Batch(deadline, allowance.until(deadline));
            return now;
        }

        boolean canRecheck() {
            return enabled() && !remaining().isNegative() && !remaining().isZero();
        }

        long remainingMillis() {
            return remaining().toMillis();
        }

        private Duration remaining() {
            return budget.minusMillis(spentMillis.get());
        }

        private Duration dayShare() {
            return dayShare(1);
        }

        /** 오늘 조회 단계마다 가중치 2, 남은 날마다 1을 둔다. 출발 시각이 앞 조회에 달린
         * 도시 간 이동만 두 단계로 계산한다. 총 시간과 개별 공급자 기한은 그대로다. */
        private Duration dayShare(int stages) {
            return dayShare(remaining(), stages);
        }

        private Duration dayShare(Duration left, int stages) {
            int later = dayCount - daysRouted.get() - 1;
            int weight = 2 * stages;
            return later <= 0 ? left : left.multipliedBy(weight).dividedBy(later + weight);
        }

        private void end(Instant began) {
            batch.close();
            long ms = Duration.between(began, owner.clock.instant()).toMillis();
            spentMillis.addAndGet(ms);
            stats.elapsedMillis.addAndGet(ms);
        }

        public Stats stats() {
            return stats;
        }

        /** 다른 수단으로 바꾼 구간과 묻지 못한 구간. 일정 메모에 남긴다. */
        public List<String> notes() {
            synchronized (notes) {
                return notes.stream().distinct().toList();
            }
        }

        boolean enabled() {
            return owner != null && zone != null;
        }

        TransportLeg gatewayRoute(int day, LocalDate date, PlaceCandidate gateway, PlaceCandidate lodging, int ready,
                                  TransportLeg estimate, String preference) {
            if (!enabled() || ready >= ScheduleTuning.END_OF_DAY_MINUTES) return null;
            Instant began = begin(dayShare().dividedBy(4));
            try {
                return await(leg(day, date, gateway, lodging, ready, estimate, null,
                        new Need(preference, true, true, true)));
            } finally {
                end(began);
            }
        }

        /** 공항에서 바로 가는 긴 구간과 귀국편을 놓칠 수 있는 구간을 먼저 확인한다. */
        DayBuilder.Frame withHubLegs(DayBuilder.Frame f, List<DayBuilder.Stop> stops) {
            boolean departureDay = f.endIsHub() && f.endAt() != null;
            int arrivalReady = f.startMin() + f.arrivalHubMinutes();
            if (!enabled() || !departureDay && f.arrivalHub() == null && f.firstLeg() == null) return f;
            Map<String, CompletableFuture<TransportLeg>> pending = new LinkedHashMap<>();
            Map<String, CompletableFuture<DepartureProbe>> arrivals = new LinkedHashMap<>();
            Instant began = begin(dayShare().dividedBy(2));
            try {
                if (departureDay) {
                    List<PlaceCandidate> origins = new ArrayList<>();
                    if (f.startAt() != null) origins.add(f.startAt());
                    stops.stream().filter(DayBuilder.Stop::protect).map(DayBuilder.Stop::place).forEach(origins::add);
                    for (PlaceCandidate from : origins) {
                        if (arrivals.size() + pending.size() >= MAX_DEPARTURE_ORIGINS) break;
                        primeDeparture(f, from, pending, arrivals);
                    }
                }
                primeArrival(f, stops, arrivalReady, pending);
                if (pending.isEmpty() && arrivals.isEmpty()) return f;
                Map<String, TransportLeg> routes = new HashMap<>(f.routes());
                pending.forEach((key, future) -> {
                    TransportLeg leg = await(future);
                    if (leg != null && !leg.unreachable()) routes.put(key, leg);
                });
                Map<String, DayBuilder.DeadlineLeg> deadlines = new HashMap<>(f.deadlineRoutes());
                arrivals.forEach((key, future) -> {
                    DepartureProbe probe = await(future);
                    if (probe == null) return;
                    if (probe.arrival() != null) deadlines.put(key, probe.arrival());
                    else if (probe.forward() != null && !probe.forward().unreachable()) routes.put(key, probe.forward());
                });
                DayBuilder.Frame primed = f.withRoutes(routes, deadlines);
                DayBuilder.DeadlineLeg direct = primed.deadlineLeg(f.startAt(), f.endAt());
                if (f.arrivalHub() == null && direct != null && direct.departureMinute() < f.startMin()
                        && direct.departureMinute() >= ScheduleTuning.EARLIEST_DAY_START_MINUTES) {
                    return primed.withStart(direct.departureMinute());
                }
                return primed;
            } finally {
                end(began);
            }
        }

        private record DepartureProbe(DayBuilder.DeadlineLeg arrival, TransportLeg forward) {}

        private record DeadlineQuery(RouteQuery query, Long fromId, Long toId) {}

        private void primeDeparture(DayBuilder.Frame f, PlaceCandidate from,
                                    Map<String, CompletableFuture<TransportLeg>> pending,
                                    Map<String, CompletableFuture<DepartureProbe>> arrivals) {
            PlaceCandidate to = f.endAt();
            String key = DayBuilder.hopKey(from, to);
            if (key == null || f.routes().containsKey(key) || f.deadlineRoutes().containsKey(key)
                    || pending.containsKey(key) || arrivals.containsKey(key)) return;
            TransportLeg estimate = f.leg(from, to);
            if (estimate == null) return;
            int departure = TripHubs.latestLeaveOn(f.hubDeadline(), estimate);
            Need need = new Need(f.modeFrom(from), true, true, true);
            if (travelMode(estimate.mode()) == TravelMode.TRANSIT && boardingMode(estimate.mode()) == null) {
                estimates.putIfAbsent(new EstimateKey(f.date(), key), estimate);
                Batch issued = batch;
                arrivals.put(key, issued.submit(owner.executor, () -> arriveBy(f, from, to, estimate, issued))
                        .thenCompose(arrival -> arrival != null || departure < 0 || !owner.clock.instant().isBefore(issued.until())
                                ? CompletableFuture.completedFuture(new DepartureProbe(arrival, null))
                                : leg(f.dayNumber(), f.date(), from, to, departure, estimate, null, need, issued, false)
                                        .thenApply(forward -> new DepartureProbe(null, forward))));
            } else if (departure >= 0) {
                pending.put(key, leg(f.dayNumber(), f.date(), from, to, departure, estimate, null, need));
            }
        }

        private void primeArrival(DayBuilder.Frame f, List<DayBuilder.Stop> stops, int ready,
                                  Map<String, CompletableFuture<TransportLeg>> pending) {
            PlaceCandidate from = f.arrivalHub() != null ? f.arrivalHub() : f.firstLeg() == null ? null : f.startAt();
            if (from == null) return;
            stops.stream().filter(s -> s.protect() || DayBuilder.isLunch(s))
                    .sorted(Comparator.comparing(s -> !DayBuilder.isLunch(s)))
                    .limit(2).forEach(s -> {
                        if (f.arrivalHub() == null && !DayBuilder.towardNewCity(f, s.place())) return;
                        TransportLeg estimate = f.arrivalHub() == null ? f.firstLeg() : f.leg(from, s.place());
                        String key = DayBuilder.hopKey(from, s.place());
                        if (key == null || f.routes().containsKey(key) || estimate == null) return;
                        boolean lateLunch = DayBuilder.isLunch(s) && ready <= DayBuilder.LUNCH_LATEST_START
                                && ready + estimate.durationMin() > DayBuilder.LUNCH_LATEST_START;
                        if (lateLunch || estimate.durationMin() >= LONG_ARRIVAL_LEG_MINUTES) {
                            pending.computeIfAbsent(key, k -> leg(f.dayNumber(), f.date(), from, s.place(), ready,
                                    estimate, null, new Need(f.modeFrom(from), true, false, true)));
                        }
                    });
        }

        private DayBuilder.DeadlineLeg arriveBy(DayBuilder.Frame f, PlaceCandidate from, PlaceCandidate to,
                                               TransportLeg estimate, Batch issued) {
            if (f.hubDeadline() <= 0) return null;
            ZonedDateTime limit = TripCalendar.atLocalMinute(f.date(), f.hubDeadline(), zone);
            if (limit == null) return null;
            RouteQuery query = new RouteQuery(point(from), point(to), limit, TravelMode.TRANSIT, true);
            var key = new DeadlineQuery(query, from.placeId(), to.placeId());
            var memoized = deadlineMemo.get(key);
            if (memoized != null && canReuseDeadline(memoized.leg().route())) {
                stats.memoHits.incrementAndGet();
                return memoized;
            }
            RouteResult result = call(query, issued);
            RouteItinerary best = result.itineraries().stream().filter(RouteItinerary::usesTransit)
                    .filter(it -> it.endpointGapMeters() == 0 && !it.arrival().toInstant().isAfter(limit.toInstant()))
                    .filter(it -> it.source().validity() != null && it.source().validity().requestedDateCovered()
                            && f.date().equals(it.source().validity().timetableDate()))
                    .max(Comparator.comparing(RouteItinerary::departure)).orElse(null);
            if (best == null) return null;
            ZonedDateTime departure = best.departure().atZoneSameInstant(zone).truncatedTo(ChronoUnit.MINUTES);
            if (!departure.toLocalDate().equals(f.date())) return null;
            RouteResult selected = new RouteResult(result.status(), List.of(best), result.providerId(), result.reason(), result.attempts());
            TransportLeg leg = found(selected, estimate, TravelMode.TRANSIT, from.placeId(), to.placeId(), departure);
            if (leg.route().estimated()) return null;
            var deadlineLeg = new DayBuilder.DeadlineLeg(departure.getHour() * 60 + departure.getMinute(), leg);
            if (canReuseDeadline(leg.route())) deadlineMemo.put(key, deadlineLeg);
            return deadlineLeg;
        }

        private boolean canReuseDeadline(TransportRoute route) {
            return route.validUntil() != null && !"REALTIME".equals(route.basis())
                    && !owner.isRouteEvidenceOutdated(route);
        }

        /**
         * 그날 들어간 구간을 묻고 받은 시간으로 같은 순서를 다시 맞춘다. 다시 맞추면 떠나는 시각이 바뀌어 대중교통 구간을
         * 그 시각으로 다시 묻는다. 횟수를 다 써도 맞지 않는 구간은 확인한 시각과 떠나는 시각이 달라 추정으로 낮춘다.
         */
        Day route(DayBuilder.Frame f, DayBuilder.Built built) {
            return route(f, built, List.of());
        }

        Day route(DayBuilder.Frame f, DayBuilder.Built built, List<DayBuilder.Stop> intended) {
            if (!enabled() || built.hops().isEmpty()) return new Day(f, built);
            Instant began = begin(dayShare(dependsOnLocalArrival(f, built.hops()) ? 2 : 1));
            try {
                Instant budgetEnd = began.plus(remaining());
                Day settled = align(f, built, MAX_ROUNDS, true, budgetEnd);
                if (intended.isEmpty() || settled.frame() == f || !owner.clock.instant().isBefore(deadline)
                        || !DayBuilder.needsRecovery(settled.frame(), intended, settled.built())) return settled;
                DayBuilder.Built retry = DayBuilder.build(settled.frame(), intended);
                retry = DayBuilder.recoverMealSlots(settled.frame(), intended, retry);
                if (!DayBuilder.recoveryImproves(settled.frame(), intended, settled.built(), retry)) return settled;
                Day checked = align(settled.frame(), retry, 1, false, budgetEnd);
                return DayBuilder.recoveryImproves(checked.frame(), intended, settled.built(), checked.built())
                        ? checked : settled;
            } finally {
                daysRouted.incrementAndGet();
                end(began);
            }
        }

        // 숙소를 옮기는 날에는 직전 방문의 종료 시각이 열차 조회의 입력이다.
        // 공항·예약 마감, 이미 조회한 구간과 다른 도시 간 이동이 있는 날은 기존 우선순위를 지킨다.
        private static boolean dependsOnLocalArrival(DayBuilder.Frame frame, List<DayBuilder.Hop> hops) {
            if (hops.size() < 2 || frame.endIsHub() || frame.hardEnd() || frame.checkIn() != null
                    || frame.arrivalHub() != null) return false;
            var last = hops.getLast();
            var approach = hops.get(hops.size() - 2);
            return last.to() == frame.endAt() && last.leg().route() == null && "TRAIN".equals(last.leg().mode())
                    && approach.to() == last.from() && approach.leg().route() == null
                    && travelMode(approach.leg().mode()) == TravelMode.TRANSIT
                    && hops.subList(0, hops.size() - 1).stream()
                    .noneMatch(h -> ScheduleTuning.INTERCITY_LEG_MODES.contains(h.leg().mode()));
        }

        /** 앞 단계가 답을 낸 뒤에만 남은 예산을 뒤 단계와 남은 날에 다시 나눈다.
         * 앞서 발송한 요청의 기한이나 전체 예산은 바꾸지 않는다. 만료된 묶음은 되살리지 않는다. */
        private void nextPhase(Instant budgetEnd, int stages) {
            Instant now = owner.clock.instant();
            if (!now.isBefore(deadline) || !deadline.isBefore(budgetEnd)
                    || Thread.currentThread().isInterrupted()) return;
            Instant next = now.plus(dayShare(Duration.between(now, budgetEnd), stages));
            if (!next.isAfter(deadline)) return;
            batch.close();
            deadline = next;
            batch = new Batch(next, allowance.until(next));
        }

        private static boolean confirmed(TransportLeg answer) {
            return answer != null && answer.route() != null && !answer.route().estimated()
                    && RouteStatus.FOUND.name().equals(answer.route().status());
        }

        private static Day withAnswers(DayBuilder.Frame frame, DayBuilder.Built current,
                                       Map<DayBuilder.Hop, TransportLeg> answers) {
            var routes = new HashMap<>(frame.routes());
            answers.forEach((h, leg) -> {
                if (leg != null) routes.put(DayBuilder.hopKey(h.from(), h.to()), leg);
            });
            var next = frame.withRoutes(routes);
            return new Day(next, DayBuilder.retimed(next, current));
        }

        /** 앞 구간 도착으로 출발이 바뀔 첫 시내 구간만 미룬다. 독립 구간은 같이 묻는다. */
        private Day prepareLocalTransfer(DayBuilder.Frame frame, DayBuilder.Built built) {
            if (!"transit".equals(frame.transportPref()) || frame.endIsHub() || frame.hardEnd()
                    || frame.checkIn() != null || frame.arrivalHub() != null || !frame.deadlineRoutes().isEmpty()
                    || built.stops().stream().anyMatch(s -> s.reservation() != null)) return null;
            var hops = built.hops();
            if (hops.stream().anyMatch(h -> ScheduleTuning.INTERCITY_LEG_MODES.contains(h.leg().mode()))) return null;
            int previous = -1;
            int first = -1;
            int pending = -1;
            for (int i = 0; i < hops.size(); i++) {
                var hop = hops.get(i);
                if (!"BUS".equals(hop.leg().mode()) || hop.leg().route() != null || hop.to() == frame.endAt()) continue;
                if (previous >= 0) {
                    // 식사·개장 대기로 앞선 도착 차이를 흡수할 수 있으면, 대기 없이 이어지는 쌍을 우선한다.
                    // 대기보다 늦게 도착한 경우도 나머지 구간과 동일하게 align에서 다시 확인한다.
                    boolean coupled = !hasVisitWait(built, previous, i);
                    if (pending < 0 || coupled) {
                        first = previous;
                        pending = i;
                    }
                    if (coupled) break;
                }
                previous = i;
            }
            if (pending < 0) return null;
            var independent = new ArrayList<>(hops);
            independent.remove(pending);
            // 다음 구간의 시각을 정하는 선행 구간만 기다린다. 독립 조회는 같은 묶음에서 회수한다.
            var dispatched = dispatch(frame, built, independent);
            var prior = hops.get(first);
            Duration left = Duration.between(owner.clock.instant(), deadline);
            if (!left.isPositive()) return null;
            var arrival = await(dispatched.get(prior), deadline.minus(left.dividedBy(4)));
            if (arrival == null || unanswered(arrival) || arrival.unreachable() || agrees(prior, arrival)) return null;
            return retimedConnection(built, withAnswers(frame, built, Map.of(prior, arrival)), pending, true);
        }

        private static boolean hasVisitWait(DayBuilder.Built built, int from, int until) {
            for (int i = from; i < until; i++) {
                var hop = built.hops().get(i);
                var start = ScheduleTimes.toMinutesOrNull(built.steps().get(hop.step()).startTime());
                if (start != null && start > hop.departMin() + hop.leg().durationMin()) return true;
            }
            return false;
        }

        private static Day retimedConnection(DayBuilder.Built built, Day next, int pending, boolean allowWalkShift) {
            var hops = built.hops();
            var adjusted = next.built().hops();
            if (!built.stops().equals(next.built().stops()) || adjusted.size() != hops.size()
                    || adjusted.get(pending).departMin() == hops.get(pending).departMin()) return null;
            for (int i = 0; i < hops.size(); i++) {
                var before = hops.get(i);
                var after = adjusted.get(i);
                if (before.from() != after.from() || before.to() != after.to()) return null;
                boolean moved = i < pending && before.departMin() != after.departMin();
                if (moved && !(allowWalkShift && "WALK".equals(before.leg().mode()))) return null;
            }
            return next;
        }

        private Day align(DayBuilder.Frame initialFrame, DayBuilder.Built initial, int rounds, boolean initialPass,
                          Instant budgetEnd) {
            DayBuilder.Frame frame = initialFrame;
            DayBuilder.Built current = initial;
            boolean prioritize = rounds > 0 && dependsOnLocalArrival(frame, current.hops());
            boolean verifiedApproach = false;
            if (rounds > 0) {
                Day adjusted;
                if (prioritize) {
                    var hops = current.hops();
                    var approach = hops.get(hops.size() - 2);
                    var answers = resolve(frame, current, List.of(approach));
                    var answer = answers.get(approach);
                    verifiedApproach = confirmed(answer);
                    if (verifiedApproach && initialPass) nextPhase(budgetEnd, 2);
                    adjusted = answer == null || unanswered(answer) || answer.unreachable() || agrees(approach, answer)
                            ? null : retimedConnection(current, withAnswers(frame, current, answers), hops.size() - 1, false);
                } else {
                    adjusted = prepareLocalTransfer(frame, current);
                }
                if (adjusted != null) {
                    frame = adjusted.frame();
                    current = adjusted.built();
                    stats.retimes.incrementAndGet();
                }
            }
            for (int round = 0; ; round++) {
                var hops = current.hops();
                Map<DayBuilder.Hop, TransportLeg> answers;
                if (prioritize && round == 0) {
                    // 첫 방문에 대기가 있으면 그 출발은 뒤의 열차 응답과 무관하다.
                    // 접근을 확인한 뒤 열차와 함께 묻고, 대기를 넘긴 도착은 아래 라운드에서 다시 맞춘다.
                    boolean overlapFirst = verifiedApproach && hops.size() > 2
                            && "BUS".equals(hops.getFirst().leg().mode()) && hops.getFirst().leg().route() == null
                            && hasVisitWait(current, 0, 1);
                    var connection = overlapFirst ? List.of(hops.getLast(), hops.getFirst()) : List.of(hops.getLast());
                    answers = resolve(frame, current, connection);
                    // 첫 이동까지 함께 발송했다면 남은 시내 보완에 다음 날 몫을 다시 배분하지 않는다.
                    if (!overlapFirst && initialPass && verifiedApproach && hops.size() > 2
                            && confirmed(answers.get(hops.getLast()))) {
                        nextPhase(budgetEnd, 1);
                    }
                    answers.putAll(resolve(frame, current, hops.subList(overlapFirst ? 1 : 0, hops.size() - 1)));
                } else {
                    answers = resolve(frame, current, hops);
                }
                if (initialPass && round == 0) answers.forEach(stats::compareEstimate);
                boolean consistent = answers.entrySet().stream().allMatch(e -> agrees(e.getKey(), e.getValue()));
                if (consistent || round == rounds) return new Day(frame, settled(frame, current, answers));
                Day next = withAnswers(frame, current, answers);
                frame = next.frame();
                current = next.built();
                stats.retimes.incrementAndGet();
            }
        }

        /**
         * 지을 때 쓴 구간이 그 출발 시각에 물어 본 답과 같은지. 답이 없으면 지금 구간을 그대로 둔다. 갈 수 없다는 답은
         * 그 시각에 물은 답으로 지었을 때만 같다. 다른 시각의 답이면 다시 지어 그 시각 둘레에서 피한다.
         */
        private static boolean agrees(DayBuilder.Hop hop, TransportLeg answer) {
            if (answer == null) return true;
            TransportLeg used = hop.leg();
            if (answer.unreachable()) {
                return used.unreachable() && Objects.equals(used.route().departAt(), answer.route().departAt());
            }
            return used.durationMin() == answer.durationMin() && Objects.equals(used.mode(), answer.mode())
                    && !used.unreachable();
        }

        /** 재배치 후 같은 조건으로 받은 답을 우선한다. 이전 편은 이동과 방문이 모두 가능할 때만 추정으로 남긴다. */
        DayBuilder.Built settled(DayBuilder.Frame f, DayBuilder.Built built,
                                 Map<DayBuilder.Hop, TransportLeg> answers) {
            Map<DayBuilder.Hop, TransportLeg> shown = new LinkedHashMap<>();
            answers.forEach((h, answer) -> {
                if (answer != null && agrees(h, answer)) shown.put(h, answer);
                else if (answer != null && answer.unreachable()) {
                    TransportLeg used = h.leg();
                    shown.put(h, new TransportLeg(used.mode(), used.durationMin(), used.distanceKm(), used.cost(),
                            answer.route()));
                } else if (h.leg().route() != null) {
                    var ready = TripCalendar.atLocalMinute(f.date(), h.departMin(), zone);
                    var previous = h.leg().route();
                    if (!RouteTiming.sameDeparture(previous, ready))
                        shown.put(h, afterMove(f, built, h, ready));
                }
            });
            return withLegs(built, shown);
        }

        private TransportLeg afterMove(DayBuilder.Frame f, DayBuilder.Built built, DayBuilder.Hop hop,
                                       ZonedDateTime ready) {
            TransportLeg used = hop.leg();
            TransportRoute previous = used.route();
            String hold;
            if (ready == null) hold = "invalid departure";
            else if (hop.from() == null || hop.to() == null || previous.fromPlaceId() == null
                    || previous.toPlaceId() == null || !Objects.equals(previous.fromPlaceId(), hop.from().placeId())
                    || !Objects.equals(previous.toPlaceId(), hop.to().placeId())) hold = "endpoints changed";
            else if (owner.isRouteEvidenceOutdated(previous)) hold = "outdated route evidence";
            else {
                var adjusted = RouteTiming.adjust(used, ready);
                hold = adjusted.hold();
                used = adjusted.leg();
                if (hold == null) {
                    var start = ScheduleTimes.toMinutesOrNull(built.steps().get(hop.step()).startTime());
                    int arrival = hop.departMin() + used.durationMin();
                    if (start == null || arrival > start) hold = "visit starts before arrival";
                    else if (f.endIsHub() && hop.to() == f.endAt()
                            && TripHubs.arrivalDelay(arrival, f.hubDeadline(), used.durationMin(), used.route()) > 0)
                        hold = "missed hub deadline";
                    else return used;
                }
            }
            // 도착 충돌 검사에 쓸 시간은 유지하되 확인하지 못한 승차권·요금·시각을 전용하지 않는다.
            var pending = new TransportRoute(RouteConfidence.UNAVAILABLE.name(), null, RouteStatus.UNAVAILABLE.name(),
                    previous.provider(), null, hop.from() == null ? null : hop.from().placeId(),
                    hop.to() == null ? null : hop.to().placeId(),
                    ready == null ? null : ready.toOffsetDateTime().toString(), null, null, null, List.of(),
                    null, owner.clock.instant().toString(), null, hold);
            return new TransportLeg(used.mode(), used.durationMin(), used.distanceKm(), null, pending);
        }

        /** 구간마다 받은 답을 스텝에 적는다. 시각은 이미 그 답으로 맞춰져 있다. */
        private static DayBuilder.Built withLegs(DayBuilder.Built built, Map<DayBuilder.Hop, TransportLeg> legs) {
            List<StepData> steps = new ArrayList<>(built.steps());
            legs.forEach((hop, leg) -> {
                if (leg == null || hop.step() < 0 || hop.step() >= steps.size()) return;
                StepData s = steps.get(hop.step());
                steps.set(hop.step(), new StepData(s.stepOrder(), s.dayNumber(), s.startTime(), s.endTime(), s.place(),
                        s.alternatives(), leg.mode(), leg.durationMin(), leg.distanceKm(), leg.cost(), s.notes(),
                        s.estimatedCost(), leg.route(), s.costBasis()));
            });
            return new DayBuilder.Built(steps, built.drops(), built.placed(), built.stops(), built.hops());
        }

        private Map<DayBuilder.Hop, TransportLeg> resolve(DayBuilder.Frame f, DayBuilder.Built built,
                                                          List<DayBuilder.Hop> hops) {
            var pending = dispatch(f, built, hops);
            Map<DayBuilder.Hop, TransportLeg> out = new LinkedHashMap<>();
            pending.forEach((h, future) -> {
                TransportLeg answer = await(future);
                DayBuilder.DeadlineLeg deadline = f.deadlineLeg(h.from(), h.to());
                if (deadline != null && !catchesDeparture(f, h, answer)) {
                    TransportLeg proven = deadline.fromReady(h.departMin());
                    if (proven != null) answer = proven;
                }
                if (deadline == null && unanswered(answer)) answer = retainedWalk(f, built, h, answer);
                out.put(h, answer);
            });
            return out;
        }

        /** 시내 대중교통 재조회 장애로 같은 배치에서 선택한 도보를 거리 추정으로 덮지 않는다. */
        private TransportLeg retainedWalk(DayBuilder.Frame f, DayBuilder.Built built, DayBuilder.Hop h,
                                           TransportLeg failed) {
            var old = h.leg();
            var route = old.route();
            var miss = failed.route();
            if (!"BUS".equals(failed.mode()) || failed.unreachable() || !"WALK".equals(old.mode())
                    || h.from() == null || h.to() == null || !old.equals(f.routed(h.from(), h.to()))
                    || old.durationMin() <= 0 || old.durationMin() > WALK_ONLY_MAX_MINUTES
                    || old.distanceKm() == null || old.distanceKm().signum() <= 0 || old.cost() == null
                    || h.step() < 0 || h.step() >= built.steps().size()) return failed;
            var need = Need.of(f, h);
            if (!need.walkAllowed() || need.burdened() || need.timeCritical()) return failed;

            // 미발송·다른 공급자·판 변경은 이전 조회와 연결하지 않는다.
            if (route == null || !RouteBasis.ROAD_NETWORK.name().equals(route.basis())
                    || !RouteConfidence.ESTIMATED.name().equals(route.confidence()) || route.choice() != null
                    || route.provider() == null || route.provider().isBlank() || !route.provider().equals(miss.provider())
                    || !Objects.equals(route.fromPlaceId(), miss.fromPlaceId())
                    || !Objects.equals(route.toPlaceId(), miss.toPlaceId())
                    || route.dataVersion() == null || route.dataVersion().isBlank()
                    || !route.dataVersion().equals(failed.failedCallVersion())
                    || !route.dataVersion().equals(owner.engine.dataVersion(route.provider()))) return failed;

            var ready = TripCalendar.atLocalMinute(f.date(), h.departMin(), zone);
            if (ready == null || !ready.toLocalDate().equals(f.date()) || !RouteTiming.sameDeparture(miss, ready)
                    || RouteTiming.sameDeparture(route, ready) || !completeWalk(route)) return failed;
            var visit = ScheduleTimes.toMinutesOrNull(built.steps().get(h.step()).startTime());
            if (visit == null) return failed;
            var limit = TripCalendar.atLocalMinute(f.date(), visit, zone);
            if (limit == null || ready.plusMinutes(old.durationMin()).isAfter(limit)) return failed;
            // 기존 재배치 검사가 만료·시간 역전·방문 충돌을 거부하면 실패 결과를 그대로 둔다.
            var adjusted = afterMove(f, built, h, ready);
            if (!RouteStatus.FOUND.name().equals(adjusted.route().status())) return failed;
            return new TransportLeg(old.mode(), old.durationMin(), old.distanceKm(), old.cost(),
                    adjusted.route().withNote("transit recheck unavailable"));
        }

        private static boolean completeWalk(TransportRoute route) {
            String previousEnd = route.departAt();
            for (var leg : route.legs()) {
                if (!"WALK".equals(leg.mode()) || !Boolean.FALSE.equals(leg.realtime())
                        || leg.polyline6() == null || leg.polyline6().isBlank()
                        || leg.distanceMeters() == null || leg.distanceMeters() <= 0
                        || leg.durationSeconds() == null || leg.durationSeconds() <= 0
                        || leg.minutes() != Math.ceil(leg.durationSeconds() / 60.0)
                        || !Objects.equals(previousEnd, leg.departAt())) return false;
                previousEnd = leg.arriveAt();
            }
            return !route.legs().isEmpty();
        }

        private Map<DayBuilder.Hop, CompletableFuture<TransportLeg>> dispatch(
                DayBuilder.Frame f, DayBuilder.Built built, List<DayBuilder.Hop> hops) {
            Map<DayBuilder.Hop, CompletableFuture<TransportLeg>> pending = new LinkedHashMap<>();
            List<DayBuilder.Hop> ordered = hops.stream()
                    .sorted(java.util.Comparator.comparingInt((DayBuilder.Hop h) -> rank(f, built, h))
                            .thenComparingInt(DayBuilder.Hop::step))
                    .toList();
            for (DayBuilder.Hop h : ordered) {
                TransportLeg known = exactDeadlineRoute(f, h);
                var lookup = known == null ? leg(f.dayNumber(), f.date(), h.from(), h.to(), h.departMin(),
                        estimateOf(h), null, Need.of(f, h)) : CompletableFuture.completedFuture(known);
                pending.put(h, lookup);
            }
            return pending;
        }

        /** 역방향 조회에서 잡은 편에 정확히 맞춰 떠나는 경우 이미 쓰고 있는 운행 근거를 재사용한다. */
        private TransportLeg exactDeadlineRoute(DayBuilder.Frame frame, DayBuilder.Hop hop) {
            var checked = frame.deadlineLeg(hop.from(), hop.to());
            if (checked == null || checked.departureMinute() != hop.departMin()
                    || !Objects.equals(checked.leg(), hop.leg())) return null;
            String preference = frame.modeFrom(hop.from());
            var route = checked.leg().route();
            if ("car".equals(preference) || "walk".equals(preference) || route == null || route.estimated()
                    || route.unreachable() || !RouteStatus.FOUND.name().equals(route.status())
                    || !Objects.equals(route.fromPlaceId(), hop.from().placeId())
                    || !Objects.equals(route.toPlaceId(), hop.to().placeId()) || !canReuseDeadline(route)) return null;
            var departAt = TripCalendar.atLocalMinute(frame.date(), hop.departMin(), zone);
            if (departAt == null || checked.leg().route().departAt() == null
                    || !OffsetDateTime.parse(checked.leg().route().departAt()).isEqual(departAt.toOffsetDateTime())) return null;
            stats.deadlineReuses.incrementAndGet();
            return checked.leg();
        }

        private static boolean catchesDeparture(DayBuilder.Frame f, DayBuilder.Hop hop, TransportLeg leg) {
            return leg != null && !leg.unreachable() && leg.route() != null && !leg.route().estimated()
                    && TripHubs.arrivalDelay(hop.departMin() + leg.durationMin(), f.hubDeadline(),
                    leg.durationMin(), leg.route()) <= 0;
        }

        /**
         * 먼저 물을 구간. 숙소·출발 허브로 가는 마지막 구간, 도착 허브에서 나서는 구간, 도시 간 이동은 하루 전체 시각을
         * 정하고, 다음은 사용자가 요청한 장소로 가는 구간이다.
         */
        static int rank(DayBuilder.Frame f, DayBuilder.Built built, DayBuilder.Hop h) {
            boolean anchors = h.to() == f.endAt() || h.from() == f.arrivalHub()
                    || ScheduleTuning.INTERCITY_LEG_MODES.contains(h.leg().mode());
            if (anchors) return 0;
            boolean requested = built.stops().stream().anyMatch(st -> st.protect() && st.place() == h.to());
            return requested ? 1 : 2;
        }

        /** 수단을 정하지 않은 여행(상관없음·택시)만 다른 수단을 견준다. 대중교통·도보·자동차는 말한 수단을 지킨다. */
        static boolean unrestricted(String pref) {
            return pref == null || "any".equals(pref) || "taxi".equals(pref);
        }

        /** 거리 추정. 앞 라운드에서 받은 답으로 지은 구간이면 null이라 처음 본 추정을 쓴다. */
        private static TransportLeg estimateOf(DayBuilder.Hop h) {
            return h.leg().route() == null ? h.leg() : null;
        }

        /**
         * 저장된 일정을 고칠 때 바뀐 구간 하나. 그날 그 출발 시각으로 묻고, 받지 못하면 거리 추정을 근거와 함께 돌려준다.
         *
         * @param departTime 앞 스텝이 끝나는 시각(HH:mm)
         * @param modeHint   고치기 전 이 구간의 수단. 추정식은 수단을 모르고 거리로만 고른다. null이면 추정 수단이다
         */
        public TransportLeg between(LocalDate date, String departTime, Place from, Place to,
                                    GeoUtils.TransportLeg estimate, String modeHint) {
            return between(date, departTime, SavedItineraryFacts.candidate(from), SavedItineraryFacts.candidate(to),
                    estimate, modeHint);
        }

        /** 트랜잭션 밖에서 묻도록 장소를 후보로 옮겨 둔 구간. */
        public TransportLeg between(LocalDate date, String departTime, PlaceCandidate from, PlaceCandidate to,
                                    GeoUtils.TransportLeg estimate, String modeHint) {
            return betweenAll(List.of(new EditLeg(date, departTime, from, to, estimate, modeHint, false)), false).getFirst();
        }

        /** 추정이 없는 구간은 확인된 철도·버스만 받은 경우에 결과를 둔다. */
        public record EditLeg(LocalDate date, String departTime, PlaceCandidate from, PlaceCandidate to,
                              GeoUtils.TransportLeg estimate, String modeHint, boolean retry) {}

        /** 한 번의 편집에서 독립적인 구간은 같은 기한으로 보내고 재배치에 쓸 시간을 남긴다. */
        public List<TransportLeg> betweenAll(List<EditLeg> edits, boolean reserveForRetime) {
            if (owner == null || (zone == null && edits.stream().noneMatch(edit -> edit.estimate() == null))) {
                return edits.stream().map(Session::editEstimate).toList();
            }
            Duration left = remaining();
            Instant began = begin(left);
            // 먼저 받은 결과로 재배치를 시작하되, 아직 필요한 동일 구간의 공급자 조회는 전체 기한까지 재사용한다.
            Instant collectUntil = reserveForRetime ? deadline.minus(left.dividedBy(4)) : deadline;
            try {
                List<CompletableFuture<TransportLeg>> queries = edits.stream()
                        .map(edit -> edit.retry() ? null : startEditLeg(edit, false)).toList();
                TransportLeg[] answers = new TransportLeg[edits.size()];
                for (int i = 0; i < edits.size(); i++) {
                    var query = queries.get(i);
                    if (query != null) answers[i] = editAnswer(edits.get(i), await(query, collectUntil));
                }
                // 이전 실패 복구는 변경 구간의 공급자 자리와 재배치용 몫을 먼저 쓰지 않는다.
                for (int i = 0; i < edits.size(); i++) {
                    EditLeg edit = edits.get(i);
                    if (!edit.retry()) continue;
                    boolean timeLeft = !Thread.currentThread().isInterrupted() && owner.clock.instant().isBefore(collectUntil);
                    answers[i] = editAnswer(edit, timeLeft ? await(startEditLeg(edit, false), collectUntil) : null);
                }
                if (reserveForRetime && !Thread.currentThread().isInterrupted() && owner.clock.instant().isBefore(deadline)) {
                    recoverChangedEdits(edits, queries, answers);
                }
                return Arrays.stream(answers).toList();
            } finally {
                end(began);
            }
        }

        /** 재배치에 쓸 새 경로가 없으면 첫 변경 구간만 재시도하고, 병렬로 이미 물은 다른 답도 회수한다. */
        private void recoverChangedEdits(List<EditLeg> edits, List<CompletableFuture<TransportLeg>> queries,
                                         TransportLeg[] answers) {
            int priority = -1;
            for (int i = 0; i < answers.length; i++) {
                if (edits.get(i).retry()) continue;
                if (hasRoute(answers[i])) return;
                if (priority < 0 && (answers[i] == null || unanswered(answers[i]))) priority = i;
            }
            if (priority < 0) return;
            // 세션 메모가 진행 중인 요청을 재사용한다. 이미 실패한 요청만 한 번 더 부른다.
            TransportLeg recovered = await(startEditLeg(edits.get(priority), true));
            if (recovered != null) answers[priority] = recovered;
            boolean canRetime = hasRoute(recovered);
            for (int i = 0; i < answers.length; i++) {
                var query = queries.get(i);
                if (i == priority || query == null || (answers[i] != null && !unanswered(answers[i]))) continue;
                if (canRetime && !query.isDone()) continue;
                TransportLeg ready = await(query);
                if (ready != null) {
                    answers[i] = ready;
                    canRetime |= hasRoute(ready);
                }
            }
        }

        private static boolean hasRoute(TransportLeg leg) {
            return leg != null && leg.route() != null && RouteStatus.FOUND.name().equals(leg.route().status());
        }

        private TransportLeg editAnswer(EditLeg edit, TransportLeg answer) {
            if (answer != null) return answer;
            TransportLeg estimate = editEstimate(edit);
            if (estimate == null) return null;
            Integer departure = ScheduleTimes.toMinutesOrNull(edit.departTime());
            ZonedDateTime departAt = departure == null ? null : TripCalendar.atLocalMinute(edit.date(), departure, zone);
            return departAt == null ? estimate
                    : unconfirmed(estimate, RouteStatus.UNAVAILABLE, null, BUDGET_EXCEEDED,
                            edit.from().placeId(), edit.to().placeId(), departAt);
        }

        private CompletableFuture<TransportLeg> startEditLeg(EditLeg edit, boolean retry) {
            TransportLeg estimate = editEstimate(edit);
            Integer departure = ScheduleTimes.toMinutesOrNull(edit.departTime());
            if (edit.date() == null || departure == null) return CompletableFuture.completedFuture(estimate);
            if (estimate == null) return startOfficialRailOrBus(edit, departure);
            if (!enabled()) return CompletableFuture.completedFuture(estimate);
            String hint = edit.modeHint();
            TravelMode mode = travelMode(hint != null && !ScheduleTuning.INTERCITY_LEG_MODES.contains(hint)
                    ? hint : estimate.mode());
            if (mode == null) return CompletableFuture.completedFuture(estimate);
            return leg(0, edit.date(), edit.from(), edit.to(), departure, estimate, mode, Need.FIXED, batch, retry);
        }

        private static TransportLeg editEstimate(EditLeg edit) {
            GeoUtils.TransportLeg estimate = edit.estimate();
            return estimate == null ? null
                    : new TransportLeg(estimate.mode(), estimate.durationMin(), estimate.distanceKm(), estimate.cost());
        }

        private CompletableFuture<TransportLeg> startOfficialRailOrBus(EditLeg edit, int departure) {
            RouteQuery query = officialRailOrBusQuery(edit.date(), departure, edit.from(), edit.to(), edit.modeHint());
            if (query == null) return CompletableFuture.completedFuture(null);
            Batch issued = batch;
            String key = "official-rail-or-bus|" + DayBuilder.hopKey(edit.from(), edit.to()) + "|"
                    + query.departAt() + "|" + edit.modeHint();
            return memoLeg(key, issued, false, () -> {
                RouteResult route = call(issued, () -> owner.engine.officialRailOrBus(query, issued.calls()));
                return route.status() == RouteStatus.FOUND
                        ? found(route, null, TravelMode.TRANSIT, edit.from().placeId(), edit.to().placeId(), query.departAt())
                        : null;
            });
        }

        /** 일정기가 한 구간을 고르는 방식 그대로 묻는다. 비교 러너가 쓴다. */
        TransportLeg legAt(LocalDate date, PlaceCandidate from, PlaceCandidate to, int departMin,
                           TransportLeg estimate, Need need) {
            if (!enabled()) return estimate;
            Instant began = begin();
            try {
                TransportLeg r = await(leg(0, date, from, to, departMin, estimate, null, need));
                return r == null ? estimate : r;
            } finally {
                end(began);
            }
        }

        private <T> T await(CompletableFuture<T> future) {
            return await(future, deadline);
        }

        private <T> T await(CompletableFuture<T> future, Instant until) {
            if (owner == null) return future.getNow(null);
            var activity = ACTIVITY.get();
            long end = System.nanoTime() + Math.max(0, Duration.between(owner.clock.instant(), until).toNanos());
            while (true) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                if (activity != null) activity.check();
                long left = end - System.nanoTime();
                long wait = activity == null ? left : Math.min(left, CANCELLATION_POLL_NANOS);
                try {
                    return future.get(Math.max(0, wait), TimeUnit.NANOSECONDS);
                } catch (TimeoutException e) {
                    if (end - System.nanoTime() > 0) continue;
                    stats.budgetSkips.incrementAndGet();
                    return null;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException();
                } catch (CancellationException e) {
                    return null;
                } catch (ExecutionException e) {
                    log.warn("trip route failed cause={}", e.getCause().getClass().getSimpleName());
                    return null;
                }
            }
        }

        /**
         * 두 장소 사이 한 구간. 같은 구간·같은 출발 시각은 일정 안에서 한 번만 묻는다.
         *
         * @param estimate    거리 추정. 경로를 받지 못하면 이것을 근거와 함께 돌려준다. null이면 앞서 본 추정을 쓴다
         * @param askAs       물을 수단. null이면 거리 추정의 수단이다
         * @param need        수단을 견줄지와 그 조건
         * @return 좌표나 교통수단이 없는 구간이면 null
         */
        private CompletableFuture<TransportLeg> leg(int dayNumber, LocalDate date, PlaceCandidate from,
                                                    PlaceCandidate to, int departMin, TransportLeg estimate,
                                                    TravelMode askAs, Need need) {
            return leg(dayNumber, date, from, to, departMin, estimate, askAs, need, batch, false);
        }

        private CompletableFuture<TransportLeg> leg(int dayNumber, LocalDate date, PlaceCandidate from,
                                                    PlaceCandidate to, int departMin, TransportLeg estimate,
                                                    TravelMode askAs, Need need, Batch issued, boolean retry) {
            String key = DayBuilder.hopKey(from, to);
            if (key == null) return CompletableFuture.completedFuture(null);
            EstimateKey estimateKey = new EstimateKey(date, key);
            if (estimate != null && askAs == null) estimates.putIfAbsent(estimateKey, estimate);
            TransportLeg base = estimate != null ? estimate : estimates.get(estimateKey);
            TravelMode mode = base == null ? null : askAs != null ? askAs : travelMode(base.mode());
            if (mode == null || !enabled()) return CompletableFuture.completedFuture(null);
            // 항공·선박도 TRANSIT으로 조회하지만 각각의 실제 승하차 근거가 필요하다.
            String memoKey = mode + "|" + base.mode() + "|" + need.key() + "|" + key + "|" + date + "|"
                    + (mode == TravelMode.TRANSIT ? departMin : 0);
            ZonedDateTime departAt = TripCalendar.atLocalMinute(date, departMin, zone);
            if (departAt == null) return CompletableFuture.completedFuture(null);
            if (!owner.clock.instant().isBefore(issued.until())) {
                var known = memo.get(memoKey);
                if (known == null || !known.result().isDone() || !reusable(known, issued, retry)) {
                    return CompletableFuture.completedFuture(skippedForBudget(base, from.placeId(), to.placeId(), departAt));
                }
            }
            GeoPoint a = point(from);
            GeoPoint b = point(to);
            Long fromId = from.placeId();
            Long toId = to.placeId();
            String where = (dayNumber > 0 ? dayNumber + "일차 " : "") + from.name() + " → " + to.name();
            var asked = memoLeg(memoKey, issued, retry, () -> ask(a, b, fromId, toId, departAt, mode, base,
                    where, need, issued));
            return mode == TravelMode.TRANSIT ? asked : asked.thenApply(l -> roadAt(l, departAt));
        }

        private CompletableFuture<TransportLeg> memoLeg(String key, Batch issued, boolean retry,
                                                         Supplier<TransportLeg> lookup) {
            return memo.compute(key, (ignored, known) -> {
                if (known != null && reusable(known, issued, retry)) {
                    stats.memoHits.incrementAndGet();
                    return known;
                }
                return new LegLookup(issued, issued.submit(owner.executor, lookup));
            }).result();
        }

        private boolean reusable(LegLookup known, Batch issued, boolean retry) {
            var result = known.result();
            if (!result.isDone()) return known.batch() == issued;
            if (result.isCompletedExceptionally()) return false;
            TransportLeg leg = result.getNow(null);
            if (unanswered(leg)) return known.batch() == issued && !retry;
            return leg == null || !owner.isRouteEvidenceOutdated(leg.route());
        }

        private TransportLeg skippedForBudget(TransportLeg estimate, Long fromId, Long toId, ZonedDateTime departAt) {
            stats.budgetSkips.incrementAndGet();
            return unconfirmed(estimate, RouteStatus.UNAVAILABLE, null, BUDGET_EXCEEDED, fromId, toId, departAt);
        }

        /** 시간표가 없는 도로 조회 메모에만 사용한다. */
        private static TransportLeg roadAt(TransportLeg leg, ZonedDateTime departAt) {
            TransportRoute r = leg == null ? null : leg.route();
            if (r == null || r.departAt() == null) return leg;
            Duration shift = Duration.between(OffsetDateTime.parse(r.departAt()), departAt.toOffsetDateTime());
            if (shift.isZero()) return leg;
            if (r.legs().stream().anyMatch(l -> !("WALK".equals(l.mode()) || "CAR".equals(l.mode())
                    || "TAXI".equals(l.mode()) || "BICYCLE".equals(l.mode())))) return null;
            String arrive = departAt.plusMinutes(leg.durationMin()).toOffsetDateTime().toString();
            List<TransportRoute.Leg> moved = r.legs().stream()
                    .map(l -> l.movedTo(plus(l.departAt(), shift, departAt.getZone()),
                            plus(l.arriveAt(), shift, departAt.getZone()))).toList();
            return new TransportLeg(leg.mode(), leg.durationMin(), leg.distanceKm(), leg.cost(),
                    r.movedTo(departAt.toOffsetDateTime().toString(), r.arriveAt() == null ? null : arrive, moved));
        }

        private static String plus(String iso, Duration shift, ZoneId zone) {
            return iso == null ? null : OffsetDateTime.parse(iso).plus(shift).atZoneSameInstant(zone).toOffsetDateTime().toString();
        }

        private static boolean unanswered(TransportLeg l) {
            return l != null && l.route() != null && RouteStatus.UNAVAILABLE.name().equals(l.route().status());
        }

        private TransportLeg ask(GeoPoint a, GeoPoint b, Long fromId, Long toId, ZonedDateTime departAt,
                                 TravelMode mode, TransportLeg estimate, String where, Need need,
                                 Batch issued) {
            if (!owner.clock.instant().isBefore(issued.until())) return skippedForBudget(estimate, fromId, toId, departAt);
            LegMode boarding = mode == TravelMode.TRANSIT ? boardingMode(estimate.mode()) : null;
            if (boarding != null) {
                RouteResult route = call(issued,
                        () -> owner.engine.boardingRoute(a, b, fromId, toId, departAt, boarding, issued.calls()));
                return route.status() == RouteStatus.FOUND ? found(route, estimate, mode, fromId, toId, departAt)
                        : unconfirmed(estimate, route.status(), route.providerId(), route.reason(), fromId, toId, departAt);
            }
            RouteResult r = call(new RouteQuery(a, b, departAt, mode), issued);
            boolean intercity = ScheduleTuning.INTERCITY_LEG_MODES.contains(estimate.mode());
            boolean taxiInCity = need.taxiAllowed() && mode == TravelMode.TRANSIT && !intercity;
            if (r.status() == RouteStatus.FOUND) {
                TransportLeg leg = found(r, estimate, mode, fromId, toId, departAt);
                if (mode != TravelMode.TRANSIT && !plausibleRoad(leg, a, b)) {
                    return unconfirmed(estimate, RouteStatus.NO_CONNECTION, r.providerId(), "implausible road route "
                            + leg.durationMin() + " min", fromId, toId, departAt);
                }
                // 배·비행기는 하루 몇 편이 보통이라 긴 기다림이 운행 끊김이 아니고, 택시로 대신할 수 없다.
                if (crossesWater(leg)) return leg;
                // 걷기만 나오는 것은 시간표가 끊긴 것인지 그 지역 노선 데이터가 없는 것인지 가를 수 없어, 갈 수 없다고 하지 않는다.
                boolean walkOnly = leg.route().legs().stream().allMatch(l -> "WALK".equals(l.mode()));
                if (mode == TravelMode.TRANSIT && walkOnly && leg.durationMin() > WALK_ONLY_MAX_MINUTES) {
                    String why = "only walking " + leg.durationMin() + " min; transit data may be missing";
                    if (taxiInCity) return noTransit(a, b, fromId, toId, departAt, estimate, where, r.providerId(), why,
                            true, issued);
                    return unconfirmed(estimate, RouteStatus.NOT_COVERED, r.providerId(), why, fromId, toId, departAt);
                }
                if (mode == TravelMode.TRANSIT && substantialDetour(leg, estimate)) {
                    stats.suspectDetours.incrementAndGet();
                    notes.add(where + ": 교통 경로 " + leg.durationMin() + "분(거리 추정 " + estimate.durationMin() + "분)");
                }
                if (intercity) return leg;
                if (mode == TravelMode.TAXI && need.taxiAllowed()) {
                    return chosenOverTaxi(leg, a, b, fromId, toId, departAt, estimate, need, issued);
                }
                if (mode != TravelMode.TRANSIT) return leg;
                return chosen(leg, a, b, fromId, toId, departAt, estimate, need, taxiInCity, issued);
            }
            if (r.status() == RouteStatus.NOT_COVERED && mode == TravelMode.TRANSIT && "BUS".equals(estimate.mode())
                    && !intercity && need.walkAllowed() && !need.burdened() && !need.timeCritical()
                    && GeoUtils.haversine(a.lat(), a.lng(), b.lat(), b.lng()) <= WALK_CANDIDATE_KM) {
                TransportLeg walk = onFoot(a, b, fromId, toId, departAt, estimate, issued);
                if (walk != null && RouteBasis.ROAD_NETWORK.name().equals(walk.route().basis())
                        && walk.durationMin() <= Math.min(25, estimate.durationMin() + ModeChooser.MIN_ADVANTAGE_MINUTES)) {
                    stats.walkAlternatives.incrementAndGet();
                    List<String> reasons = List.of("TRANSIT_TIMETABLE_UNVERIFIED");
                    return new TransportLeg(walk.mode(), walk.durationMin(), walk.distanceKm(), walk.cost(),
                            walk.route().withChoice(new TransportRoute.Choice(reasons, List.of())));
                }
            }
            if (r.status() == RouteStatus.NO_CONNECTION && mode == TravelMode.TRANSIT) {
                return noTransit(a, b, fromId, toId, departAt, estimate, where, r.providerId(),
                        "no transit connection: " + Objects.toString(r.reason(), ""), taxiInCity, issued);
            }
            var failed = unconfirmed(estimate, r.status(), r.providerId(), r.reason(), fromId, toId, departAt);
            if (mode != TravelMode.TRANSIT || r.status() != RouteStatus.UNAVAILABLE || r.providerId() == null
                    || Thread.currentThread().isInterrupted() || !owner.clock.instant().isBefore(issued.until())) return failed;
            // summarize가 선택한 첫 실패만 인정한다. 뒤의 다른 시도에서 근거를 빌리지 않는다.
            return r.attempts().stream().filter(a1 -> a1.status() == r.status()).findFirst()
                    .filter(attempt -> r.providerId().equals(attempt.providerId()) && attempt.completedCall())
                    .map(ProviderAttempt::dataVersion)
                    .map(version -> new TransportLeg(failed.mode(), failed.durationMin(), failed.distanceKm(),
                            failed.cost(), failed.route(), version)).orElse(failed);
        }

        static boolean substantialDetour(TransportLeg leg, TransportLeg estimate) {
            return leg.durationMin() - estimate.durationMin() >= DETOUR_MIN_EXTRA_MINUTES
                    && leg.durationMin() >= (long) estimate.durationMin() * DETOUR_FACTOR;
        }

        /**
         * 대중교통 경로와 견줄 만한 다른 수단(수단을 정하지 않은 여행의 택시, 가까운 거리의 도보)을 물어 여행자 조건에 맞는
         * 것을 고른다. 택시는 거리 추정으로도 이길 여지가 없으면 묻지 않는다.
         */
        private TransportLeg chosen(TransportLeg transit, GeoPoint a, GeoPoint b, Long fromId, Long toId,
                                    ZonedDateTime departAt, TransportLeg estimate, Need need, boolean taxiInCity,
                                    Batch issued) {
            if (!need.compare() || transit.route() == null) return transit;
            ModeChooser.Traveler t = traveler(need);
            List<ModeChooser.Candidate> options = new ArrayList<>();
            options.add(new ModeChooser.Candidate("TRANSIT", transit, 1, null));
            if (taxiInCity) {
                TransportLeg guess = screeningTaxi(estimate);
                if (ModeChooser.worthAsking(options.getFirst(),
                        new ModeChooser.Candidate("TAXI", guess, TAXI_SEATS, guess.cost()), t)) {
                    TransportLeg byCar = byTaxi(a, b, fromId, toId, departAt, estimate, issued);
                    if (byCar != null) options.add(new ModeChooser.Candidate("TAXI", byCar, TAXI_SEATS, guess.cost()));
                }
            }
            if (transit.route().legs().stream().anyMatch(l -> !"WALK".equals(l.mode()))) {
                addWalk(options, a, b, fromId, toId, departAt, estimate, need, issued);
            }
            return decided(options, t);
        }

        /**
         * 수단을 정하지 않은 여행이 택시로 잡은 가까운 구간. 혼자·둘이 다니면 대중교통이, 아주 가까우면 걷기가 나을 수 있어
         * 거리 추정으로 이길 여지가 있을 때만 대중교통을 묻는다. 택시를 고른 여행은 걷기와만 견준다.
         */
        private TransportLeg chosenOverTaxi(TransportLeg taxi, GeoPoint a, GeoPoint b, Long fromId, Long toId,
                                            ZonedDateTime departAt, TransportLeg estimate, Need need, Batch issued) {
            if (taxi.route() == null) return taxi;
            ModeChooser.Traveler t = traveler(need);
            List<ModeChooser.Candidate> options = new ArrayList<>();
            options.add(new ModeChooser.Candidate("TAXI", taxi, TAXI_SEATS, estimate.cost()));
            if (!t.prefersTaxi()) {
                double km = estimate.distanceKm() == null ? 0 : estimate.distanceKm().doubleValue();
                TransportLeg guess = DayBuilder.busLeg(km, estimate.distanceKm());
                if (ModeChooser.worthAsking(options.getFirst(),
                        new ModeChooser.Candidate("TRANSIT", guess, 1, guess.cost()), t)) {
                    TransportLeg transit = usableTransit(a, b, fromId, toId, departAt, guess, issued);
                    if (transit != null) options.add(new ModeChooser.Candidate("TRANSIT", transit, 1, null));
                }
            }
            addWalk(options, a, b, fromId, toId, departAt, estimate, need, issued);
            return decided(options, t);
        }

        private ModeChooser.Traveler traveler(Need need) {
            return new ModeChooser.Traveler(partySize, dayBudgetWon, taxiFareCapWon, need.burdened(),
                    need.timeCritical(), "taxi".equals(need.pref()));
        }

        private void addWalk(List<ModeChooser.Candidate> options, GeoPoint a, GeoPoint b, Long fromId, Long toId,
                             ZonedDateTime departAt, TransportLeg estimate, Need need, Batch issued) {
            if (!need.walkAllowed() || GeoUtils.haversine(a.lat(), a.lng(), b.lat(), b.lng()) > WALK_CANDIDATE_KM) return;
            TransportLeg walk = onFoot(a, b, fromId, toId, departAt, estimate, issued);
            if (walk != null) options.add(new ModeChooser.Candidate("WALK", walk, 1, null));
        }

        private TransportLeg decided(List<ModeChooser.Candidate> options, ModeChooser.Traveler t) {
            TransportLeg base = options.getFirst().leg();
            if (options.size() == 1) return base;
            ModeChooser.Decision d = ModeChooser.choose(options, t);
            TransportLeg pick = d.chosen().leg();
            if (d.chosen() != options.getFirst()) {
                if ("TAXI".equals(d.chosen().mode())) stats.taxiAlternatives.incrementAndGet();
                if ("WALK".equals(d.chosen().mode())) stats.walkAlternatives.incrementAndGet();
                if ("TRANSIT".equals(d.chosen().mode())) stats.transitAlternatives.incrementAndGet();
            }
            return new TransportLeg(pick.mode(), pick.durationMin(), pick.distanceKm(), pick.cost(),
                    pick.route().withChoice(new TransportRoute.Choice(d.reasons(), d.alternatives())));
        }

        /** 대중교통 경로가 쓸 만할 때만(그 시각 운행이 있고, 걷기만이 아니며, 데이터 공백으로 돌아가지 않을 때) 돌려준다. */
        private TransportLeg usableTransit(GeoPoint a, GeoPoint b, Long fromId, Long toId, ZonedDateTime departAt,
                                           TransportLeg guess, Batch issued) {
            RouteResult r = call(new RouteQuery(a, b, departAt, TravelMode.TRANSIT), issued);
            if (r.status() != RouteStatus.FOUND) return null;
            TransportLeg leg = found(r, guess, TravelMode.TRANSIT, fromId, toId, departAt);
            if (crossesWater(leg) || leg.route().legs().stream().allMatch(l -> "WALK".equals(l.mode()))) return null;
            return leg;
        }

        /**
         * 택시를 물을지 미리 볼 때 쓰는 낙관적 추정. 시외 구간까지 시내 속도로 잡으면 이길 택시를 묻지도 않는다. 요금은 거리 요금
         * 추정 그대로다.
         */
        static TransportLeg screeningTaxi(TransportLeg estimate) {
            TransportLeg base = DayBuilder.taxiLeg(estimate.distanceKm());
            double km = estimate.distanceKm() == null ? 0 : estimate.distanceKm().doubleValue();
            int optimistic = (int) Math.ceil(SCREENING_TAXI_START_MINUTES + km / SCREENING_TAXI_KMH * 60);
            return new TransportLeg("TAXI", optimistic, base.distanceKm(), base.cost());
        }

        private TransportLeg byTaxi(GeoPoint a, GeoPoint b, Long fromId, Long toId, ZonedDateTime departAt,
                                    TransportLeg estimate, Batch issued) {
            RouteResult taxi = call(new RouteQuery(a, b, departAt, TravelMode.TAXI), issued);
            if (taxi.status() != RouteStatus.FOUND) return null;
            TransportLeg byCar = found(taxi, DayBuilder.taxiLeg(estimate.distanceKm()), TravelMode.TAXI, fromId, toId,
                    departAt);
            return crossesWater(byCar) || !plausibleRoad(byCar, a, b) ? null : byCar;
        }

        private TransportLeg onFoot(GeoPoint a, GeoPoint b, Long fromId, Long toId, ZonedDateTime departAt,
                                    TransportLeg estimate, Batch issued) {
            RouteResult walk = call(new RouteQuery(a, b, departAt, TravelMode.WALK), issued);
            if (walk.status() != RouteStatus.FOUND) return null;
            TransportLeg guess = new TransportLeg("WALK", estimate.durationMin(), estimate.distanceKm(), BigDecimal.ZERO);
            TransportLeg leg = found(walk, guess, TravelMode.WALK, fromId, toId, departAt);
            return crossesWater(leg) ? null : leg;
        }

        /**
         * 그 시각 대중교통이 없는 구간. 수단을 정하지 않은 여행의 도시 안 구간은 택시로 묻는다. 그 밖에는 수단을 바꾸지 않고
         * 이 시각에는 갈 수 없다고 표시해, 일정이 이 구간을 피해 다시 짓게 한다.
         */
        private TransportLeg noTransit(GeoPoint a, GeoPoint b, Long fromId, Long toId, ZonedDateTime departAt,
                                       TransportLeg estimate, String where, String transitProvider, String why,
                                       boolean byTaxi, Batch issued) {
            RouteResult taxi = byTaxi ? call(new RouteQuery(a, b, departAt, TravelMode.TAXI), issued) : null;
            TransportLeg guess = DayBuilder.taxiLeg(estimate.distanceKm());
            TransportLeg byCar = taxi != null && taxi.status() == RouteStatus.FOUND
                    ? found(taxi, guess, TravelMode.TAXI, fromId, toId, departAt) : null;
            // 배를 타야 닿는 곳은 택시로 바꿀 수 없어 그 시각 갈 수 없는 구간이다.
            boolean overWater = byCar != null && (crossesWater(byCar) || !plausibleRoad(byCar, a, b));
            if (!byTaxi || overWater) {
                stats.unreachable.incrementAndGet();
                notes.add(where + ": 그 시각 대중교통이 없어 일정을 다시 맞춤");
                TransportLeg leg = unconfirmed(estimate, RouteStatus.NO_CONNECTION, transitProvider, why, fromId, toId,
                        departAt);
                return new TransportLeg(leg.mode(), leg.durationMin(), leg.distanceKm(), leg.cost(),
                        leg.route().markedUnreachable());
            }
            stats.taxiFallbacks.incrementAndGet();
            notes.add(where + ": 그 시각 대중교통이 이어지지 않아 택시로 계산");
            if (byCar != null) {
                return new TransportLeg("TAXI", byCar.durationMin(), byCar.distanceKm(), byCar.cost(),
                        byCar.route().withNote(clip(why)).withChoice(new TransportRoute.Choice(
                                List.of("NO_TRANSIT_SERVICE"), List.of())));
            }
            return unconfirmed(guess, RouteStatus.NO_CONNECTION, transitProvider, why, fromId, toId, departAt);
        }

        private static boolean crossesWater(TransportLeg leg) {
            return leg.route() != null && leg.route().legs().stream()
                    .anyMatch(l -> "FERRY".equals(l.mode()) || "AIR".equals(l.mode()));
        }

        private static boolean plausibleRoad(TransportLeg leg, GeoPoint a, GeoPoint b) {
            double km = GeoUtils.haversine(a.lat(), a.lng(), b.lat(), b.lng());
            return leg.durationMin() > 0 ? km / (leg.durationMin() / 60.0) <= MAX_ROAD_KMH : km < 1;
        }

        /** 차례를 기다리는 동안 그 조회를 낸 묶음의 기한이 지나면 묻지 않는다. 버려진 조회가 다음 날 몫을 쓰지 않게 한다. */
        private RouteResult call(RouteQuery q, Batch issued) {
            return call(issued, () -> owner.engine.route(q, issued.calls()));
        }

        private RouteResult call(Batch issued, Supplier<RouteResult> lookup) {
            long started = System.nanoTime();
            try {
                if (Thread.currentThread().isInterrupted()) {
                    return RouteResult.of(RouteStatus.UNAVAILABLE, null, "interrupted");
                }
                if (!owner.clock.instant().isBefore(issued.until())) {
                    stats.budgetSkips.incrementAndGet();
                    return RouteResult.of(RouteStatus.UNAVAILABLE, null, BUDGET_EXCEEDED);
                }
                RouteResult r = lookup.get();
                stats.record(r);
                return r;
            } catch (RuntimeException e) {
                log.warn("trip route engine error cause={}", e.getClass().getSimpleName());
                return RouteResult.of(RouteStatus.UNAVAILABLE, null, "engine error " + e.getClass().getSimpleName());
            } finally {
                stats.routeLookupNanos.addAndGet(System.nanoTime() - started);
            }
        }

        /** @param asked 물은 수단. 도로 경로는 토막 수단과 상관없이 이 수단 이름을 쓴다 */
        private TransportLeg found(RouteResult r, TransportLeg estimate, TravelMode asked, Long fromId, Long toId,
                                   ZonedDateTime departAt) {
            RouteItinerary best = r.earliestArrival().orElseThrow();
            int elapsed = RouteTiming.minutes(departAt.toOffsetDateTime(), best.arrival());
            int minutes = Math.max(best.durationMinutes(), elapsed)
                    + (int) Math.ceil(best.endpointGapMeters() / GAP_WALK_METERS_PER_MINUTE);
            long moving = best.legs().stream().mapToLong(RouteLeg::durationSeconds).sum();
            Integer wait = best.usesTransit() && best.endpointGapMeters() == 0 ? RouteTiming.waiting(minutes, moving) : null;
            BigDecimal km = distanceKm(best, estimate);
            RouteSource src = best.source();
            String validUntil = src.validity() != null && src.validity().until() != null
                    ? src.validity().until().toString()
                    : src.expiresAt() == null ? null : src.expiresAt().toString();
            String checkedAt = owner.clock.instant().toString();
            String mode = modeOf(estimate == null ? null : estimate.mode(), asked, best);
            TransportRoute.Fare fare = fareOf(best, estimate, asked, mode, departAt, r.providerId(), checkedAt);
            TransportRoute route = new TransportRoute(RouteConfidence.of(r).name(), src.basis().name(),
                    RouteStatus.FOUND.name(), r.providerId(), answeredVersion(r), fromId, toId,
                    departAt.toOffsetDateTime().toString(), departAt.plusMinutes(minutes).toOffsetDateTime().toString(),
                    wait, best.transfers(), best.legs().stream().map(Session::legOf).toList(), fare, checkedAt,
                    validUntil, clip(r.reason()), clip(src.attribution()), false);
            return new TransportLeg(mode, minutes, km, fare.totalWon(), route);
        }

        /** 답을 낸 공급자가 조회할 때 쓴 데이터 판. 조회 중 판이 바뀌었거나 모르면 null이다. */
        private static String answeredVersion(RouteResult r) {
            return r.attempts().stream()
                    .filter(a -> a.status() == RouteStatus.FOUND && Objects.equals(a.providerId(), r.providerId()))
                    .map(ProviderAttempt::dataVersion).filter(Objects::nonNull).findFirst().orElse(null);
        }

        /**
         * 경로를 받지 못한 구간. 시간·요금은 거리 추정이다. 추정 요금은 추정한 수단(차·도보)의 요금이라 근거를 추정으로 적는다.
         */
        private TransportLeg unconfirmed(TransportLeg estimate, RouteStatus status, String provider, String reason,
                                         Long fromId, Long toId, ZonedDateTime departAt) {
            String checkedAt = owner.clock.instant().toString();
            TransportRoute.Fare fare = "BUS".equals(estimate.mode()) || boardingMode(estimate.mode()) != null
                    ? TransportRoute.Fare.unknown(TransportRoute.Fare.PERSON, provider, checkedAt)
                    : estimatedFare(estimate, checkedAt);
            TransportRoute route = new TransportRoute(RouteConfidence.UNAVAILABLE.name(), null, status.name(), provider,
                    null, fromId, toId, departAt.toOffsetDateTime().toString(), null, null, null, List.of(),
                    fare, checkedAt, null, clip(reason));
            return new TransportLeg(estimate.mode(), estimate.durationMin(), estimate.distanceKm(), fare.totalWon(), route);
        }

        /**
         * 구간 한 단위의 요금. 공급자가 준 요금이 있으면 그것이고, 없으면 수단마다 아는 만큼만 적는다. 대중교통 요금을 모르면
         * 금액을 지어내지 않고 모름으로 둔다(차 요금 추정은 대중교통 요금이 아니다).
         *
         * @param mode 스텝에 적을 수단 이름
         */
        private TransportRoute.Fare fareOf(RouteItinerary best, TransportLeg estimate, TravelMode asked, String mode,
                                           ZonedDateTime departAt, String provider, String checkedAt) {
            if ("WALK".equals(mode)) {
                return TransportRoute.Fare.of(BigDecimal.ZERO, null, TransportRoute.Fare.PERSON, "FREE", "walk",
                        checkedAt, null, List.of());
            }
            List<Fare> tickets = new ArrayList<>();
            Fare taxi = null;
            List<Fare> tolls = new ArrayList<>();
            for (Fare f : best.fares()) {
                switch (f.kind()) {
                    case TICKET -> tickets.add(f);
                    case TAXI_TABLE, TAXI_ESTIMATE -> taxi = f;
                    case TOLL -> tolls.add(f);
                }
            }
            String validUntil = best.source().validity() != null && best.source().validity().until() != null
                    ? best.source().validity().until().toString() : null;
            if (asked == TravelMode.TRANSIT) {
                // 경로 전체 요금을 한 번에 주는 공급자(TfL)는 운영기관 자료면 확정 운임이다. 통화가 섞이면 더하지 않는다.
                if (!tickets.isEmpty() && tickets.stream().map(Fare::currency).distinct().count() == 1) {
                    Fare whole = new Fare(tickets.stream().map(Fare::amount).reduce(BigDecimal.ZERO, BigDecimal::add),
                            tickets.getFirst().currency(), Fare.Kind.TICKET);
                    boolean confirmed = best.source().officialData() && (best.source().basis() == RouteBasis.REALTIME
                            || best.source().basis() == RouteBasis.OFFICIAL_SCHEDULE);
                    return TransportRoute.Fare.of(whole.amount(), whole.currency(), TransportRoute.Fare.PERSON,
                            confirmed ? "CONFIRMED" : "PUBLIC_DATA", provider, checkedAt, validUntil, List.of());
                }
                TransportRoute.Fare rides = rideFares(best, provider, checkedAt, validUntil);
                if (rides != null) return rides;
                // 도시 간 이동은 대표 요금표 추정(IntercityLegs)이 있어 그 근거로 남긴다.
                if (estimate != null && ScheduleTuning.INTERCITY_LEG_MODES.contains(estimate.mode())
                        && boardingMode(estimate.mode()) == null
                        && estimate.cost() != null) {
                    return estimatedFare(estimate, checkedAt);
                }
                return TransportRoute.Fare.unknown(TransportRoute.Fare.PERSON, provider, checkedAt);
            }
            List<String> excludes = new ArrayList<>();
            if (tolls.isEmpty()) excludes.add("TOLL");
            if (asked == TravelMode.TAXI) {
                if (taxi == null) return TransportRoute.Fare.unknown(TransportRoute.Fare.VEHICLE, provider, checkedAt);
                String basis = taxi.kind() == Fare.Kind.TAXI_TABLE ? "OFFICIAL_TABLE" : "ESTIMATED";
                if (taxi.kind() == Fare.Kind.TAXI_TABLE) {
                    excludes.add("TIME_CHARGE");
                    if (nightFare(departAt)) {
                        excludes.add("NIGHT_SURCHARGE");
                        basis = "ESTIMATED";
                    }
                }
                BigDecimal amount = plusSameCurrency(taxi, tolls, excludes);
                return TransportRoute.Fare.of(amount, taxi.currency(), TransportRoute.Fare.VEHICLE, basis, provider,
                        checkedAt, null, excludes);
            }
            // 렌터카·자가용은 거리 추정 유류비다. 대여료는 구간마다 들지 않아 더하지 않고, 렌터카인지 몰라 빠진 항목으로 적는다.
            excludes.add("PARKING");
            excludes.add("RENTAL_FEE");
            if (estimate.cost() == null) return TransportRoute.Fare.unknown(TransportRoute.Fare.VEHICLE, provider, checkedAt);
            BigDecimal amount = plusSameCurrency(new Fare(estimate.cost(), "KRW", Fare.Kind.TOLL), tolls, excludes);
            return TransportRoute.Fare.of(amount, "KRW", TransportRoute.Fare.VEHICLE, "ESTIMATED", "distance estimate",
                    checkedAt, null, excludes);
        }

        /**
         * 탈 것마다 붙은 승차권의 합. 일부 탈 것만 요금을 알면 아는 금액을 쓰고 빠진 항목(UNPRICED_RIDE)으로 적어 전체 요금이
         * 아님을 남긴다. 통화가 섞이면 한 금액으로 더할 수 없어 모르는 것으로 둔다. 아는 탈 것이 없으면 null이다.
         */
        static TransportRoute.Fare rideFares(RouteItinerary best, String provider, String checkedAt, String validUntil) {
            List<Fare> known = best.legs().stream().filter(l -> l.mode().isTransit() && l.fare() != null)
                    .map(RouteLeg::fare).toList();
            if (known.isEmpty() || known.stream().map(Fare::currency).distinct().count() != 1) return null;
            long rides = best.legs().stream().filter(l -> l.mode().isTransit()).count();
            String basis = known.stream().map(f -> basisOf(f.kind())).reduce("CONFIRMED", Session::weakest);
            List<String> sources = known.stream().map(Fare::source).filter(Objects::nonNull).distinct().toList();
            BigDecimal amount = known.stream().map(Fare::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
            List<String> excludes = known.size() < rides ? List.of("UNPRICED_RIDE") : List.of();
            return TransportRoute.Fare.of(amount, known.getFirst().currency(), TransportRoute.Fare.PERSON, basis,
                    sources.isEmpty() ? provider : String.join("+", sources), checkedAt, validUntil, excludes);
        }

        /** 통행료를 같은 통화일 때만 더한다. 다른 통화 통행료는 금액에서 빼고 빠진 항목으로 적는다. */
        private static BigDecimal plusSameCurrency(Fare base, List<Fare> tolls, List<String> excludes) {
            BigDecimal amount = base.amount();
            for (Fare t : tolls) {
                if (Objects.equals(t.currency(), base.currency())) amount = amount.add(t.amount());
                else if (!excludes.contains("TOLL")) excludes.add("TOLL");
            }
            return amount;
        }

        private boolean nightFare(ZonedDateTime departAt) {
            int at = departAt.getHour() * 60 + departAt.getMinute();
            return at >= NIGHT_FARE_FROM_MIN || at < NIGHT_FARE_UNTIL_MIN;
        }

        /** 거리 추정 요금(원). 차·택시는 한 대마다, 그 밖(대중교통·도시 간 열차·비행기)은 사람마다 든다. */
        static TransportRoute.Fare estimatedFare(TransportLeg estimate, String checkedAt) {
            String per = PartyCosts.fareUnit(estimate.mode());
            if (estimate.cost() == null) return TransportRoute.Fare.unknown(per, "distance estimate", checkedAt);
            return TransportRoute.Fare.of(estimate.cost(), "KRW", per, "ESTIMATED", "distance estimate", checkedAt,
                    null, List.of());
        }

        private static TransportRoute.Leg legOf(RouteLeg l) {
            RouteLeg.Boarding b = l.boarding();
            Fare f = l.fare();
            return new TransportRoute.Leg(l.mode().name(), l.line(), l.operator(), l.fromName(), l.toName(),
                    l.departure() == null ? null : l.departure().toString(),
                    l.arrival() == null ? null : l.arrival().toString(),
                    (int) Math.ceil(l.durationSeconds() / 60.0),
                    b == null ? null : b.headsign(), b == null ? null : b.routeId(), b == null ? null : b.tripId(),
                    b == null ? null : b.agencyId(), b == null ? null : b.agencyUrl(),
                    b == null ? null : b.fromStopId(), b == null ? null : b.toStopId(),
                    b == null ? null : b.fromPlatform(), b == null ? null : b.serviceDate(),
                    b == null ? null : b.trainNumber(), l.distanceMeters(),
                    f == null ? null : f.amount(), f == null ? null : f.currency(), f == null ? null : basisOf(f.kind()),
                    l.routeType(), l.conditions(), l.durationSeconds(), l.realtime(), b == null ? null : b.toPlatform(), l.polyline6());
        }

        /** 승차권 종류를 요금 근거 이름으로. 여러 토막이면 가장 약한 근거가 경로 전체 근거다. */
        static String basisOf(Fare.Kind kind) {
            return switch (kind) {
                case TICKET_OFFICIAL -> "CONFIRMED";
                case TICKET_TABLE, TAXI_TABLE -> "OFFICIAL_TABLE";
                case TICKET -> "PUBLIC_DATA";
                default -> "ESTIMATED";
            };
        }

        private static final List<String> BASIS_STRENGTH = List.of("CONFIRMED", "OFFICIAL_TABLE", "PUBLIC_DATA",
                "ESTIMATED");

        static String weakest(String a, String b) {
            return BASIS_STRENGTH.indexOf(a) >= BASIS_STRENGTH.indexOf(b) ? a : b;
        }

        private static GeoPoint point(PlaceCandidate c) {
            double[] p = CandidateGeo.coordsOf(c);
            return new GeoPoint(p[0], p[1]);
        }

        private static String clip(String s) {
            return s == null || s.length() <= NOTE_MAX ? s : s.substring(0, NOTE_MAX);
        }
    }

    private static LegMode boardingMode(String plannerMode) {
        if ("FLIGHT".equals(plannerMode)) return LegMode.AIR;
        if ("FERRY".equals(plannerMode)) return LegMode.FERRY;
        return null;
    }

    /**
     * 플래너 수단 이름을 경로 엔진 수단으로 바꾼다.
     *
     * @return 묻지 않는 수단이면 null
     */
    static TravelMode travelMode(String plannerMode) {
        if (plannerMode == null) return null;
        return switch (plannerMode) {
            case "WALK" -> TravelMode.WALK;
            case "CAR", "DRIVE" -> TravelMode.CAR;
            case "TAXI" -> TravelMode.TAXI;
            case "BIKE" -> TravelMode.BICYCLE;
            default -> TravelMode.TRANSIT;
        };
    }

    /**
     * 스텝에 적을 수단 이름. 도시 간 구간은 이름이 구간 종류를 뜻해(거리 예산·저장 변환) 바꾸지 않고, 실제로 탄 수단은
     * 경로 근거에 둔다. 차·택시·도보로 물은 구간은 물은 수단이다(차 경로에 배가 끼어도 렌터카 구간이다). 대중교통은 가장
     * 오래 탄 수단이고, 걷기만 하면 도보다.
     */
    static String modeOf(String plannerMode, TravelMode asked, RouteItinerary it) {
        if (plannerMode != null && ScheduleTuning.INTERCITY_LEG_MODES.contains(plannerMode)) return plannerMode;
        switch (asked) {
            case TAXI -> {
                return "TAXI";
            }
            case CAR -> {
                return "DRIVE".equals(plannerMode) ? plannerMode : "CAR";
            }
            case WALK -> {
                return "WALK";
            }
            case BICYCLE -> {
                return "BIKE";
            }
            default -> {
            }
        }
        RouteLeg longest = it.legs().stream().filter(l -> l.mode().isTransit())
                .max(java.util.Comparator.comparingInt(RouteLeg::durationSeconds)).orElse(null);
        if (longest == null) return it.legs().isEmpty() ? plannerMode : "WALK";
        return switch (longest.mode()) {
            case BUS -> "BUS";
            case SUBWAY, TRAM -> "SUBWAY";
            case RAIL -> "TRAIN";
            case FERRY -> "FERRY";
            case AIR -> "FLIGHT";
            default -> "BUS";
        };
    }

    private static BigDecimal distanceKm(RouteItinerary it, TransportLeg estimate) {
        if (it.legs().isEmpty() || it.legs().stream().anyMatch(l -> l.distanceMeters() == null)) {
            return estimate == null ? null : estimate.distanceKm();
        }
        int meters = it.legs().stream().mapToInt(RouteLeg::distanceMeters).sum();
        return BigDecimal.valueOf(meters / 1000.0).setScale(2, RoundingMode.HALF_UP);
    }

    /** 일정 하나의 경로 조회 기록. 평가가 공급자별 호출 수·캐시 적중률을 읽는다. */
    public static final class Stats {
        private final Map<String, AtomicLong> providerCalls = new ConcurrentHashMap<>();
        private final Map<String, AtomicLong> cacheHits = new ConcurrentHashMap<>();
        private final Map<String, AtomicLong> statuses = new ConcurrentHashMap<>();
        final AtomicLong memoHits = new AtomicLong();
        final AtomicLong budgetSkips = new AtomicLong();
        final AtomicLong taxiFallbacks = new AtomicLong();
        final AtomicLong taxiAlternatives = new AtomicLong();
        final AtomicLong walkAlternatives = new AtomicLong();
        final AtomicLong transitAlternatives = new AtomicLong();
        final AtomicLong unreachable = new AtomicLong();
        final AtomicLong suspectDetours = new AtomicLong();
        final AtomicLong retimes = new AtomicLong();
        final AtomicLong elapsedMillis = new AtomicLong();
        final AtomicLong routeQueueNanos = new AtomicLong();
        final AtomicLong routeLookupNanos = new AtomicLong();
        final AtomicLong deadlineReuses = new AtomicLong();

        /** 거리 추정으로 지은 구간을 그 출발 시각에 실제로 물었을 때 걸리는 시간과의 차(분, 실제-추정). */
        private final List<Integer> estimateGaps = java.util.Collections.synchronizedList(new ArrayList<>());

        void compareEstimate(DayBuilder.Hop hop, TransportLeg answer) {
            if (answer == null || hop.leg().route() != null || answer.route() == null
                    || !RouteStatus.FOUND.name().equals(answer.route().status())) return;
            estimateGaps.add(answer.durationMin() - hop.leg().durationMin());
        }

        void record(RouteResult r) {
            statuses.computeIfAbsent(r.status().name(), k -> new AtomicLong()).incrementAndGet();
            for (ProviderAttempt a : r.attempts()) {
                if (!a.fromCache() && a.origin() != ProviderAttempt.Origin.CALLED
                        && a.origin() != ProviderAttempt.Origin.ABORTED) continue;
                (a.fromCache() ? cacheHits : providerCalls).computeIfAbsent(a.providerId(), k -> new AtomicLong())
                        .incrementAndGet();
            }
        }

        public Map<String, Object> summary() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("providerCalls", counts(providerCalls));
            out.put("cacheHits", counts(cacheHits));
            out.put("statuses", counts(statuses));
            out.put("memoHits", memoHits.get());
            out.put("budgetSkips", budgetSkips.get());
            out.put("taxiFallbacks", taxiFallbacks.get());
            out.put("taxiAlternatives", taxiAlternatives.get());
            out.put("walkAlternatives", walkAlternatives.get());
            out.put("transitAlternatives", transitAlternatives.get());
            out.put("unreachable", unreachable.get());
            out.put("suspectDetours", suspectDetours.get());
            out.put("retimes", retimes.get());
            out.put("routingMs", elapsedMillis.get());
            out.put("routeQueueSumMs", TimeUnit.NANOSECONDS.toMillis(routeQueueNanos.get()));
            out.put("routeLookupSumMs", TimeUnit.NANOSECONDS.toMillis(routeLookupNanos.get()));
            out.put("deadlineReuses", deadlineReuses.get());
            synchronized (estimateGaps) {
                out.put("estimateGaps", List.copyOf(estimateGaps));
            }
            return out;
        }

        private static Map<String, Long> counts(Map<String, AtomicLong> m) {
            Map<String, Long> out = new TreeMap<>();
            m.forEach((k, v) -> out.put(k, v.get()));
            return out;
        }
    }
}
