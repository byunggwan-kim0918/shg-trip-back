package com.shg.trip.shgtrip.domain.routing;

import com.shg.trip.shgtrip.domain.routing.ProviderAttempt.Origin;
import com.shg.trip.shgtrip.domain.routing.provider.DirectTimetableProvider;
import com.shg.trip.shgtrip.domain.routing.provider.OtpRouteProvider;
import com.shg.trip.shgtrip.global.util.GeoUtils;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 좌표 두 개 사이 실제 경로를 공급자 우선순위대로 묻는다.
 * 실제 경로를 못 받으면 추정하지 않고 상태로 돌려준다. 추정 이동시간은 호출부의 몫이다.
 */
@Slf4j
@Service
public class RouteEngine {

    /** 이만큼 가까우면 접근·도착 구간 없이 같은 곳으로 본다. */
    private static final double SAME_PLACE_METERS = 80;
    /** 접근·열차·도착을 이어 붙이는 도시 간 경로까지 한 번의 조회가 끝나야 하는 시간. 넘으면 남은 공급자는 묻지 않는다. */
    private static final Duration ROUTE_DEADLINE = Duration.ofSeconds(40);
    /**
     * 일정 기한에 걸려 끊긴 질의도 공급자가 이만큼 받고 답하지 못했으면 장애로 센다. 자체 OTP의 넓은 탐색 한 번이 끝나는
     * 시간이라 정상 서버는 이 안에 답한다.
     */
    private static final Duration FAILURE_MIN_WAIT = Duration.ofSeconds(3);
    private static final String VERSION_CHANGED = "routing data version changed";

    /** 조회 한 번 동안 공유하는 외부 호출 수와 기한. */
    private record Call(CallAllowance allowance, java.time.Instant deadline) {}

    private final RouteProviderRegistry registry;
    private final RouteCache cache;
    private final ProviderCallBudget budget;
    private final ProviderHealth health;
    private final Clock clock;
    private final MeterRegistry meters;
    private final int coordinateDecimals;
    private final boolean enabled;
    private record Lookup(RouteResult result, Origin origin) {
        static Lookup cached(RouteResult result) { return new Lookup(result, Origin.CACHE); }
        static Lookup skipped(RouteProvider provider, String reason) {
            return new Lookup(RouteResult.of(RouteStatus.UNAVAILABLE, provider.id(), reason), Origin.NOT_SENT);
        }
    }

    private static final class SharedQuery {
        // 공급자 작업만 쓴다. 대기자가 중단돼도 진행 중인 호출은 완료 근거가 아니다.
        volatile Origin origin = Origin.NOT_SENT;
        final FutureTask<RouteResult> task;
        final java.time.Instant deadline;
        // 등록과 해제는 같은 키의 inFlight.compute 안에서만 한다.
        int waiters;

        SharedQuery(java.time.Instant deadline, java.util.function.Function<SharedQuery, RouteResult> lookup) {
            this.deadline = deadline;
            task = new FutureTask<>(() -> lookup.apply(this));
        }
    }

    private final Map<String, SharedQuery> inFlight = new ConcurrentHashMap<>();
    /** 동시 질의 상한을 둔 공급자의 자리. 먼저 기다린 질의가 먼저 묻는다. */
    private final Map<String, Semaphore> slots = new ConcurrentHashMap<>();
    /** 공급자 자리까지 확보한 실제 조회의 앱 전체 동시 상한. */
    private final Semaphore activeCalls = new Semaphore(8, true);
    private final Map<String, ScheduleVerifier> verifiers;

    @Autowired
    public RouteEngine(RouteProviderRegistry registry, RouteCache cache, ProviderCallBudget budget,
                       RoutingProperties properties, ObjectProvider<MeterRegistry> meters, Clock clock,
                       List<ScheduleVerifier> verifiers) {
        this.verifiers = verifiers.stream().collect(java.util.stream.Collectors.toMap(ScheduleVerifier::id, v -> v));
        this.registry = registry;
        this.cache = cache;
        this.budget = budget;
        this.health = new ProviderHealth(properties.breakerFailures(), properties.breakerOpen(), clock);
        this.clock = clock;
        this.meters = meters.getIfAvailable(SimpleMeterRegistry::new);
        this.coordinateDecimals = properties.coordinateDecimals();
        this.enabled = properties.enabled();
    }

    RouteEngine(RouteProviderRegistry registry, RouteCache cache, ProviderCallBudget budget,
                RoutingProperties properties) {
        this(registry, cache, budget, properties, new org.springframework.beans.factory.support.StaticListableBeanFactory()
                .getBeanProvider(MeterRegistry.class), Clock.systemUTC(), List.of());
    }

    /** 꺼져 있으면 모든 조회가 NOT_COVERED다. 호출부는 이때 추정만 쓴다. */
    public boolean enabled() {
        return enabled;
    }

    /** 준비 확인으로 되돌릴 수 있는 자체 OTP 공급자만 반환한다. */
    public Optional<OtpRouteProvider> resumableOtp(String id) {
        if (!enabled || id == null) return Optional.empty();
        var state = health.snapshot(id);
        var failure = state.lastFailure();
        if (state.state() != ProviderHealth.State.OK
                && (failure == ProviderHealth.FailureKind.AUTH || failure == ProviderHealth.FailureKind.RATE_LIMITED)) {
            return Optional.empty();
        }
        return registry.providers().stream().filter(p -> id.equals(p.id()) && !p.settings().external())
                .filter(OtpRouteProvider.class::isInstance)
                .map(OtpRouteProvider.class::cast).findFirst();
    }

    public void configureManagedOtp(java.util.function.Predicate<String> managed,
                                    java.util.function.BiFunction<String, String, Optional<String>> address) {
        registry.providers().stream().filter(p -> !p.settings().external() && managed.test(p.id()))
                .filter(OtpRouteProvider.class::isInstance).map(OtpRouteProvider.class::cast)
                .forEach(p -> p.useManagedHost(() -> address.apply(p.id(), p.dataVersion())));
    }

    public boolean transferReady(String id) {
        return resumableOtp(id).filter(OtpRouteProvider::graphReady)
                .map(provider -> {
                    health.reopenAfterReadiness(provider.id());
                    return resumableOtp(id).isPresent();
                }).orElse(false);
    }

    public RouteResult route(RouteQuery query) {
        return route(query, CallAllowance.unlimited());
    }

    /**
     * @param allowance 일정 하나에서 쓸 외부 API 호출 수. 다 쓰면 외부 공급자는 UNAVAILABLE이다
     */
    public RouteResult route(RouteQuery query, CallAllowance allowance) {
        if (!enabled) return RouteResult.of(RouteStatus.NOT_COVERED, null, "routing disabled");
        RouteQuery q = query.snapped(coordinateDecimals);
        List<RouteProvider> candidates = registry.providersFor(q);
        java.time.Instant own = clock.instant().plus(ROUTE_DEADLINE);
        java.time.Instant until = allowance.deadline().isBefore(own) ? allowance.deadline() : own;
        var call = new Call(allowance, until);
        if (q.mode() == TravelMode.TRANSIT && !q.arriveBy() && q.stops() == null
                && candidates.stream().noneMatch(DirectTimetableProvider.class::isInstance)) {
            var walked = walkToDirectDeparture(q, call);
            if (walked.isPresent()) return walked.get();
        }
        if (candidates.isEmpty()) return RouteResult.of(RouteStatus.NOT_COVERED, null, "no provider for area and mode");
        return routeVia(q, candidates, true, call);
    }

    private Optional<RouteResult> walkToDirectDeparture(RouteQuery q, Call call) {
        var options = registry.directProvidersCovering(q).stream()
                .flatMap(p -> p.walkAccess(q).stream().map(access -> java.util.Map.entry(p, access))).limit(2).toList();
        if (options.size() != 1) return Optional.empty();
        var option = options.getFirst();
        return joinDirect(q, call, option.getKey(), option.getValue(), true);
    }

    /** 메모리에 설치한 시간표와 접근점만 확인한다. 엔진을 실행하거나 외부 API를 부르지 않는다. */
    public boolean hasOfficialRailOrBusAccess(RouteQuery query) {
        return officialRailOrBusAccess(query.snapped(coordinateDecimals)).isPresent();
    }

    /** 거리 추정 상한 밖에서는 확인된 직통편만 묻는다. 도보 접근도 유료 호출 없이 확인한다. */
    public RouteResult officialRailOrBus(RouteQuery query, CallAllowance allowance) {
        var requested = query.constraints();
        var excluded = EnumSet.complementOf(EnumSet.of(LegMode.WALK, LegMode.RAIL, LegMode.BUS));
        excluded.addAll(requested.excluded());
        var constraints = new JourneyConstraints(excluded, requested.excludedServices(), requested.maxWalkMeters(),
                0, requested.accessible(), requested.baggage(), requested.vehicle(),
                requested.requireBooking(), requested.requireDispatch());
        var q = new RouteQuery(query.origin(), query.destination(), query.departAt(), query.mode(),
                query.arriveBy(), constraints, query.stops()).snapped(coordinateDecimals);
        var call = new Call(allowance.withoutExternal(), allowance.deadline());
        return officialRailOrBusAccess(q).flatMap(option -> joinDirect(q, call, option.getKey(), option.getValue(), true))
                .filter(result -> result.earliestArrival().orElseThrow().source().officialData())
                .orElseGet(() -> RouteResult.of(RouteStatus.NOT_COVERED, null, "no verified direct rail or bus"));
    }

    private Optional<java.util.Map.Entry<DirectTimetableProvider, DirectTimetableProvider.WalkAccess>>
            officialRailOrBusAccess(RouteQuery q) {
        if (!enabled || q.mode() != TravelMode.TRANSIT || q.arriveBy() || q.stops() != null) return Optional.empty();
        var options = registry.directProvidersCovering(q).stream()
                .flatMap(p -> p.officialRailOrBusAccess(q).stream().map(access -> java.util.Map.entry(p, access)))
                .limit(2).toList();
        return options.size() == 1 ? Optional.of(options.getFirst()) : Optional.empty();
    }

    /** Review a scheduled air or water leg between places registered for the two boarding points. */
    public RouteResult boardingRoute(GeoPoint from, GeoPoint to, Long fromPlace, Long toPlace,
                                     ZonedDateTime at, LegMode mode, CallAllowance allowance) {
        if (!enabled || fromPlace == null || toPlace == null || (mode != LegMode.AIR && mode != LegMode.FERRY)) {
            return RouteResult.of(RouteStatus.NOT_COVERED, null, "boarding places unavailable");
        }
        var excluded = EnumSet.allOf(LegMode.class);
        excluded.remove(mode);
        excluded.remove(LegMode.WALK);
        var constraints = new JourneyConstraints(excluded, Set.of(), null, 0, false, false, false, false, false);
        var q = new RouteQuery(from, to, at, TravelMode.TRANSIT, false, constraints, null);
        var matches = registry.directProvidersCovering(q).stream()
                .flatMap(p -> p.boardingAccess(q, fromPlace, toPlace, mode)
                        .stream().map(access -> Map.entry(p, access)))
                .limit(2).toList();
        if (matches.size() == 1) {
            var match = matches.getFirst();
            var route = joinDirect(q, new Call(allowance, allowance.deadline()), match.getKey(), match.getValue(), false);
            if (route.isPresent()) return route.get().withReason("timetable only; boarding and booking unverified");
        }
        return RouteResult.of(RouteStatus.NOT_COVERED, null, "no reviewed boarding route for the date");
    }

    private Optional<RouteResult> joinDirect(RouteQuery q, Call call, DirectTimetableProvider provider,
                                             DirectTimetableProvider.WalkAccess access, boolean limitDepartureWait) {
        String version = provider.dataVersion();
        if (version == null) return Optional.empty();
        var deadline = clock.instant().plusSeconds(2);
        var walkCall = new Call(call.allowance(), deadline.isBefore(call.deadline()) ? deadline : call.deadline());
        var inbound = exactWalk(q.origin(), access.from(), q.departAt(), walkCall);
        if (inbound.isEmpty()) return Optional.empty();
        var ready = inbound.get().arrival().plusMinutes(provider.settings().transferMinutes())
                .atZoneSameInstant(q.departAt().getZone());
        var requested = q.constraints();
        var directOnly = new JourneyConstraints(requested.excluded(), requested.excludedServices(),
                requested.maxWalkMeters(), 0, requested.accessible(), requested.baggage(), requested.vehicle(),
                requested.requireBooking(), requested.requireDispatch());
        var pinned = new RouteQuery(access.from(), access.to(), ready, TravelMode.TRANSIT, false, directOnly, access.pair());
        var cached = cache.get(provider, pinned, version);
        var lookup = cached.map(Lookup::cached).orElseGet(() -> call(provider, pinned, walkCall, version));
        var result = lookup.result();
        var scheduled = result.earliestArrival();
        if (scheduled.isEmpty()) return Optional.empty();
        var window = provider.settings().initialDepartureWindow();
        if (limitDepartureWait && !window.isZero()
                && scheduled.get().departure().toInstant().isAfter(ready.toInstant().plus(window))) {
            return Optional.empty();
        }
        var outbound = exactWalk(access.to(), q.destination(),
                scheduled.get().arrival().atZoneSameInstant(q.departAt().getZone()), walkCall);
        return outbound.map(walk -> join(inbound.get(), scheduled.get(), walk))
                .filter(it -> version.equals(provider.dataVersion())
                        && q.constraints().accepts(it, q.departAt().toInstant(), clock.instant()))
                .map(it -> priced(RouteResult.found(provider.id(), List.of(it))).withAttempts(List.of(
                        new ProviderAttempt(provider.id(), RouteStatus.FOUND, result.reason(), cached.isPresent(), version, lookup.origin()))));
    }

    private Optional<RouteItinerary> exactWalk(GeoPoint from, GeoPoint to, ZonedDateTime at, Call call) {
        if (from.equals(to)) {
            var time = at.toOffsetDateTime();
            return Optional.of(new RouteItinerary(time, time, 0, 0, List.of(), List.of(),
                    new RouteSource("none", RouteBasis.ROAD_NETWORK, true, null, null, null)));
        }
        var walk = new RouteQuery(from, to, at, TravelMode.WALK).snapped(coordinateDecimals);
        var roads = registry.providersFor(walk).stream().filter(p -> !p.settings().stopToStop()).toList();
        return routeVia(walk, roads, false, call).earliestArrival()
                .filter(it -> it.source().basis() == RouteBasis.ROAD_NETWORK && it.endpointGapMeters() == 0
                        && !it.legs().isEmpty() && it.legs().stream().allMatch(l ->
                        l.mode() == LegMode.WALK && l.distanceMeters() != null && l.distanceMeters() >= 0)
                        && it.legs().stream().mapToInt(RouteLeg::distanceMeters).sum() <= 900);
    }

    private RouteResult routeVia(RouteQuery q, List<RouteProvider> candidates, boolean connectStops, Call c) {
        List<ProviderAttempt> attempts = new ArrayList<>();
        for (RouteProvider p : candidates) {
            if (Thread.currentThread().isInterrupted()) {
                return RouteResult.of(RouteStatus.UNAVAILABLE, p.id(), "interrupted").withAttempts(attempts);
            }
            String version = p.dataVersion();
            boolean bypass = p.bypassRouteCache();
            Optional<RouteResult> cached = cache.get(p, q, version);
            boolean fromCache = cached.isPresent();
            var lookup = cached.map(Lookup::cached).orElseGet(() -> call(p, q, c, version));
            RouteResult r = lookup.result();
            if (dataChanged(p, version, bypass)) {
                attempts.add(new ProviderAttempt(p.id(), RouteStatus.UNAVAILABLE, VERSION_CHANGED, fromCache, null, lookup.origin()));
                continue;
            }
            attempts.add(new ProviderAttempt(p.id(), r.status(), r.reason(), fromCache, version, lookup.origin()));
            if (r.status() == RouteStatus.FOUND) {
                fallbackFrom(attempts).ifPresent(a -> fallback(a, p));
                if (connectStops && p.settings().stopToStop() && q.mode() == TravelMode.TRANSIT) {
                    r = connect(q, p, r, c);
                    if (dataChanged(p, version, bypass)) {
                        attempts.set(attempts.size() - 1, new ProviderAttempt(p.id(), RouteStatus.UNAVAILABLE,
                                VERSION_CHANGED, fromCache, null, lookup.origin()));
                        continue;
                    }
                    if (r.status() != RouteStatus.FOUND) return r.withAttempts(attempts);
                }
                RouteResult verified = verify(p, r);
                if (q.stops() != null || !q.constraints().equals(JourneyConstraints.DEFAULT)
                        || verified.itineraries().stream().anyMatch(it -> it.usesTransit()
                                || it.legs().stream().anyMatch(l -> l.conditions() != null))) {
                    var now = clock.instant();
                    var eligible = verified.itineraries().stream().filter(q::matchesStops)
                            .filter(it -> q.constraints().accepts(it, q.arriveBy()
                                    ? it.departure().toInstant() : q.departAt().toInstant(), now))
                            .filter(it -> !q.arriveBy() || !it.arrival().toInstant().isAfter(q.departAt().toInstant())).toList();
                    if (eligible.isEmpty()) {
                        attempts.set(attempts.size() - 1, new ProviderAttempt(p.id(), RouteStatus.NOT_COVERED,
                                "no verified candidate for constraints", fromCache, version, lookup.origin()));
                        continue;
                    }
                    verified = RouteResult.found(p.id(), eligible).withReason(verified.reason());
                }
                return priced(verified).withAttempts(attempts);
            }
        }
        return summarize(attempts);
    }

    /** 앞 공급자가 답하지 못해(UNAVAILABLE) 뒤 공급자가 답한 경우. 데이터 밖(NOT_COVERED)은 원래 다음 공급자 몫이다. */
    private static Optional<ProviderAttempt> fallbackFrom(List<ProviderAttempt> attempts) {
        return attempts.subList(0, attempts.size() - 1).stream()
                .filter(a -> a.status() == RouteStatus.UNAVAILABLE).findFirst();
    }

    private void fallback(ProviderAttempt from, RouteProvider to) {
        health.recordFallback(from.providerId(), to.id(), from.reason());
        meters.counter("routing.provider.fallback", "from", from.providerId(), "to", to.id()).increment();
    }

    /** 공급자가 지금 답하는 데이터의 판. 저장한 경로가 어느 그래프에서 나왔는지 남길 때 쓴다. */
    public String dataVersion(String providerId) {
        return registry.providers().stream().filter(p -> p.id().equals(providerId)).findFirst()
                .map(RouteProvider::dataVersion).orElse(null);
    }

    /** 공급자 장애·인증 실패·대체 전환 상태. */
    public ProviderHealth.Snapshot health(String providerId) {
        return health.snapshot(providerId);
    }

    private RouteResult cachedOrCall(RouteProvider p, RouteQuery q, Call c) {
        String version = p.dataVersion();
        boolean bypass = p.bypassRouteCache();
        RouteResult result = cache.get(p, q, version).orElseGet(() -> call(p, q, c, version).result());
        return dataChanged(p, version, bypass) ? RouteResult.of(RouteStatus.UNAVAILABLE, p.id(), VERSION_CHANGED)
                : result;
    }

    private static boolean dataChanged(RouteProvider provider, String version, boolean bypass) {
        return !java.util.Objects.equals(version, provider.dataVersion()) || bypass != provider.bypassRouteCache();
    }

    /** 같은 조회를 쓰는 마지막 요청이 떠날 때 공급자 작업도 중단한다. */
    private Lookup call(RouteProvider p, RouteQuery q, Call c, String version) {
        return call(p, q, c, version, true);
    }

    private Lookup call(RouteProvider p, RouteQuery q, Call c, String version, boolean canRejoin) {
        if (Thread.currentThread().isInterrupted()) {
            return Lookup.skipped(p, "interrupted");
        }
        if (!clock.instant().isBefore(c.deadline())) {
            return Lookup.skipped(p, "route deadline exceeded");
        }
        boolean bypass = p.bypassRouteCache();
        String key = RouteCache.key(p, q, version) + "@" + q.departAt() + "@" + bypass;
        SharedQuery mine = new SharedQuery(c.deadline(), execution -> callInSlot(p, q, c, version, bypass, execution));
        SharedQuery shared = inFlight.compute(key, (ignored, current) -> {
            SharedQuery next = current == null ? mine : current;
            next.waiters++;
            return next;
        });
        try {
            if (shared == mine) Thread.startVirtualThread(shared.task);
            long left = Duration.between(clock.instant(), c.deadline()).toNanos();
            RouteResult answer = shared.task.get(Math.max(0, left), TimeUnit.NANOSECONDS);
            // 짧은 편집 기한으로 끝난 내부 계산만 남은 요청끼리 한 번 다시 합친다.
            // 외부 호출은 최초 요청의 예산으로만 실행하고 자동 재시도하지 않는다.
            if (canRejoin && shared != mine && !p.settings().external()
                    && answer.status() == RouteStatus.UNAVAILABLE && shared.deadline.isBefore(c.deadline())
                    && !clock.instant().isBefore(shared.deadline) && clock.instant().isBefore(c.deadline())
                    && deadlineFailure(answer.reason())) {
                inFlight.remove(key, shared);
                return call(p, q, c, version, false);
            }
            Origin origin = shared.origin;
            if (origin == Origin.CALLED && (!clock.instant().isBefore(c.deadline())
                    || Thread.currentThread().isInterrupted())) origin = Origin.ABORTED;
            if (shared != mine) origin = origin == Origin.CALLED ? Origin.SHARED : Origin.NOT_SENT;
            return new Lookup(answer, origin);
        } catch (TimeoutException e) {
            String reason = shared == mine ? "route deadline exceeded" : "route deadline exceeded waiting for shared query";
            return stopped(p, reason, mine);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return stopped(p, "interrupted", mine);
        } catch (ExecutionException e) {
            throw new CompletionException(e.getCause());
        } finally {
            inFlight.computeIfPresent(key, (ignored, current) -> {
                if (current != shared || --current.waiters > 0) return current;
                current.task.cancel(true);
                return null;
            });
        }
    }

    private static Lookup stopped(RouteProvider provider, String reason, SharedQuery mine) {
        return new Lookup(RouteResult.of(RouteStatus.UNAVAILABLE, provider.id(), reason),
                mine.origin == Origin.NOT_SENT ? Origin.NOT_SENT : Origin.ABORTED);
    }

    private static boolean deadlineFailure(String reason) {
        return reason != null && (reason.contains("deadline") || reason.equals("otp timeout") || reason.equals("timeout"));
    }

    /** 지연 중인 공급자를 기다리는 질의는 앱의 실제 실행 자리를 차지하지 않는다. */
    private RouteResult callInSlot(RouteProvider p, RouteQuery q, Call c, String version, boolean bypass, SharedQuery execution) {
        int max = p.settings().maxConcurrent();
        Semaphore provider = max <= 0 ? null : slots.computeIfAbsent(p.id(), k -> new Semaphore(max, true));
        var slot = provider == null ? null : new RoutingHttp.ProviderSlot();
        boolean providerAcquired = false;
        boolean activeAcquired = false;
        try {
            if (provider != null) {
                providerAcquired = acquire(provider, c, p.id());
                if (!providerAcquired) {
                    return RouteResult.of(RouteStatus.UNAVAILABLE, p.id(), "route deadline exceeded waiting for provider");
                }
            }
            activeAcquired = acquire(activeCalls, c, null);
            if (!activeAcquired || !clock.instant().isBefore(c.deadline())) {
                return RouteResult.of(RouteStatus.UNAVAILABLE, p.id(), "route deadline exceeded");
            }
            if (dataChanged(p, version, bypass)) {
                return RouteResult.of(RouteStatus.UNAVAILABLE, p.id(), VERSION_CHANGED);
            }
            Runnable releaseProbe = health.claim(p.id());
            if (releaseProbe == null) return RouteResult.of(RouteStatus.UNAVAILABLE, p.id(), "circuit open");
            try {
                // 엔진 시계는 시험에서 고정될 수 있어 HTTP 기한은 남은 시간으로 넘긴다.
                java.time.Instant httpDeadline = java.time.Instant.now().plus(Duration.between(clock.instant(), c.deadline()));
                return RoutingHttp.within(httpDeadline, slot, () -> callOnce(p, q, c.allowance(), c.deadline(), version, bypass, execution));
            } finally {
                releaseProbe.run();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return RouteResult.of(RouteStatus.UNAVAILABLE, p.id(), "interrupted");
        } finally {
            if (activeAcquired) activeCalls.release();
            if (providerAcquired) slot.release(provider::release);
        }
    }

    private boolean acquire(Semaphore slot, Call c, String provider) throws InterruptedException {
        long queued = System.nanoTime();
        long wait = Duration.between(clock.instant(), c.deadline()).toNanos();
        try {
            return wait > 0 && slot.tryAcquire(wait, TimeUnit.NANOSECONDS);
        } finally {
            long elapsed = System.nanoTime() - queued;
            c.allowance().queued(elapsed);
            if (provider != null) {
                meters.timer("routing.provider.queue", "provider", provider).record(elapsed, TimeUnit.NANOSECONDS);
            }
        }
    }

    /** @param deadline 이 조회의 기한. 기한에 걸려 끊겼는데 공급자에 준 시간이 짧으면 공급자 장애로 세지 않는다 */
    private RouteResult callOnce(RouteProvider p, RouteQuery q, CallAllowance allowance, java.time.Instant deadline,
                                 String version, boolean bypass, SharedQuery execution) {
        if (Thread.currentThread().isInterrupted()) {
            return RouteResult.of(RouteStatus.UNAVAILABLE, p.id(), "interrupted");
        }
        RoutingProperties.ProviderSettings s = p.settings();
        if (s.external() && !allowance.take()) {
            return RouteResult.of(RouteStatus.UNAVAILABLE, p.id(), "trip call allowance exhausted");
        }
        if (!budget.tryAcquire(p.id(), s.dailyLimit(), s.perMinuteLimit(), s.monthlyLimit(), s.zone())) {
            return RouteResult.of(RouteStatus.UNAVAILABLE, p.id(), "call budget exhausted");
        }
        long started = System.nanoTime();
        RouteResult r = callSafely(p, q, execution);
        long elapsed = System.nanoTime() - started;
        boolean cancelled = Thread.currentThread().isInterrupted();
        Timer.builder("routing.provider.call").tag("provider", p.id()).tag("status", r.status().name())
                .tag("mode", q.mode().name())
                .register(meters).record(elapsed, TimeUnit.NANOSECONDS);
        if (cancelled) {
            execution.origin = Origin.ABORTED;
            meters.counter("routing.provider.cancelled", "provider", p.id()).increment();
            return RouteResult.of(RouteStatus.UNAVAILABLE, p.id(), "interrupted");
        }
        // 일정의 조회 기한에 걸려 끊긴 질의는 공급자 장애가 아니라 차단기를 열지 않는다.
        boolean cutByDeadline = r.status() == RouteStatus.UNAVAILABLE && !clock.instant().isBefore(deadline)
                && Duration.ofNanos(elapsed).compareTo(FAILURE_MIN_WAIT) < 0;
        if (dataChanged(p, version, bypass)) return RouteResult.of(RouteStatus.UNAVAILABLE, p.id(), VERSION_CHANGED);
        if (OtpRouteProvider.isAdmissionRejection(r)) {
            meters.counter("routing.provider.admission.rejected", "provider", p.id(), "reason", r.reason()).increment();
        } else if (!cutByDeadline) {
            health.record(p.id(), r.status(), r.reason());
        }
        if (!clock.instant().isBefore(deadline)) {
            execution.origin = Origin.ABORTED;
        }
        if (!bypass) cache.put(p, q, r, version);
        return r;
    }

    /**
     * 역→역 그래프 경로에 출발지→첫 역, 마지막 역→목적지 구간을 지역 공급자로 붙인다.
     * 열차는 접근 구간이 역에 닿은 뒤 갈아타기 여유를 두고 다시 고르므로 시각이 이어진다.
     * 접근 구간을 못 구하면 그 열차를 탈 수 있는지 모르므로 추정으로 낮춘다. 도착 구간만 못 구하면 끝점 간격으로 알린다.
     */
    private RouteResult connect(RouteQuery q, RouteProvider rail, RouteResult railResult, Call c) {
        RouteItinerary sample = railResult.earliestArrival().orElseThrow();
        GeoPoint firstStop = sample.legs().getFirst().from();
        GeoPoint lastStop = sample.legs().getLast().to();
        Optional<RouteItinerary> access = local(new RouteQuery(q.origin(), firstStop, q.departAt(), TravelMode.TRANSIT), c);
        if (access.isEmpty()) return estimated(railResult, "access leg to " + sample.legs().getFirst().fromName()
                + " not found; train not checked against arrival at station");
        ZonedDateTime railStart = access.get().arrival().plusMinutes(rail.settings().transferMinutes())
                .atZoneSameInstant(q.departAt().getZone());
        RouteQuery railQuery = new RouteQuery(firstStop, lastStop, railStart, TravelMode.TRANSIT).snapped(coordinateDecimals);
        RouteResult again = cachedOrCall(rail, railQuery, c);
        // 앞서 찾은 열차는 접근 구간 도착 전에 떠나므로 탈 수 없다.
        if (again.status() != RouteStatus.FOUND) {
            return RouteResult.of(again.status(), rail.id(), "no train after access arrival: " + again.reason());
        }
        Optional<RouteItinerary> train = again.earliestArrival();
        if (train.get().departure().toInstant().isBefore(railStart.toInstant())
                || !firstStop.equals(train.get().legs().getFirst().from())
                || !lastStop.equals(train.get().legs().getLast().to())) {
            return RouteResult.of(RouteStatus.NOT_COVERED, rail.id(), "transfer time or station changed");
        }
        Optional<RouteItinerary> egress = local(new RouteQuery(lastStop, q.destination(),
                train.get().arrival().atZoneSameInstant(q.departAt().getZone()), TravelMode.TRANSIT), c);
        if (egress.isEmpty()) {
            return RouteResult.found(rail.id(), List.of(join(access.get(), train.get())
                    .withEndpointGap(meters(lastStop, q.destination()))))
                    .withReason("egress leg from " + train.get().legs().getLast().toName() + " not found");
        }
        return RouteResult.found(rail.id(), List.of(join(access.get(), train.get(), egress.get())))
                .withReason("connected access " + access.get().source().providerId() + " + egress "
                        + egress.get().source().providerId());
    }

    private static RouteResult estimated(RouteResult r, String note) {
        List<RouteItinerary> out = r.itineraries().stream().map(it -> {
            RouteSource s = it.source();
            return new RouteItinerary(it.departure(), it.arrival(), it.durationSeconds(), it.transfers(), it.legs(),
                    it.fares(), new RouteSource(s.providerId(), RouteBasis.ESTIMATED, s.officialData(), s.attribution(),
                    s.observedAt(), s.expiresAt(), s.validity()), it.endpointGapMeters());
        }).toList();
        return new RouteResult(r.status(), out, r.providerId(), note, r.attempts());
    }

    private static int meters(GeoPoint a, GeoPoint b) {
        return (int) Math.round(GeoUtils.haversine(a.lat(), a.lng(), b.lat(), b.lng()) * 1000);
    }

    /** 역→역 공급자를 빼고 대중교통, 안 되면 도보로 잇는다. 이미 역에 있으면 빈 구간이다. */
    private Optional<RouteItinerary> local(RouteQuery q, Call c) {
        if (meters(q.origin(), q.destination()) <= SAME_PLACE_METERS) {
            var at = q.departAt().toOffsetDateTime();
            return Optional.of(new RouteItinerary(at, at, 0, 0, List.of(), List.of(),
                    new RouteSource("none", RouteBasis.ROAD_NETWORK, true, null, null, null)));
        }
        for (TravelMode mode : List.of(TravelMode.TRANSIT, TravelMode.WALK)) {
            RouteQuery m = new RouteQuery(q.origin(), q.destination(), q.departAt(), mode).snapped(coordinateDecimals);
            List<RouteProvider> locals = registry.providersFor(m).stream().filter(p -> !p.settings().stopToStop()).toList();
            if (locals.isEmpty()) continue;
            RouteResult r = routeVia(m, locals, false, c);
            if (r.status() == RouteStatus.FOUND) return r.earliestArrival();
        }
        return Optional.empty();
    }

    static RouteItinerary join(RouteItinerary... parts) {
        List<RouteLeg> legs = new ArrayList<>();
        List<Fare> fares = new ArrayList<>();
        RouteBasis basis = RouteBasis.REALTIME;
        boolean official = true;
        List<String> attribution = new ArrayList<>();
        int gap = 0;
        for (RouteItinerary p : parts) {
            legs.addAll(p.legs());
            fares.addAll(p.fares());
            if (p.legs().isEmpty()) continue;
            // 도보만 있는 접근·도착 구간은 시간표 근거를 낮추지 않는다. 근거는 대중교통 구간이 정한다.
            if (p.usesTransit()) {
                basis = RouteBasis.weakest(basis, p.source().basis());
                official &= p.source().officialData();
            }
            if (p.source().attribution() != null && !attribution.contains(p.source().attribution())) {
                attribution.add(p.source().attribution());
            }
            gap += p.endpointGapMeters();
        }
        if (Arrays.stream(parts).noneMatch(RouteItinerary::usesTransit)) {
            basis = RouteBasis.ROAD_NETWORK;
            official = false;
        }
        RouteItinerary first = parts[0].legs().isEmpty() ? parts[1] : parts[0];
        RouteItinerary last = parts[parts.length - 1].legs().isEmpty() ? parts[parts.length - 2] : parts[parts.length - 1];
        RouteSource s = parts[1].source();
        // 경로 전체 요금(TfL)은 토막마다 있어야 전체 요금이다. 탈 것별 승차권은 구간에 붙어 있다.
        boolean faresComplete = Arrays.stream(parts).filter(RouteItinerary::usesTransit).noneMatch(p -> p.fares().isEmpty());
        if (!faresComplete) fares.clear();
        var departure = first.departure();
        var arrival = last.arrival();
        return new RouteItinerary(departure, arrival, (int) Duration.between(departure, arrival).toSeconds(),
                RouteItinerary.transfersOf(legs), legs, fares,
                new RouteSource(s.providerId(), basis, official, String.join("; ", attribution), s.observedAt(),
                        s.expiresAt(), s.validity()), gap);
    }

    /**
     * 공급자에 붙은 검증기로 대중교통 구간을 공식 시간표와 대조한다. 모든 대중교통 구간이 공식 시각과 맞으면
     * OFFICIAL_SCHEDULE, 공식 시간표에 없는 편이나 확인되지 않은 미검증 시간표 구간이 있으면 UNVERIFIED_SCHEDULE이다.
     * 시간표 기간 밖에서 빌린 시간표(ESTIMATED)는 공식 시간표와 맞아도 그날 운행 확인이 아니라 올리지 않는다.
     */
    RouteResult verify(RouteProvider p, RouteResult r) {
        List<ScheduleVerifier> vs = p.settings().verifiers().stream().map(verifiers::get)
                .filter(java.util.Objects::nonNull).toList();
        if (vs.isEmpty() || r.status() != RouteStatus.FOUND) return r;
        List<RouteItinerary> out = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        RouteItinerary earliest = r.earliestArrival().orElseThrow();
        for (RouteItinerary it : r.itineraries()) {
            List<String> itNotes = it == earliest ? notes : new ArrayList<>();
            if (it.source().basis() == RouteBasis.ESTIMATED || !it.usesTransit()) {
                out.add(it);
                continue;
            }
            int transit = 0;
            int confirmed = 0;
            boolean rejected = false;
            boolean unverifiedLeft = false;
            List<RouteLeg> legs = new ArrayList<>(it.legs().size());
            for (RouteLeg leg : it.legs()) {
                if (!leg.mode().isTransit()) {
                    legs.add(leg);
                    continue;
                }
                transit++;
                ScheduleVerifier.Check check = vs.stream().map(x -> x.check(leg))
                        .filter(x -> x.verdict() != ScheduleVerifier.Verdict.UNKNOWN || x.fare() != null).findFirst()
                        .orElse(new ScheduleVerifier.Check(ScheduleVerifier.Verdict.UNKNOWN, null));
                ScheduleVerifier.Verdict v = check.verdict();
                if (v == ScheduleVerifier.Verdict.CONFIRMED) confirmed++;
                if (v == ScheduleVerifier.Verdict.NOT_IN_OFFICIAL) {
                    rejected = true;
                    itNotes.add("not in official timetable: " + leg.line());
                }
                if (v != ScheduleVerifier.Verdict.CONFIRMED && leg.unverifiedSchedule()) unverifiedLeft = true;
                RouteLeg checked = check.fare() == null ? leg : leg.withFare(check.fare());
                if (check.trainNumber() != null) {
                    RouteLeg.Boarding b = checked.boarding() == null ? new RouteLeg.Boarding(null, null, null, null,
                            null, null, null, null, null, null, null, null) : checked.boarding();
                    checked = checked.withBoarding(b.withTrainNumber(check.trainNumber()));
                }
                legs.add(checked);
            }
            // 구간 표시 없이 미검증인 근거는 어디서 왔는지 몰라 올리지 않는다.
            boolean unverifiedLegsConfirmed = !unverifiedLeft && it.legs().stream().anyMatch(RouteLeg::unverifiedSchedule);
            RouteBasis basis = confirmed == transit ? RouteBasis.OFFICIAL_SCHEDULE
                    : rejected || unverifiedLeft ? RouteBasis.UNVERIFIED_SCHEDULE
                    : it.source().basis() == RouteBasis.UNVERIFIED_SCHEDULE && unverifiedLegsConfirmed
                    ? RouteBasis.GTFS_SCHEDULE : it.source().basis();
            if (confirmed > 0) itNotes.add("official timetable confirmed " + confirmed + "/" + transit + " transit legs");
            RouteSource s = it.source();
            out.add(new RouteItinerary(it.departure(), it.arrival(), it.durationSeconds(), it.transfers(), legs,
                    it.fares(), new RouteSource(s.providerId(), basis, s.officialData() || confirmed == transit,
                    s.attribution(), s.observedAt(), s.expiresAt(), s.validity()), it.endpointGapMeters()));
        }
        String reason = java.util.stream.Stream.concat(java.util.stream.Stream.ofNullable(r.reason()),
                notes.stream().distinct()).collect(java.util.stream.Collectors.joining("; "));
        return new RouteResult(r.status(), out, r.providerId(), reason.isEmpty() ? null : reason, r.attempts());
    }

    /** 공급자·공식 대조가 요금을 주지 않은 탈 것을 공시 요금표로 채운다. 캐시된 경로에도 매번 지금 표를 쓴다. */
    RouteResult priced(RouteResult r) {
        TransitFareTable table = registry.transitFares();
        if (table.isEmpty() || r.status() != RouteStatus.FOUND) return r;
        List<RouteItinerary> out = r.itineraries().stream().map(it -> {
            List<RouteLeg> legs = table.priced(it.legs());
            return legs == it.legs() ? it : new RouteItinerary(it.departure(), it.arrival(), it.durationSeconds(),
                    it.transfers(), legs, it.fares(), it.source(), it.endpointGapMeters());
        }).toList();
        return new RouteResult(r.status(), out, r.providerId(), r.reason(), r.attempts());
    }

    private static RouteResult callSafely(RouteProvider p, RouteQuery q, SharedQuery execution) {
        try {
            execution.origin = Origin.ABORTED;
            var result = p.route(q);
            execution.origin = Origin.CALLED;
            return result;
        } catch (RuntimeException e) {
            if (!(e instanceof java.util.concurrent.CancellationException)) execution.origin = Origin.CALLED;
            log.warn("route provider failed provider={} cause={}", p.id(), e.getClass().getSimpleName());
            return RouteResult.of(RouteStatus.UNAVAILABLE, p.id(), "provider error " + e.getClass().getSimpleName());
        }
    }

    /**
     * 한 곳이라도 답을 못 받았으면 이동 불가능이라고 단정하지 않는다.
     * 모든 공급자가 데이터를 갖고 찾아봤는데 없을 때만 NO_CONNECTION이다.
     */
    static RouteResult summarize(List<ProviderAttempt> attempts) {
        RouteStatus status;
        if (attempts.stream().anyMatch(a -> a.status() == RouteStatus.UNAVAILABLE)) {
            status = RouteStatus.UNAVAILABLE;
        } else if (attempts.stream().anyMatch(a -> a.status() == RouteStatus.NO_CONNECTION)) {
            status = RouteStatus.NO_CONNECTION;
        } else {
            status = RouteStatus.NOT_COVERED;
        }
        String providerId = attempts.stream().filter(a -> a.status() == status).map(ProviderAttempt::providerId)
                .findFirst().orElse(null);
        String reason = attempts.stream().filter(a -> a.status() == status).map(ProviderAttempt::reason)
                .findFirst().orElse(null);
        return new RouteResult(status, List.of(), providerId, reason, attempts);
    }
}
