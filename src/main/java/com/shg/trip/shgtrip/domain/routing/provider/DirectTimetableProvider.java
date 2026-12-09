package com.shg.trip.shgtrip.domain.routing.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.routing.BoardingConditions;
import com.shg.trip.shgtrip.domain.routing.Fare;
import com.shg.trip.shgtrip.domain.routing.GeoPoint;
import com.shg.trip.shgtrip.domain.routing.LegMode;
import com.shg.trip.shgtrip.domain.routing.RouteBasis;
import com.shg.trip.shgtrip.domain.routing.RouteItinerary;
import com.shg.trip.shgtrip.domain.routing.RouteLeg;
import com.shg.trip.shgtrip.domain.routing.RouteQuery;
import com.shg.trip.shgtrip.domain.routing.RouteResult;
import com.shg.trip.shgtrip.domain.routing.RouteSource;
import com.shg.trip.shgtrip.domain.routing.RouteStatus;
import com.shg.trip.shgtrip.domain.routing.RoutingProperties;
import com.shg.trip.shgtrip.domain.routing.TravelMode;
import com.shg.trip.shgtrip.global.util.GeoUtils;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 기간·판·승강장 쌍을 고정한 직통 후보. 목록 밖의 편이나 다른 역으로의 환승은 판정하지 않는다. */
public final class DirectTimetableProvider extends AbstractRouteProvider {
    public static final int INDEX_LIMIT_BYTES = 8 << 20;
    private record Service(String origin, String destination, String trip, String route, int type,
                           long start, long end, Boolean accessible, String serviceNumber,
                           BoardingConditions.Service service, Fare fare) {}
    private record Index(String feed, String sha256, String attribution, LocalDate serviceDate, ZoneId zone,
                         Map<String, GeoPoint> stops, List<Service> services, Map<String, String> stopNames,
                         RouteBasis basis, Instant capturedAt, Instant validUntil, Set<String> walkStops,
                         Map<String, Long> boardingPlaces) {}
    private record Edition(Index index, Map<RouteQuery.StopPair, List<Service>> byStop,
                           Map<GeoPoint, String> uniqueStops, Instant expires) {}
    private record Match(Edition edition, RouteQuery.StopPair pair) {}
    private record Publication(String version, List<Edition> editions) {}
    public record WalkAccess(RouteQuery.StopPair pair, GeoPoint from, GeoPoint to) {}

    private final URI objectPointer;
    private volatile Publication publication = new Publication(null, List.of());

    public DirectTimetableProvider(String id, RoutingProperties.ProviderSettings settings, ObjectMapper mapper, Clock clock) {
        super(id, settings, null, mapper, clock);
        var uri = URI.create(settings.baseUrl());
        if (!settings.commercialUse() || settings.stopToStop()
                || !settings.modes().equals(java.util.Set.of(TravelMode.TRANSIT))) {
            throw new IllegalArgumentException("invalid direct timetable configuration");
        }
        if ("s3".equals(uri.getScheme())) {
            if (uri.getHost() == null || uri.getPort() != -1 || uri.getUserInfo() != null
                    || uri.getQuery() != null || uri.getFragment() != null
                    || !uri.getRawPath().matches("/routing/direct/[a-z0-9]+(?:-[a-z0-9]+)*/current\\.json")) {
                throw new IllegalArgumentException("invalid direct timetable pointer");
            }
            objectPointer = uri;
            return;
        }
        objectPointer = null;
        try {
            Path file = Path.of(uri);
            if (Files.size(file) > INDEX_LIMIT_BYTES) {
                throw new IllegalArgumentException("invalid direct timetable configuration");
            }
            String name = file.getFileName().toString();
            if (!name.matches("[a-f0-9]{64}\\.json")) throw new IllegalArgumentException("invalid index digest");
            install(name.substring(0, 64), Files.readAllBytes(file));
        } catch (IOException e) {
            throw new IllegalArgumentException("invalid direct timetable", e);
        }
    }

    public URI objectPointer() { return objectPointer; }

    public void suspendPublication() {
        if (objectPointer != null) publication = new Publication("disabled", List.of());
    }

    public void install(String digest, byte[] bytes) throws IOException {
        try {
            if (bytes.length > INDEX_LIMIT_BYTES
                    || !digest.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))) {
                throw new IllegalArgumentException("invalid index digest or size");
            }
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
        var root = mapper.readTree(bytes);
        List<Index> index = root.isArray()
                ? mapper.readerForListOf(Index.class).readValue(root.traverse(mapper))
                : List.of(mapper.treeToValue(root, Index.class));
        if (index.isEmpty() || index.stream().map(i -> Map.entry(i.feed(), i.serviceDate())).distinct().count() != index.size()) {
            throw new IllegalArgumentException("empty or duplicate direct timetable editions");
        }
        publication = new Publication(digest, index.stream().map(DirectTimetableProvider::edition).toList());
    }

    private static Edition edition(Index index) {
        if (!index.sha256().matches("[0-9a-f]{64}") || index.attribution().isBlank() || index.services().isEmpty()
                || (index.basis() != null && index.basis() != RouteBasis.OFFICIAL_SCHEDULE)
                || (index.basis() == RouteBasis.OFFICIAL_SCHEDULE && (index.capturedAt() == null || index.validUntil() == null
                || !index.capturedAt().isBefore(index.validUntil())))) {
            throw new IllegalArgumentException("missing source evidence");
        }
        var byStop = index.services().stream().collect(Collectors.groupingBy(s ->
                new RouteQuery.StopPair(index.feed(), s.origin(), s.destination(), index.serviceDate())));
        var unique = new HashMap<GeoPoint, String>();
        var ambiguous = new HashSet<GeoPoint>();
        index.stops().forEach((stopId, actual) -> {
            GeoPoint point = actual.snapped(4);
            if (unique.putIfAbsent(point, stopId) != null) ambiguous.add(point);
        });
        ambiguous.forEach(unique::remove);
        var expires = Instant.ofEpochSecond(index.services().stream().mapToLong(Service::end).max().orElseThrow());
        if (index.validUntil() != null && index.validUntil().isBefore(expires)) expires = index.validUntil();
        return new Edition(index, byStop, Map.copyOf(unique), expires);
    }

    @Override public String dataVersion() { return publication.version(); }
    @Override public boolean supportsArriveBy() { return true; }

    /** 승강장 식별자가 없는 일정 요청은 좌표가 유일하게 일치하는 당일 직통편만 쓴다. */
    public boolean matchesQuery(RouteQuery q) {
        return matches(q, clock.instant()).findAny().isPresent();
    }

    public Optional<WalkAccess> walkAccess(RouteQuery q) {
        return walkAccess(q, (edition, service) -> land(service.type()));
    }

    /** 거리 추정이 없는 편집에서 이용할 수 있는 공식 철도·버스 승하차 쌍. */
    public Optional<WalkAccess> officialRailOrBusAccess(RouteQuery q) {
        Instant now = clock.instant();
        Instant departure = q.departAt().toInstant();
        return walkAccess(q, (edition, service) -> {
            var mode = mode(service.type());
            Instant start = Instant.ofEpochSecond(service.start());
            return (settings.officialData() || edition.index().basis() == RouteBasis.OFFICIAL_SCHEDULE)
                    && (mode == LegMode.RAIL || mode == LegMode.BUS) && !q.constraints().excluded().contains(mode)
                    && service.end() > service.start() && start.isAfter(now) && !start.isBefore(departure);
        });
    }

    private Optional<WalkAccess> walkAccess(RouteQuery q, BiPredicate<Edition, Service> accepts) {
        if (q.mode() != TravelMode.TRANSIT || q.arriveBy() || q.stops() != null || q.constraints().accessible()
                || q.constraints().excluded().contains(LegMode.WALK)) return Optional.empty();
        var now = clock.instant();
        var nearby = activeEditions(now).filter(e -> onQueryDay(e, q) && e.index().walkStops() != null)
                .flatMap(e -> e.byStop().entrySet().stream()
                        .filter(row -> e.index().walkStops().contains(row.getKey().from())
                                && e.index().walkStops().contains(row.getKey().to()))
                        .map(row -> Map.entry(access(e, row.getKey()), row.getValue()))
                        .filter(row -> close(q.origin(), row.getKey().from()) && close(q.destination(), row.getKey().to()))
                        .filter(row -> row.getValue().stream().anyMatch(service -> accepts.test(e, service)))
                        .map(Map.Entry::getKey));
        var matches = nearby.limit(2).toList();
        return matches.size() == 1 ? Optional.of(matches.getFirst()) : Optional.empty();
    }

    public Optional<WalkAccess> boardingAccess(RouteQuery q, long originPlace, long destinationPlace, LegMode mode) {
        if ((mode != LegMode.AIR && mode != LegMode.FERRY) || originPlace == destinationPlace) return Optional.empty();
        var candidates = activeEditions(clock.instant()).filter(e -> onQueryDay(e, q) && e.index().boardingPlaces() != null)
                .flatMap(e -> e.byStop().entrySet().stream()
                        .filter(row -> row.getValue().stream().anyMatch(s -> mode(s.type()) == mode))
                        .filter(row -> java.util.Objects.equals(e.index().boardingPlaces().get(row.getKey().from()), originPlace)
                                && java.util.Objects.equals(e.index().boardingPlaces().get(row.getKey().to()), destinationPlace))
                        .map(row -> access(e, row.getKey())));
        return uniqueAccess(q, candidates);
    }

    private static boolean onQueryDay(Edition edition, RouteQuery query) {
        var index = edition.index();
        return index.serviceDate().equals(query.departAt().withZoneSameInstant(index.zone()).toLocalDate());
    }

    private static WalkAccess access(Edition edition, RouteQuery.StopPair pair) {
        var stops = edition.index().stops();
        return new WalkAccess(pair, stops.get(pair.from()), stops.get(pair.to()));
    }

    private static Optional<WalkAccess> uniqueAccess(RouteQuery q, Stream<WalkAccess> candidates) {
        var nearby = candidates.filter(p -> close(q.origin(), p.from()) && close(q.destination(), p.to())).limit(2).toList();
        return nearby.size() == 1 ? Optional.of(nearby.getFirst()) : Optional.empty();
    }

    private static boolean close(GeoPoint a, GeoPoint b) {
        return b != null && GeoUtils.haversine(a.lat(), a.lng(), b.lat(), b.lng()) <= 0.5;
    }

    private Stream<Edition> activeEditions(Instant now) {
        return publication.editions().stream().filter(e -> e.expires().isAfter(now))
                .filter(e -> e.index().capturedAt() == null || !e.index().capturedAt().isAfter(now));
    }

    private Stream<Match> matches(RouteQuery q, Instant now) {
        return activeEditions(now)
                .flatMap(e -> {
                    var pair = pairFor(q, e);
                    if (pair == null || !e.byStop().containsKey(pair)) return Stream.empty();
                    var from = e.index().stops().get(pair.from());
                    var to = e.index().stops().get(pair.to());
                    return from != null && to != null && from.snapped(4).equals(q.origin().snapped(4))
                            && to.snapped(4).equals(q.destination().snapped(4)) ? Stream.of(new Match(e, pair)) : Stream.empty();
                });
    }

    private RouteQuery.StopPair pairFor(RouteQuery q, Edition edition) {
        if (q.mode() != TravelMode.TRANSIT) return null;
        if (q.stops() != null) {
            return Integer.valueOf(0).equals(q.constraints().maxTransfers()) ? q.stops() : null;
        }
        var index = edition.index();
        if (!index.serviceDate().equals(q.departAt().withZoneSameInstant(index.zone()).toLocalDate())) return null;
        String from = edition.uniqueStops().get(q.origin().snapped(4));
        String to = edition.uniqueStops().get(q.destination().snapped(4));
        return from == null || to == null || from.equals(to) ? null
                : new RouteQuery.StopPair(index.feed(), from, to, index.serviceDate());
    }

    @Override
    protected RouteResult call(RouteQuery q) {
        Instant now = clock.instant();
        var order = q.arriveBy() ? Comparator.comparing((RouteItinerary i) -> i.departure().toInstant()).reversed()
                : Comparator.comparing((RouteItinerary i) -> i.arrival().toInstant());
        var requested = q.departAt().toInstant();
        return matches(q, now).flatMap(m -> m.edition().byStop().get(m.pair()).stream()
                .filter(s -> mode(s.type()) != null && s.end() > s.start() && Instant.ofEpochSecond(s.start()).isAfter(now))
                .filter(s -> q.stops() != null || land(s.type()))
                .filter(s -> q.arriveBy() ? !Instant.ofEpochSecond(s.end()).isAfter(requested)
                        : !Instant.ofEpochSecond(s.start()).isBefore(requested))
                .filter(s -> q.stops() != null || q.arriveBy() || withinDepartureWindow(requested, s))
                .map(s -> itinerary(m.edition(), s, now)))
                .filter(it -> q.constraints().accepts(it, q.arriveBy() ? it.departure().toInstant() : requested, now))
                .min(order).map(it -> RouteResult.found(id, List.of(it)))
                .orElseGet(() -> status(RouteStatus.NOT_COVERED, "no matching indexed service"));
    }

    private boolean withinDepartureWindow(Instant requested, Service service) {
        var window = settings.initialDepartureWindow();
        return window == null || window.isZero()
                || !Instant.ofEpochSecond(service.start()).isAfter(requested.plus(window));
    }

    private RouteItinerary itinerary(Edition edition, Service s, Instant now) {
        var index = edition.index();
        var start = Instant.ofEpochSecond(s.start()).atZone(index.zone()).toOffsetDateTime();
        var end = Instant.ofEpochSecond(s.end()).atZone(index.zone()).toOffsetDateTime();
        int duration = Math.toIntExact(s.end() - s.start());
        String prefix = index.feed() + ":";
        var boarding = new RouteLeg.Boarding(prefix + s.route(), prefix + s.trip(), null, null, s.type(), null,
                prefix + s.origin(), prefix + s.destination(), null, null, index.serviceDate().toString(), s.serviceNumber());
        var conditions = new BoardingConditions(s.service(), null, null, null, null, s.accessible(),
                null, null, null, null, null, null);
        var names = index.stopNames() == null ? Map.<String, String>of() : index.stopNames();
        var leg = new RouteLeg(mode(s.type()), names.get(s.origin()), names.get(s.destination()),
                index.stops().get(s.origin()), index.stops().get(s.destination()),
                start, end, duration, null, null, null, false, false, boarding, s.fare(), conditions);
        var until = start.toInstant().isBefore(now.plus(settings.cacheTtl())) ? start.toInstant() : now.plus(settings.cacheTtl());
        if (edition.expires().isBefore(until)) until = edition.expires();
        var validity = new RouteSource.ScheduleValidity(null, until, true, index.serviceDate());
        var basis = index.basis() == null ? RouteBasis.GTFS_SCHEDULE : index.basis();
        var source = new RouteSource(id, basis, settings.officialData() || basis == RouteBasis.OFFICIAL_SCHEDULE,
                index.attribution(), index.capturedAt() == null ? now : index.capturedAt(), until, validity);
        return new RouteItinerary(start, end, duration, 0, List.of(leg), List.of(), source);
    }

    private static LegMode mode(int type) {
        return switch (type) {
            case 0, 900 -> LegMode.TRAM;
            case 1, 400, 401, 402, 12 -> LegMode.SUBWAY;
            case 2, 100, 101, 102, 103, 106, 109 -> LegMode.RAIL;
            case 3, 11, 200, 700, 701, 702, 704, 715, 800 -> LegMode.BUS;
            case 4, 1000 -> LegMode.FERRY;
            case 1100 -> LegMode.AIR;
            case 5, 6, 7, 1300, 1400 -> LegMode.CABLE;
            default -> null;
        };
    }

    private static boolean land(int type) {
        var mode = mode(type);
        return mode == LegMode.RAIL || mode == LegMode.BUS || mode == LegMode.SUBWAY || mode == LegMode.TRAM;
    }
}
