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
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 기간·판·승강장 쌍을 고정한 직통 후보. 목록 밖의 편이나 다른 역으로의 환승은 판정하지 않는다. */
public final class DirectTimetableProvider extends AbstractRouteProvider {
    private record Service(String origin, String destination, String trip, String route, int type,
                           long start, long end, Boolean accessible, String serviceNumber,
                           BoardingConditions.Service service, Fare fare) {}
    private record Index(String feed, String sha256, String attribution, LocalDate serviceDate, ZoneId zone,
                         Map<String, GeoPoint> stops, List<Service> services, Map<String, String> stopNames,
                         RouteBasis basis, Instant capturedAt, Instant validUntil) {}
    private record Edition(Index index, Map<RouteQuery.StopPair, List<Service>> byStop,
                           Map<GeoPoint, String> uniqueStops, Instant expires) {}
    private record Match(Edition edition, RouteQuery.StopPair pair) {}

    private final String version;
    private final List<Edition> editions;

    public DirectTimetableProvider(String id, RoutingProperties.ProviderSettings settings, ObjectMapper mapper, Clock clock) {
        super(id, settings, null, mapper, clock);
        try {
            Path file = Path.of(URI.create(settings.baseUrl()));
            if (Files.size(file) > (8 << 20) || !settings.commercialUse() || settings.stopToStop()
                    || !settings.modes().equals(java.util.Set.of(TravelMode.TRANSIT))) {
                throw new IllegalArgumentException("invalid direct timetable configuration");
            }
            byte[] bytes = Files.readAllBytes(file);
            version = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (!file.getFileName().toString().equals(version + ".json")) throw new IllegalArgumentException("invalid index digest");
            var root = mapper.readTree(bytes);
            List<Index> index = root.isArray()
                    ? mapper.readerForListOf(Index.class).readValue(root.traverse(mapper))
                    : List.of(mapper.treeToValue(root, Index.class));
            if (index.isEmpty() || index.stream().map(i -> Map.entry(i.feed(), i.serviceDate())).distinct().count() != index.size()) {
                throw new IllegalArgumentException("empty or duplicate direct timetable editions");
            }
            editions = index.stream().map(DirectTimetableProvider::edition).toList();
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalArgumentException("invalid direct timetable", e);
        }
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

    @Override public String dataVersion() { return version; }
    @Override public boolean supportsArriveBy() { return true; }

    /** 승강장 식별자가 없는 일정 요청은 좌표가 유일하게 일치하는 당일 직통편만 쓴다. */
    public boolean matchesQuery(RouteQuery q) {
        return matches(q, clock.instant()).findAny().isPresent();
    }

    private Stream<Match> matches(RouteQuery q, Instant now) {
        return editions.stream().filter(e -> e.expires().isAfter(now))
                .filter(e -> e.index().capturedAt() == null || !e.index().capturedAt().isAfter(now))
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
                .filter(s -> q.stops() != null || switch (mode(s.type())) {
                    case RAIL, BUS, SUBWAY, TRAM -> true;
                    default -> false;
                })
                .filter(s -> q.arriveBy() ? !Instant.ofEpochSecond(s.end()).isAfter(requested)
                        : !Instant.ofEpochSecond(s.start()).isBefore(requested))
                .map(s -> itinerary(m.edition(), s, now)))
                .filter(it -> q.constraints().accepts(it, q.arriveBy() ? it.departure().toInstant() : requested, now))
                .min(order).map(it -> RouteResult.found(id, List.of(it)))
                .orElseGet(() -> status(RouteStatus.NOT_COVERED, "no matching indexed service"));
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
}
