package com.shg.trip.shgtrip.domain.routing.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.shg.trip.shgtrip.domain.routing.FeedCoverage;
import com.shg.trip.shgtrip.domain.routing.GeoPoint;
import com.shg.trip.shgtrip.domain.routing.LegMode;
import com.shg.trip.shgtrip.domain.routing.BoardingConditions;
import com.shg.trip.shgtrip.domain.routing.RouteBasis;
import com.shg.trip.shgtrip.domain.routing.RouteItinerary;
import com.shg.trip.shgtrip.domain.routing.RouteLeg;
import com.shg.trip.shgtrip.domain.routing.RouteQuery;
import com.shg.trip.shgtrip.domain.routing.RouteResult;
import com.shg.trip.shgtrip.domain.routing.RouteSource;
import com.shg.trip.shgtrip.domain.routing.RouteStatus;
import com.shg.trip.shgtrip.domain.routing.RoutingHttp;
import com.shg.trip.shgtrip.domain.routing.RoutingProperties.ProviderSettings;
import com.shg.trip.shgtrip.domain.routing.TravelMode;
import com.shg.trip.shgtrip.global.util.GeoUtils;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 지역별 OpenTripPlanner 2.8 서버(GTFS GraphQL API). 그래프 하나가 한 지역이고, 지역마다 설정 항목 하나다.
 * 대중교통 시각은 GTFS 시간표이며, 서버에 GTFS-RT가 붙어 구간에 realTime이 오면 실시간으로 본다.
 */
public class OtpRouteProvider extends AbstractRouteProvider {

    static final String PATH = "/otp/gtfs/v1";
    private static final int ITINERARIES = 3;

    private static final String QUERY = """
            query Plan($origin: PlanLabeledLocationInput!, $destination: PlanLabeledLocationInput!,
                       $dt: OffsetDateTime!, $first: Int, $modes: PlanModesInput, $window: Duration) {
              planConnection(
                origin: $origin
                destination: $destination
                dateTime: {earliestDeparture: $dt}
                first: $first
                modes: $modes
                searchWindow: $window
              ) {
                routingErrors { code inputField }
                edges { node {
                  start end duration numberOfTransfers
                  legs {
                    mode duration distance realTime transitLeg headsign serviceDate
                    legGeometry { points length }
                    start { scheduledTime estimated { time } }
                    end { scheduledTime estimated { time } }
                    from { name lat lon stop { gtfsId platformCode } }
                    to { name lat lon stop { gtfsId platformCode } }
                    route { gtfsId shortName longName type agency { gtfsId name url } }
                    trip { gtfsId tripHeadsign }
                    fareProducts { id product { riderCategory { id } medium { id }
                      ... on DefaultFareProduct { price { amount currency { code } } } } }
                  }
                } }
              }
            }""";

    private static final String ARRIVE_BY_QUERY = QUERY.replace("earliestDeparture:", "latestArrival:");

    private static final String STOPS_IN_BBOX = """
            query Stops($minLat: Float!, $minLon: Float!, $maxLat: Float!, $maxLon: Float!) {
              stopsByBbox(minLat: $minLat, minLon: $minLon, maxLat: $maxLat, maxLon: $maxLon) {
                gtfsId name lat lon vehicleMode parentStation { gtfsId }
              }
            }""";

    /** 정류장·운행일이 데이터에 없다는 뜻이라 이동 불가능과 구분한다. */
    private static final Set<String> DATA_GAP_ERRORS = Set.of(
            "OUTSIDE_BOUNDS", "LOCATION_NOT_FOUND", "NO_STOPS_IN_RANGE", "OUTSIDE_SERVICE_PERIOD");
    /** 끝점이 길과 이어지지 않았을 때 나는 오류. 공항·역 장소 좌표가 부지 중심이면 난다. */
    private static final Set<String> UNLINKED_ENDPOINT_ERRORS = Set.of("LOCATION_NOT_FOUND", "NO_STOPS_IN_RANGE");
    /** 출발지·도착지를 하나씩 옮기면 둘 다 길과 끊긴 경우에도 두 번이면 끝난다. */
    private static final int MAX_SNAPS = 2;
    private static final double METERS_PER_DEGREE_LAT = 111_320;
    /** 정류장 재조회 때 먼저 볼 수단. 공항·항만·역처럼 장거리 수단은 근처 버스 정류장에 가려지기 쉽다. */
    private static final List<String> MODE_PREFERENCE = List.of("AIRPLANE", "FERRY", "RAIL", "COACH", "SUBWAY", "TRAM", "BUS");
    private static final int MAX_MODE_PAIRS = 3;
    /** 대중교통 요청에 이보다 긴 도보만 나오면 끝점이 정류장과 끊겼을 수 있다. 도시 안 도보 이동 한도에 맞춘다. */
    private static final int WALK_ONLY_SUSPECT_SECONDS = 30 * 60;
    private static final int LOCAL_LEG_METERS = 15_000;
    /** 하루 몇 편뿐인 지방 노선도 다음 편을 찾는 범위. */
    private static final String WIDE_SEARCH_WINDOW = "PT6H";
    /** OTP 기본 보행 속도. 출발지를 정류장으로 옮기면 그만큼 걸어간 뒤 떠나는 편을 고른다. */
    private static final double WALK_METERS_PER_SECOND = 1.33;
    /** 걸어서 닿는 시각과 출발 시각을 견줄 때 봐주는 시간(초). 좌표·시간표 분 단위 반올림 차이다. */
    private static final int BOARDING_SLACK_SECONDS = 60;
    /** 한 질의 안에서 끝점 옮기기·수단별 재조회로 여러 번 부를 때 전체가 이 배수의 제한시간을 넘지 않게 한다. */
    private static final int CALL_DEADLINE_TIMEOUTS = 3;
    /** 운행 기간 조회가 실패하면 그동안 다시 묻지 않는다. 느린 서버에서 질의마다 제한시간을 더 쓰지 않게 한다. */
    private static final Duration SERVICE_RANGE_RETRY = Duration.ofMinutes(1);

    private final FeedCoverage.File feedCoverage;
    private volatile java.util.function.Supplier<Optional<String>> managedHost;

    public void useManagedHost(java.util.function.Supplier<Optional<String>> managedHost) {
        this.managedHost = java.util.Objects.requireNonNull(managedHost);
    }

    private String baseUrl() {
        var resolver = managedHost;
        if (resolver == null) return settings.baseUrl();
        String host = resolver.get().orElseThrow(() -> new RoutingHttp.CallFailed("OTP task address not ready"));
        var base = java.net.URI.create(settings.baseUrl());
        try {
            return new java.net.URI(base.getScheme(), null, host, base.getPort(), base.getPath(), null, null).toString();
        } catch (java.net.URISyntaxException invalid) {
            throw new RoutingHttp.CallFailed("invalid OTP task address");
        }
    }

    public OtpRouteProvider(String id, ProviderSettings settings, RoutingHttp http, ObjectMapper mapper, Clock clock) {
        this(id, settings, http, mapper, clock, null);
    }

    /** @param coverageDir feed-coverage-file 상대 경로의 기준 폴더. null이면 절대 경로만 쓴다 */
    public OtpRouteProvider(String id, ProviderSettings settings, RoutingHttp http, ObjectMapper mapper, Clock clock,
                            String coverageDir) {
        super(id, settings, http, mapper, clock);
        this.feedCoverage = settings.feedCoveragePath(coverageDir).map(p -> new FeedCoverage.File(p, mapper, clock))
                .orElse(null);
    }

    @Override
    public String dataVersion() {
        return feedCoverage == null ? null : feedCoverage.version();
    }

    @Override
    public boolean bypassRouteCache() {
        // 주문형 태스크의 그래프 판만으로는 해당 주소가 실시간 갱신을 쓰는지 알 수 없다.
        return managedHost != null || feedCoverage == null || !feedCoverage.hasVersionedStaticTimetable();
    }

    private static final String SERVICE_RANGE = "{ serviceTimeRange { start end } }";
    /** 그래프는 다시 지을 때만 바뀌므로 운행 기간을 이만큼 재사용한다. */
    private static final Duration SERVICE_RANGE_TTL = Duration.ofHours(1);

    private record ServiceRange(Instant start, Instant end, Instant fetchedAt, String version) {}
    private record RangeFailure(Instant at, String version) {}

    private final ReentrantLock rangeLock = new ReentrantLock();

    private final AtomicReference<ServiceRange> serviceRange = new AtomicReference<>();
    private RangeFailure rangeFailure;
    private final ThreadLocal<Instant> deadline = new ThreadLocal<>();
    private Instant nextReadinessProbe = Instant.MIN;
    private String readinessVersion;
    private boolean lastReadiness;

    /** 같은 권역이 준비되기를 기다리는 생성들이 짧은 확인 응답을 공유한다. */
    public synchronized boolean graphReady() {
        Instant now = clock.instant();
        String version = dataVersion();
        if (now.isBefore(nextReadinessProbe) && java.util.Objects.equals(readinessVersion, version)) return lastReadiness;
        nextReadinessProbe = now.plusSeconds(2);
        readinessVersion = version;
        lastReadiness = false;
        try {
            var response = http.postJson(RoutingHttp.uri(baseUrl(), PATH, Map.of()),
                    mapper.createObjectNode().put("query", SERVICE_RANGE).toString(), Map.of(), Duration.ofSeconds(1));
            Optional<ServiceRange> range = readRange(response, version);
            range.ifPresent(serviceRange::set);
            lastReadiness = range.isPresent();
            return lastReadiness;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    @Override
    public boolean supportsArriveBy() {
        return !settings.stopToStop();
    }

    @Override
    protected RouteResult call(RouteQuery q) throws IOException {
        deadline.set(clock.instant().plus(settings.timeout().multipliedBy(CALL_DEADLINE_TIMEOUTS)));
        try {
            Optional<ServiceRange> range = serviceRange();
            Instant at = q.departAt().toInstant();
            if (range.isPresent() && (at.isBefore(range.get().start()) || at.isAfter(range.get().end()))) {
                if (q.arriveBy()) return status(RouteStatus.NOT_COVERED, "outside service period until " + range.get().end());
                return projected(q, range.get());
            }
            RouteResult r = q.arriveBy() ? plan(q, coordinate(q.origin()), coordinate(q.destination()))
                    : settings.stopToStop() ? stopToStop(q) : coordinates(q);
            RouteResult valid = range.map(sr -> withValidity(r, sr, true, q.departAt().withZoneSameInstant(zone(q)).toLocalDate())).orElse(r);
            return withFeedCoverage(valid, q);
        } finally {
            deadline.remove();
        }
    }

    private RoutingHttp.Response post(ObjectNode body) throws IOException {
        Instant until = deadline.get();
        var uri = RoutingHttp.uri(baseUrl(), PATH, Map.of());
        String json = mapper.writeValueAsString(body);
        Duration budget = RoutingHttp.clamp(settings.timeout());
        if (until != null) {
            Duration left = Duration.between(clock.instant(), until);
            if (!left.isPositive()) throw new RoutingHttp.CallFailed("call deadline exceeded");
            if (left.compareTo(budget) < 0) budget = left;
        }
        Map<String, String> headers = Map.of();
        if (managedHost != null || "127.0.0.1".equals(uri.getHost()) || "localhost".equals(uri.getHost())) {
            headers = Map.of("X-SHG-Call", java.util.UUID.randomUUID().toString(),
                    "X-SHG-Deadline-Ms", Long.toString(Instant.now().plus(budget).toEpochMilli()));
        }
        return http.postJson(uri, json, headers, budget);
    }

    /**
     * 그래프 운행 기간 밖 날짜는 시간표가 없다. 기간 안 같은 요일·같은 시각 시간표로 소요 시간만 내고 추정으로 표시한다.
     * 그 날짜 그 편이 다닌다는 뜻이 아니므로 출발 시각을 확정하지 않는다.
     */
    private RouteResult projected(RouteQuery q, ServiceRange range) throws IOException {
        ZoneId zone = zone(q);
        ZonedDateTime requested = q.departAt().withZoneSameInstant(zone);
        java.time.LocalDate last = range.end().atZone(zone).toLocalDate().minusDays(1);
        java.time.LocalDate first = range.start().atZone(zone).toLocalDate().plusDays(1);
        java.time.LocalDate day = last;
        while (day.getDayOfWeek() != requested.getDayOfWeek() && day.isAfter(first)) day = day.minusDays(1);
        if (day.getDayOfWeek() != requested.getDayOfWeek()) {
            return status(RouteStatus.NOT_COVERED, "outside service period until " + range.end());
        }
        ZonedDateTime borrowedTime = requested.with(day);
        if (!borrowedTime.toLocalTime().equals(requested.toLocalTime())) {
            return status(RouteStatus.NOT_COVERED, "local departure time absent on reference date " + day);
        }
        Duration shift = Duration.between(borrowedTime, requested);
        RouteQuery borrowed = new RouteQuery(q.origin(), q.destination(), borrowedTime, q.mode());
        RouteResult r = settings.stopToStop() ? stopToStop(borrowed) : coordinates(borrowed);
        if (r.status() == RouteStatus.UNAVAILABLE) return r;
        // 빌린 날이 감편일이면 연결이 없을 수 있다. 요청 날짜는 시간표가 없는 것이지 이동 불가능이 아니다.
        if (r.status() != RouteStatus.FOUND) {
            return status(RouteStatus.NOT_COVERED, "outside service period until " + range.end() + "; borrowed "
                    + day + " " + r.status());
        }
        RouteSource.ScheduleValidity validity = new RouteSource.ScheduleValidity(range.start(), range.end(), false, day);
        List<RouteItinerary> shifted = r.itineraries().stream().map(it -> projectTimes(it, shift, zone, validity))
                .toList();
        return new RouteResult(RouteStatus.FOUND, shifted, id, "projected from " + day + " timetable; requested date "
                + requested.toLocalDate() + " is outside service period until " + range.end(), List.of());
    }

    private static RouteItinerary projectTimes(RouteItinerary it, Duration shift, ZoneId zone,
                                            RouteSource.ScheduleValidity validity) {
        List<RouteLeg> legs = it.legs().stream().map(l -> l.shifted(projectTime(l.departure(), shift, zone),
                projectTime(l.arrival(), shift, zone))).toList();
        RouteSource s = it.source();
        return new RouteItinerary(projectTime(it.departure(), shift, zone), projectTime(it.arrival(), shift, zone),
                it.durationSeconds(),
                it.transfers(), legs, it.fares(), new RouteSource(s.providerId(), RouteBasis.ESTIMATED, s.officialData(),
                s.attribution(), s.observedAt(), s.expiresAt(), validity), it.endpointGapMeters());
    }

    /** 요청과 기준 출발의 시차를 모든 구간에 똑같이 적용해 시계가 바뀌는 날도 환승·이동 소요를 보존한다. */
    private static OffsetDateTime projectTime(OffsetDateTime time, Duration shift, ZoneId zone) {
        return time.toInstant().plus(shift).atZone(zone).toOffsetDateTime();
    }

    /** 근처 피드가 그날 운행 기간 밖이면 그 운행이 빠진 경로라 시간표를 확정하지 않는다. */
    private RouteResult withFeedCoverage(RouteResult r, RouteQuery q) {
        if (feedCoverage == null || r.status() != RouteStatus.FOUND) return r;
        java.time.LocalDate day = q.departAt().withZoneSameInstant(zone(q)).toLocalDate();
        List<FeedCoverage.Feed> lapsed = feedCoverage.get().lapsed(q.origin(), q.destination(), day);
        if (lapsed.isEmpty()) return r;
        // 도보만 나온 경로도 빠진 버스 대신 나온 것일 수 있어 함께 낮춘다.
        List<RouteItinerary> out = r.itineraries().stream().map(it -> {
            RouteSource s = it.source();
            return new RouteItinerary(it.departure(), it.arrival(), it.durationSeconds(), it.transfers(), it.legs(),
                    it.fares(), new RouteSource(s.providerId(), RouteBasis.weakest(s.basis(), RouteBasis.UNVERIFIED_SCHEDULE),
                    s.officialData(), s.attribution(), s.observedAt(), s.expiresAt(), s.validity()), it.endpointGapMeters());
        }).toList();
        String note = FeedCoverage.describe(lapsed, day);
        return new RouteResult(r.status(), out, r.providerId(), r.reason() == null ? note : r.reason() + "; " + note,
                r.attempts());
    }

    private RouteResult withValidity(RouteResult r, ServiceRange range, boolean covered, java.time.LocalDate day) {
        if (r.status() != RouteStatus.FOUND) return r;
        RouteSource.ScheduleValidity v = new RouteSource.ScheduleValidity(range.start(), range.end(), covered, day);
        return new RouteResult(r.status(), r.itineraries().stream().map(it -> new RouteItinerary(it.departure(),
                it.arrival(), it.durationSeconds(), it.transfers(), it.legs(), it.fares(), withValidity(it.source(), v),
                it.endpointGapMeters())).toList(), r.providerId(), r.reason(), r.attempts());
    }

    private static RouteSource withValidity(RouteSource s, RouteSource.ScheduleValidity v) {
        return new RouteSource(s.providerId(), s.basis(), s.officialData(), s.attribution(), s.observedAt(),
                s.expiresAt(), v);
    }

    /** 운행 기간을 못 읽으면 막지 않고 OTP 판정에 맡긴다. */
    private Optional<ServiceRange> serviceRange() {
        // 같은 그래프의 첫 병렬 조회가 계산 대기열에 운행 기간 요청을 여러 번 넣지 않는다.
        try {
            if (!rangeLock.tryLock(RoutingHttp.clamp(settings.timeout()).toNanos(), TimeUnit.NANOSECONDS)) {
                throw new RoutingHttp.CallFailed("service range deadline exceeded");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RoutingHttp.CallFailed("interrupted");
        }
        try {
            return refreshRange(dataVersion());
        } finally {
            rangeLock.unlock();
        }
    }

    private Optional<ServiceRange> refreshRange(String version) {
        ServiceRange cached = serviceRange.get();
        if (cached != null && !java.util.Objects.equals(version, cached.version())) cached = null;
        Instant now = clock.instant();
        if (cached != null && cached.fetchedAt().plus(SERVICE_RANGE_TTL).isAfter(now)) {
            return Optional.of(cached);
        }
        if (rangeFailure != null && java.util.Objects.equals(version, rangeFailure.version())
                && rangeFailure.at().plus(SERVICE_RANGE_RETRY).isAfter(now)) return Optional.ofNullable(cached);
        try {
            RoutingHttp.Response r = post(mapper.createObjectNode().put("query", SERVICE_RANGE));
            var fresh = readRange(r, version);
            if (fresh.isPresent()) {
                rangeFailure = null;
                serviceRange.set(fresh.get());
                return fresh;
            }
        } catch (IOException | RuntimeException e) {
            if (Thread.currentThread().isInterrupted()) throw new RoutingHttp.CallFailed("interrupted");
        }
        rangeFailure = new RangeFailure(now, version);
        return Optional.ofNullable(cached);
    }

    private Optional<ServiceRange> readRange(RoutingHttp.Response response, String version) throws IOException {
        JsonNode range = response.ok() ? json(response.body()).path("data").path("serviceTimeRange") : null;
        if (range == null || !range.path("start").isIntegralNumber() || !range.path("end").isIntegralNumber()) {
            return Optional.empty();
        }
        Instant start = Instant.ofEpochSecond(range.path("start").asLong());
        Instant end = Instant.ofEpochSecond(range.path("end").asLong());
        return start.isBefore(end) ? Optional.of(new ServiceRange(start, end, clock.instant(), version)) : Optional.empty();
    }

    /** 시간표만 넣은 그래프는 좌표를 길에 붙일 수 없어 양 끝을 가까운 정류장으로 바꿔 묻는다. */
    private RouteResult stopToStop(RouteQuery q) throws IOException {
        Optional<NamedStop> from = nearestStop(q.origin());
        Optional<NamedStop> to = nearestStop(q.destination());
        if (from.isEmpty() || to.isEmpty()) {
            return status(RouteStatus.NOT_COVERED, "no stop within " + settings.snapToStopMeters() + "m");
        }
        if (from.get().boardingId().equals(to.get().boardingId())) return status(RouteStatus.NOT_COVERED, "same stop");
        RouteResult result = plan(q, stop(from.get()), stop(to.get()));
        if (result.status() != RouteStatus.FOUND) return result;
        int gap = meters(q.origin(), from.get().point()) + meters(q.destination(), to.get().point());
        return new RouteResult(RouteStatus.FOUND, result.itineraries().stream().map(it -> it.withEndpointGap(gap))
                .toList(), id, "stops " + from.get().name() + " → " + to.get().name(), List.of());
    }

    /**
     * 양 끝에서 수단별로 가장 가까운 정류장을 골라 같은 수단끼리 묻는다. 공항 옆 버스 정류장끼리 물으면 항공편을 놓친다.
     * 응답 시간을 묶기 위해 장거리 수단부터 MAX_MODE_PAIRS 쌍만 시도한다.
     */
    private RouteResult stopToStopByMode(RouteQuery q) throws IOException {
        Map<String, NamedStop> from = nearestByMode(q.origin());
        Map<String, NamedStop> to = nearestByMode(q.destination());
        RouteResult failure = null;
        int tried = 0;
        for (String mode : MODE_PREFERENCE) {
            NamedStop a = from.get(mode);
            NamedStop b = to.get(mode);
            if (a == null || b == null || a.boardingId().equals(b.boardingId())) continue;
            if (tried++ >= MAX_MODE_PAIRS) break;
            RouteResult r = plan(afterWalk(q, meters(q.origin(), a.point())), stop(a), stop(b));
            if (r.status() == RouteStatus.UNAVAILABLE) {
                if (failure == null || isAdmissionRejection(failure)) failure = r;
                continue;
            }
            if (r.status() != RouteStatus.FOUND) continue;
            List<RouteItinerary> boardable = boardable(q, r.itineraries(), true,
                    new int[]{meters(q.origin(), a.point()), meters(q.destination(), b.point())});
            if (boardable.isEmpty()) continue;
            return new RouteResult(RouteStatus.FOUND, boardable, id,
                    "stops " + a.name() + " → " + b.name() + " (" + mode + ")", List.of());
        }
        // 일부 정류장 쌍을 확인하지 못하면 미운행을 증명할 수 없다.
        if (failure != null) return failure;
        return status(RouteStatus.NO_CONNECTION, "no connection between nearby stops");
    }

    private RouteResult coordinates(RouteQuery q) throws IOException {
        RouteQuery current = q;
        List<String> snaps = new ArrayList<>();
        int[] snapped = {0, 0};
        ObjectNode originNode = coordinate(current.origin());
        ObjectNode destinationNode = coordinate(current.destination());
        RouteResult result = initialCoordinatePlan(q, originNode, destinationNode);
        while (snaps.size() < MAX_SNAPS && settings.snapToStopMeters() > 0 && unlinkedEndpoint(result) != null) {
            boolean origin = "FROM".equals(unlinkedEndpoint(result));
            GeoPoint from = origin ? current.origin() : current.destination();
            Optional<NamedStop> stop = nearestStop(from);
            if (stop.isEmpty()) break;
            int meters = meters(from, stop.get().point());
            current = origin
                    ? afterWalk(new RouteQuery(stop.get().point(), current.destination(), current.departAt(),
                            current.mode()), meters)
                    : new RouteQuery(current.origin(), stop.get().point(), current.departAt(), current.mode());
            // 정류장 좌표로 다시 물으면 둘레에 길이 없는 선착장·추출 밖 항구에서 같은 오류가 나서 정류장 id로 묻는다.
            ObjectNode node = stop.get().id() == null || stop.get().id().isBlank() ? coordinate(stop.get().point()) : stop(stop.get());
            if (origin) originNode = node;
            else destinationNode = node;
            snapped[origin ? 0 : 1] = meters;
            snaps.add((origin ? "origin" : "destination") + " snapped to " + stop.get().name() + " " + meters + "m");
            result = plan(current, originNode, destinationNode);
        }
        if (result.status() == RouteStatus.FOUND && !snaps.isEmpty()) {
            boolean originMoved = !current.origin().equals(q.origin());
            List<RouteItinerary> withTransit = boardable(q, result.itineraries(), originMoved, snapped);
            // 역으로 물으면 가장 가까운 정류장이 아닌 같은 역의 다른 승강장·선착장에서 탈 수 있다. 그곳까지 걸어서 못 타면 다시 묻는다.
            if (withTransit.isEmpty() && originMoved && result.itineraries().stream().anyMatch(RouteItinerary::usesTransit)) {
                int farthest = result.itineraries().stream().filter(RouteItinerary::usesTransit)
                        .mapToInt(it -> meters(q.origin(), it.legs().getFirst().from())).max().orElse(0);
                RouteResult again = plan(afterWalk(new RouteQuery(current.origin(), current.destination(), q.departAt(),
                        q.mode()), farthest), originNode, destinationNode);
                if (again.status() == RouteStatus.UNAVAILABLE) return again;
                if (again.status() == RouteStatus.FOUND) withTransit = boardable(q, again.itineraries(), true, snapped);
            }
            // 옮긴 끝점까지 걷기만 하는 경로는 원래 목적지에 닿은 것이 아니다(물 건너 정류장으로 옮긴 경우 등).
            if (withTransit.isEmpty()) {
                return status(RouteStatus.NOT_COVERED, "unlinked endpoint; " + String.join("; ", snaps)
                        + " gives walking only or no catchable departure");
            }
            return new RouteResult(RouteStatus.FOUND, withTransit, id, String.join("; ", snaps), List.of());
        }
        // 공항·항만 정류장은 길에 붙어도 걸어 닿지 못하는 섬에 놓여, 좌표 조회가 연결 없음이나 먼 도보로 이어진다.
        if (settings.snapToStopMeters() > 0 && (result.status() == RouteStatus.NO_CONNECTION || longWalkAtEnds(q, result))) {
            try {
                RouteResult viaStops = stopToStopByMode(q);
                if (viaStops.status() == RouteStatus.UNAVAILABLE
                        && result.itineraries().stream().noneMatch(RouteItinerary::usesTransit)) return viaStops;
                if (viaStops.status() == RouteStatus.FOUND && arrivesEarlier(viaStops, result)) return viaStops;
            } catch (RoutingHttp.CallFailed | IOException failure) {
                if (Thread.currentThread().isInterrupted() || result.itineraries().stream().noneMatch(RouteItinerary::usesTransit)) {
                    throw failure;
                }
            }
        }
        return result;
    }

    /**
     * 끝점을 옮긴 경로 중 대중교통을 타고, 요청 좌표에서 실제로 처음 탄 곳까지 걸어가 탈 수 있는 것. 끝점 간격은 실제로 탄 곳과
     * 내린 곳까지의 거리다(역으로 물으면 가장 가까운 정류장보다 멀 수 있다).
     *
     * @param snapped 출발지·도착지를 옮긴 정류장까지의 거리(m). 옮기지 않았으면 0
     */
    private List<RouteItinerary> boardable(RouteQuery q, List<RouteItinerary> itineraries, boolean originMoved,
                                           int[] snapped) {
        List<RouteItinerary> out = new ArrayList<>();
        for (RouteItinerary it : itineraries) {
            if (!it.usesTransit() || it.legs().isEmpty()) continue;
            int start = Math.max(snapped[0], meters(q.origin(), it.legs().getFirst().from()));
            int end = Math.max(snapped[1], meters(it.legs().getLast().to(), q.destination()));
            long walkSeconds = Math.round(start / WALK_METERS_PER_SECOND);
            if (originMoved && it.departure().isBefore(q.departAt().toOffsetDateTime().plusSeconds(walkSeconds)
                    .minusSeconds(BOARDING_SLACK_SECONDS))) continue;
            out.add(it.withEndpointGap(start + end));
        }
        return out;
    }

    /** 옮긴 정류장까지 걸어간 뒤에 떠나는 편만 탈 수 있다. 걷는 시간은 호출부가 끝점 간격으로 더한다. */
    private static RouteQuery afterWalk(RouteQuery q, int meters) {
        return new RouteQuery(q.origin(), q.destination(),
                q.departAt().plusSeconds(Math.round(meters / WALK_METERS_PER_SECOND)), q.mode());
    }

    /** 근거리 출발편은 기한이 짧을 때 임박한 편을 먼저 찾는다. 빈 결과로 저빈도 노선을 배제하지 않는다. */
    private RouteResult initialCoordinatePlan(RouteQuery q, ObjectNode origin, ObjectNode destination) throws IOException {
        Duration window = settings.initialDepartureWindow();
        if (window.isPositive() && q.mode() == TravelMode.TRANSIT && meters(q.origin(), q.destination()) <= LOCAL_LEG_METERS
                && RoutingHttp.clamp(settings.timeout()).compareTo(settings.timeout()) < 0) {
            RouteResult near = plan(q, origin, destination, window.toString());
            if (near.status() != RouteStatus.FOUND && near.status() != RouteStatus.NO_CONNECTION) return near;
            if (near.itineraries().stream().anyMatch(it -> it.usesTransit()
                    || it.durationSeconds() <= window.toSeconds())) return near;
        }
        return plan(q, origin, destination);
    }

    /** 배차가 몇 시간에 한 편인 노선은 기본 탐색 범위 밖에 다음 편이 있어 한 번 넓혀 다시 묻는다. */
    private RouteResult plan(RouteQuery q, ObjectNode origin, ObjectNode destination) throws IOException {
        RouteResult r = plan(q, origin, destination, null);
        if (r.status() == RouteStatus.NO_CONNECTION && "NO_TRANSIT_CONNECTION_IN_SEARCH_WINDOW".equals(r.reason())) {
            return plan(q, origin, destination, WIDE_SEARCH_WINDOW);
        }
        return r;
    }

    private RouteResult plan(RouteQuery q, ObjectNode origin, ObjectNode destination, String window) throws IOException {
        ObjectNode body = requestBody(q);
        if (window != null) ((ObjectNode) body.path("variables")).put("window", window);
        ObjectNode v = (ObjectNode) body.path("variables");
        v.set("origin", origin);
        v.set("destination", destination);
        RoutingHttp.Response r = post(body);
        if (!r.ok()) return unavailable(rejectionReason(r));
        return parse(json(r.body()), q);
    }

    private static final Map<String, String> GUARD_REJECTIONS = Map.of(
            "starting", "otp starting",
            "expired", "otp deadline before admission",
            "queue-full", "otp queue full",
            "queue-deadline", "otp deadline in queue",
            "cancelled", "otp interrupted in queue",
            "interrupted", "otp interrupted in queue");

    private static String rejectionReason(RoutingHttp.Response response) {
        String fallback = "http " + response.status();
        return response.otpRejection() == null ? fallback : GUARD_REJECTIONS.getOrDefault(response.otpRejection(), fallback);
    }

    /** 가드가 명시한 수용 제한은 공급자 장애와 별개다. */
    public static boolean isAdmissionRejection(RouteResult result) {
        String reason = result.reason();
        return result.status() == RouteStatus.UNAVAILABLE && reason != null && GUARD_REJECTIONS.containsValue(reason);
    }

    /** 모든 경로가 먼 도보만이거나 처음·끝 도보가 길면 끝점이 정류장과 끊긴 것으로 본다. */
    private static boolean longWalkAtEnds(RouteQuery q, RouteResult r) {
        return q.mode() == TravelMode.TRANSIT && r.status() == RouteStatus.FOUND
                && r.itineraries().stream().allMatch(it -> it.usesTransit()
                ? longWalk(it.legs().getFirst()) || longWalk(it.legs().getLast())
                : it.durationSeconds() > WALK_ONLY_SUSPECT_SECONDS);
    }

    private static boolean longWalk(RouteLeg leg) {
        return leg.mode() == LegMode.WALK && leg.durationSeconds() > WALK_ONLY_SUSPECT_SECONDS;
    }

    /** 정류장끼리 낸 경로는 끝점 간격을 걷는 시간이 빠져 있어 그만큼 더해 비교한다. */
    private static boolean arrivesEarlier(RouteResult viaStops, RouteResult coordinates) {
        if (coordinates.status() != RouteStatus.FOUND) return true;
        RouteItinerary stops = viaStops.earliestArrival().orElseThrow();
        OffsetDateTime withWalk = stops.arrival().plusSeconds(Math.round(stops.endpointGapMeters() / WALK_METERS_PER_SECOND));
        return withWalk.isBefore(coordinates.earliestArrival().orElseThrow().arrival());
    }

    /** NOT_COVERED 사유가 끝점이 길과 끊긴 경우면 FROM 또는 TO, 아니면 null. */
    private static String unlinkedEndpoint(RouteResult r) {
        if (r.status() != RouteStatus.NOT_COVERED || r.reason() == null) return null;
        String[] codeAndField = r.reason().split("@", 2);
        return codeAndField.length == 2 && UNLINKED_ENDPOINT_ERRORS.contains(codeAndField[0])
                && Set.of("FROM", "TO").contains(codeAndField[1]) ? codeAndField[1] : null;
    }

    /** @param station 상위 역 id. 있으면 그 역의 모든 승강장·선착장에서 탈 수 있게 역으로 묻는다 */
    record NamedStop(String id, String name, GeoPoint point, String mode, String station) {
        NamedStop(String id, String name, GeoPoint point, String mode) {
            this(id, name, point, mode, null);
        }

        String boardingId() {
            return station != null && !station.isBlank() ? station : id;
        }
    }

    private ObjectNode coordinate(GeoPoint p) {
        ObjectNode n = mapper.createObjectNode();
        n.putObject("location").putObject("coordinate").put("latitude", p.lat()).put("longitude", p.lng());
        return n;
    }

    private ObjectNode stop(NamedStop s) {
        ObjectNode n = mapper.createObjectNode();
        n.putObject("location").putObject("stopLocation").put("stopLocationId", s.boardingId());
        return n;
    }

    private static int meters(GeoPoint a, GeoPoint b) {
        return (int) Math.round(GeoUtils.haversine(a.lat(), a.lng(), b.lat(), b.lng()) * 1000);
    }

    private Map<String, NamedStop> nearestByMode(GeoPoint p) throws IOException {
        Map<String, NamedStop> out = new java.util.HashMap<>();
        for (NamedStop s : stopsNear(p)) out.putIfAbsent(s.mode(), s);
        return out;
    }

    /** 걷는 길로 찾는 stopsByRadius는 길과 끊긴 점에서 비므로 사각형으로 찾고 직선거리로 고른다. */
    private Optional<NamedStop> nearestStop(GeoPoint p) throws IOException {
        return stopsNear(p).stream()
                .filter(s -> settings.stopModes().isEmpty() || settings.stopModes().contains(s.mode())).findFirst();
    }

    /** snapToStopMeters 안 정류장을 가까운 순으로. */
    private List<NamedStop> stopsNear(GeoPoint p) throws IOException {
        int radius = settings.snapToStopMeters();
        double dLat = radius / METERS_PER_DEGREE_LAT;
        double dLng = radius / (METERS_PER_DEGREE_LAT * Math.cos(Math.toRadians(p.lat())));
        ObjectNode body = mapper.createObjectNode();
        body.put("query", STOPS_IN_BBOX);
        ObjectNode v = body.putObject("variables");
        v.put("minLat", p.lat() - dLat);
        v.put("minLon", p.lng() - dLng);
        v.put("maxLat", p.lat() + dLat);
        v.put("maxLon", p.lng() + dLng);
        RoutingHttp.Response r = post(body);
        // 정류장 조회 실패를 빈 목록으로 두면 데이터 밖으로 분류돼 캐시된다.
        if (!r.ok()) throw new RoutingHttp.CallFailed(rejectionReason(r));
        JsonNode root = json(r.body());
        JsonNode stops = root.path("data").path("stopsByBbox");
        if (hasErrors(root) || !stops.isArray()) throw new RoutingHttp.CallFailed("invalid stop response");
        List<NamedStop> out = new ArrayList<>();
        for (JsonNode s : stops) {
            if (!s.path("lat").isNumber() || !s.path("lon").isNumber()) {
                throw new RoutingHttp.CallFailed("invalid stop coordinates");
            }
            GeoPoint at = new GeoPoint(s.path("lat").asDouble(), s.path("lon").asDouble());
            if (meters(p, at) <= radius) {
                out.add(new NamedStop(s.path("gtfsId").asText(), s.path("name").asText(), at, s.path("vehicleMode").asText(),
                        s.path("parentStation").path("gtfsId").asText(null)));
            }
        }
        out.sort(java.util.Comparator.comparingInt(x -> meters(p, x.point())));
        return out;
    }

    ObjectNode requestBody(RouteQuery q) {
        ObjectNode body = mapper.createObjectNode();
        body.put("query", q.arriveBy() ? ARRIVE_BY_QUERY : QUERY);
        ObjectNode v = body.putObject("variables");
        v.put("dt", q.departAt().toOffsetDateTime().toString());
        v.put("first", ITINERARIES);
        ObjectNode modes = v.putObject("modes");
        switch (q.mode()) {
            case TRANSIT -> modes.putArray("direct").add("WALK");
            case WALK -> modes.put("directOnly", true).putArray("direct").add("WALK");
            case BICYCLE -> modes.put("directOnly", true).putArray("direct").add("BICYCLE");
            case CAR, TAXI -> modes.put("directOnly", true).putArray("direct").add("CAR");
        }
        return body;
    }

    private static boolean hasErrors(JsonNode root) {
        JsonNode errors = root.path("errors");
        return !errors.isMissingNode() && (!errors.isArray() || !errors.isEmpty());
    }

    RouteResult parse(JsonNode root, RouteQuery q) {
        if (hasErrors(root)) {
            for (JsonNode error : root.path("errors")) {
                if (error.path("message").asText("").contains("TIMEOUT")) return unavailable("otp timeout");
            }
            return unavailable("graphql error");
        }
        JsonNode plan = root.path("data").path("planConnection");
        if (!plan.path("edges").isArray()) return unavailable("missing itinerary response");
        JsonNode errors = plan.path("routingErrors");
        if (!errors.isMissingNode() && !errors.isArray()) return unavailable("invalid routing errors");
        for (JsonNode error : errors) {
            if (!error.path("code").isTextual()) return unavailable("invalid routing error");
            if ("TIMEOUT".equals(error.path("code").asText())) return unavailable("otp timeout");
        }
        List<RouteItinerary> all = new ArrayList<>();
        for (JsonNode edge : plan.path("edges")) {
            JsonNode node = edge.path("node");
            JsonNode legs = node.path("legs");
            if (!legs.isArray() || legs.isEmpty()) return unavailable("missing itinerary legs");
            all.add(itinerary(node));
        }
        List<RouteItinerary> itineraries = q.arriveBy()
                ? all.stream().filter(it -> !it.arrival().isAfter(q.departAt().toOffsetDateTime())).toList()
                : q.mode() == TravelMode.TRANSIT ? dropSlowerThanTransit(all) : all;
        if (!itineraries.isEmpty()) return RouteResult.found(id, itineraries);
        // 연결 없음으로 분류하면 데이터 공백인데도 끝점 옮기기가 일어나지 않고 그대로 캐시된다.
        String firstCode = null;
        for (JsonNode error : errors) {
            String code = error.path("code").asText("");
            if (DATA_GAP_ERRORS.contains(code)) {
                return status(RouteStatus.NOT_COVERED, code + "@" + error.path("inputField").asText(""));
            }
            if (firstCode == null && !code.isEmpty()) firstCode = code;
        }
        return status(RouteStatus.NO_CONNECTION, firstCode == null ? "no itinerary" : firstCode);
    }

    /** OTP는 대중교통 요청에도 도보만 쓰는 경로를 늘 함께 준다. 대중교통보다 늦게 닿는 도보 경로는 몇 시간짜리라도 섞여 든다. */
    private static List<RouteItinerary> dropSlowerThanTransit(List<RouteItinerary> all) {
        Optional<OffsetDateTime> transitArrival = all.stream().filter(RouteItinerary::usesTransit)
                .map(RouteItinerary::arrival).min(OffsetDateTime::compareTo);
        if (transitArrival.isEmpty()) return all;
        return all.stream().filter(it -> it.usesTransit() || !it.arrival().isAfter(transitArrival.get())).toList();
    }

    private RouteItinerary itinerary(JsonNode n) {
        List<RouteLeg> legs = new ArrayList<>();
        boolean realtime = false;
        boolean transit = false;
        for (JsonNode l : n.path("legs")) {
            boolean rt = l.path("realTime").asBoolean(false);
            boolean transitLeg = l.path("transitLeg").asBoolean(false);
            realtime |= rt;
            transit |= transitLeg;
            JsonNode route = l.path("route");
            String operator = route.isMissingNode() || route.isNull() ? null : text(route.path("agency").path("name"));
            LegMode mode = mode(l.path("mode").asText());
            String geometry = switch (mode) {
                case WALK, BICYCLE, BUS, RAIL, TRAM, SUBWAY, CABLE -> polyline6(l.path("legGeometry"));
                default -> null;
            };
            legs.add(new RouteLeg(mode,
                    text(l.path("from").path("name")), text(l.path("to").path("name")),
                    point(l.path("from")), point(l.path("to")),
                    time(l.path("start")), time(l.path("end")),
                    (int) Math.round(l.path("duration").asDouble()),
                    l.path("distance").isNumber() ? (int) Math.round(l.path("distance").asDouble()) : null,
                    route.isMissingNode() || route.isNull() ? null
                            : firstNonBlank(text(route.path("shortName")), text(route.path("longName"))),
                    operator, rt, transitLeg && unverified(route.path("gtfsId").asText(""), operator),
                    transitLeg ? boarding(l) : null, null, detail(l.path("mode").asText()), geometry));
        }
        legs = withLegFares(legs, n.path("legs"));
        RouteBasis basis = realtime ? RouteBasis.REALTIME : transit ? RouteBasis.GTFS_SCHEDULE : RouteBasis.ROAD_NETWORK;
        if (legs.stream().anyMatch(RouteLeg::unverifiedSchedule)) basis = RouteBasis.UNVERIFIED_SCHEDULE;
        return new RouteItinerary(OffsetDateTime.parse(n.path("start").asText()),
                OffsetDateTime.parse(n.path("end").asText()), n.path("duration").asInt(),
                n.path("numberOfTransfers").asInt(0), legs, List.of(), source(basis));
    }

    /**
     * OTP의 Google polyline5 델타를 저장 계약의 polyline6으로 바꾼다.
     * 큰 응답과 범위를 벗어난 좌표는 경로선을 저장하지 않는다.
     */
    static String polyline6(JsonNode geometry) {
        String points = geometry.path("points").asText(null);
        int coordinates = geometry.path("length").asInt(0);
        if (points == null || points.length() > 24_000 || coordinates < 2 || coordinates > 6000) return null;
        var encoded = new StringBuilder(points.length());
        int cursor = 0;
        long latitude = 0;
        long longitude = 0;
        for (int component = 0; component < coordinates * 2; component++) {
            int shift = 0;
            long value = 0;
            int v;
            do {
                if (shift > 25 || cursor == points.length()) return null;
                v = points.charAt(cursor++) - 63;
                if (v < 0 || v > 63) return null;
                value |= (long) (v & 31) << shift;
                shift += 5;
            } while (v >= 32);
            long delta = (value & 1) == 0 ? value >> 1 : ~(value >> 1);
            if (component % 2 == 0) latitude += delta; else longitude += delta;
            if (Math.abs(latitude) > 9_000_000 || Math.abs(longitude) > 18_000_000) return null;
            value = delta < 0 ? ~(delta * 20) : delta * 20;
            while (value >= 32) {
                encoded.append((char) ((value & 31) + 95));
                value >>= 5;
            }
            encoded.append((char) (value + 63));
        }
        return cursor == points.length() && encoded.length() <= 32_000 ? encoded.toString() : null;
    }

    static RouteLeg.Boarding boarding(JsonNode l) {
        JsonNode route = l.path("route");
        JsonNode agency = route.path("agency");
        JsonNode trip = l.path("trip");
        return new RouteLeg.Boarding(text(route.path("gtfsId")), text(trip.path("gtfsId")), text(agency.path("gtfsId")),
                text(agency.path("url")), route.path("type").isNumber() ? route.path("type").asInt() : null,
                firstNonBlank(text(l.path("headsign")), text(trip.path("tripHeadsign"))),
                text(l.path("from").path("stop").path("gtfsId")), text(l.path("to").path("stop").path("gtfsId")),
                text(l.path("from").path("stop").path("platformCode")),
                text(l.path("to").path("stop").path("platformCode")), text(l.path("serviceDate")), null);
    }

    /** 탈 것마다 GTFS 요금을 붙인다. 요금이 없는 탈 것은 비워 두어 요금표가 채우게 한다. */
    static List<RouteLeg> withLegFares(List<RouteLeg> legs, JsonNode raw) {
        List<com.shg.trip.shgtrip.domain.routing.Fare> fares = fares(raw);
        List<RouteLeg> out = new ArrayList<>(legs.size());
        for (int i = 0; i < legs.size(); i++) out.add(fares.get(i) == null ? legs.get(i) : legs.get(i).withFare(fares.get(i)));
        return out;
    }

    /**
     * GTFS 요금(fare_attributes)으로 OTP가 낸 탈 것별 승차권. 같은 사용 id는 갈아타기를 한 장으로 덮는 표라 처음 탄 구간에만
     * 금액을 두고 뒤 구간은 0이다. 매체가 여럿이면 현금처럼 매체를 가리지 않는 상품, 없으면 가장 비싼 상품을 쓴다(교통카드
     * 할인은 여행자가 카드를 가졌는지 모른다).
     *
     * @return 구간 순서대로, 요금이 없거나 대중교통이 아닌 구간은 null
     */
    static List<com.shg.trip.shgtrip.domain.routing.Fare> fares(JsonNode legs) {
        java.util.Set<String> uses = new java.util.HashSet<>();
        List<com.shg.trip.shgtrip.domain.routing.Fare> out = new ArrayList<>();
        for (JsonNode l : legs) {
            JsonNode chosen = null;
            String useId = null;
            JsonNode products = l.path("transitLeg").asBoolean(false) ? l.path("fareProducts")
                    : com.fasterxml.jackson.databind.node.MissingNode.getInstance();
            for (JsonNode use : products) {
                JsonNode product = use.path("product");
                JsonNode price = product.path("price");
                if (!price.path("amount").isNumber() || !product.path("riderCategory").isNull()
                        && !product.path("riderCategory").isMissingNode()) continue;
                boolean anyMedium = product.path("medium").isNull() || product.path("medium").isMissingNode();
                boolean chosenAnyMedium = chosen != null && (chosen.path("medium").isNull()
                        || chosen.path("medium").isMissingNode());
                if (chosen == null || anyMedium && !chosenAnyMedium || anyMedium == chosenAnyMedium
                        && price.path("amount").asDouble() > chosen.path("price").path("amount").asDouble()) {
                    chosen = product;
                    useId = use.path("id").asText();
                }
            }
            String code = chosen == null ? null : chosen.path("price").path("currency").path("code").asText(null);
            if (code == null) {
                out.add(null);
                continue;
            }
            java.math.BigDecimal amount = uses.add(useId)
                    ? java.math.BigDecimal.valueOf(chosen.path("price").path("amount").asDouble())
                    : java.math.BigDecimal.ZERO;
            out.add(new com.shg.trip.shgtrip.domain.routing.Fare(amount, code,
                    com.shg.trip.shgtrip.domain.routing.Fare.Kind.TICKET, "gtfs-fares"));
        }
        return out;
    }

    /** OTP 노선 id는 "피드id:노선id"다. */
    private boolean unverified(String routeId, String operator) {
        int sep = routeId.indexOf(':');
        boolean uncertainOperator = !settings.unverifiedAgencies().isEmpty()
                && (operator == null || settings.unverifiedAgencies().contains(operator));
        return uncertainOperator || sep > 0 && settings.unverifiedFeeds().contains(routeId.substring(0, sep));
    }

    /** 예측 시각이 있으면 그것을, 없으면 시간표 시각을 쓴다. */
    private static OffsetDateTime time(JsonNode place) {
        String estimated = place.path("estimated").path("time").asText(null);
        return OffsetDateTime.parse(estimated != null ? estimated : place.path("scheduledTime").asText());
    }

    private static GeoPoint point(JsonNode place) {
        return new GeoPoint(place.path("lat").asDouble(), place.path("lon").asDouble());
    }

    static BoardingConditions detail(String otp) {
        return switch (otp) {
            case "MONORAIL" -> BoardingConditions.service(BoardingConditions.Service.MONORAIL);
            case "FUNICULAR" -> BoardingConditions.service(BoardingConditions.Service.FUNICULAR);
            case "GONDOLA", "CABLE_CAR" -> BoardingConditions.service(BoardingConditions.Service.CABLE_CAR);
            case "COACH" -> BoardingConditions.service(BoardingConditions.Service.INTERCITY_BUS);
            default -> null;
        };
    }

    static LegMode mode(String otp) {
        return switch (otp) {
            case "WALK" -> LegMode.WALK;
            case "BICYCLE", "SCOOTER" -> LegMode.BICYCLE;
            case "CAR" -> LegMode.CAR;
            case "BUS", "COACH", "TROLLEYBUS" -> LegMode.BUS;
            case "TRAM" -> LegMode.TRAM;
            case "SUBWAY", "MONORAIL" -> LegMode.SUBWAY;
            case "RAIL" -> LegMode.RAIL;
            case "FERRY" -> LegMode.FERRY;
            case "AIRPLANE" -> LegMode.AIR;
            case "GONDOLA", "CABLE_CAR", "FUNICULAR" -> LegMode.CABLE;
            default -> LegMode.OTHER;
        };
    }

    private static String text(JsonNode n) {
        return n.isMissingNode() || n.isNull() ? null : n.asText();
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }
}
