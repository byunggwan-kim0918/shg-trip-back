package com.shg.trip.shgtrip.domain.routing.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.routing.BoardingConditions;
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

/** 기간·판·승강장 쌍을 고정한 직통 후보. 목록 밖의 편이나 다른 역으로의 환승은 판정하지 않는다. */
public final class DirectTimetableProvider extends AbstractRouteProvider {
    private record Service(String origin, String destination, String trip, String route, int type,
                           long start, long end, Boolean accessible) {}
    private record Index(String feed, String sha256, String attribution, LocalDate serviceDate, ZoneId zone,
                         Map<String, GeoPoint> stops, List<Service> services) {}

    private final String version;
    private final Index index;
    private final Map<RouteQuery.StopPair, List<Service>> byStop;
    private final Map<GeoPoint, String> uniqueStops;
    private final Instant expires;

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
            index = mapper.readValue(bytes, Index.class);
            if (!index.sha256().matches("[0-9a-f]{64}") || index.attribution().isBlank() || index.services().isEmpty()) {
                throw new IllegalArgumentException("missing source evidence");
            }
            byStop = index.services().stream().collect(Collectors.groupingBy(s ->
                    new RouteQuery.StopPair(index.feed(), s.origin(), s.destination(), index.serviceDate())));
            var unique = new HashMap<GeoPoint, String>();
            var ambiguous = new HashSet<GeoPoint>();
            index.stops().forEach((stopId, actual) -> {
                GeoPoint point = actual.snapped(4);
                if (unique.putIfAbsent(point, stopId) != null) ambiguous.add(point);
            });
            ambiguous.forEach(unique::remove);
            uniqueStops = Map.copyOf(unique);
            expires = Instant.ofEpochSecond(index.services().stream().mapToLong(Service::end).max().orElseThrow());
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalArgumentException("invalid direct timetable", e);
        }
    }

    @Override public String dataVersion() { return version; }
    @Override public boolean supportsArriveBy() { return true; }

    /** 승강장 식별자가 없는 일정 요청은 좌표가 유일하게 일치하는 당일 직통편만 쓴다. */
    public boolean matchesQuery(RouteQuery q) {
        var pair = pairFor(q);
        return pair != null && byStop.containsKey(pair);
    }

    private RouteQuery.StopPair pairFor(RouteQuery q) {
        if (q.mode() != TravelMode.TRANSIT) return null;
        if (q.stops() != null) {
            return Integer.valueOf(0).equals(q.constraints().maxTransfers()) ? q.stops() : null;
        }
        if (!index.serviceDate().equals(q.departAt().withZoneSameInstant(index.zone()).toLocalDate())) return null;
        String from = uniqueStops.get(q.origin().snapped(4));
        String to = uniqueStops.get(q.destination().snapped(4));
        return from == null || to == null || from.equals(to) ? null
                : new RouteQuery.StopPair(index.feed(), from, to, index.serviceDate());
    }

    @Override
    protected RouteResult call(RouteQuery q) {
        var pair = pairFor(q);
        Instant now = clock.instant();
        if (pair == null || !byStop.containsKey(pair) || !expires.isAfter(now)
                || !index.stops().get(pair.from()).snapped(4).equals(q.origin().snapped(4))
                || !index.stops().get(pair.to()).snapped(4).equals(q.destination().snapped(4))) {
            return status(RouteStatus.NOT_COVERED, "outside direct index");
        }
        var order = q.arriveBy() ? Comparator.comparingLong(Service::start).reversed() : Comparator.comparingLong(Service::end);
        var requested = q.departAt().toInstant();
        return byStop.get(pair).stream()
                .filter(s -> mode(s.type()) != null && s.end() > s.start() && Instant.ofEpochSecond(s.start()).isAfter(now))
                .filter(s -> q.stops() != null || switch (mode(s.type())) {
                    case RAIL, BUS, SUBWAY, TRAM -> true;
                    default -> false;
                })
                .filter(s -> q.arriveBy() ? !Instant.ofEpochSecond(s.end()).isAfter(requested)
                        : !Instant.ofEpochSecond(s.start()).isBefore(requested))
                .sorted(order).map(s -> itinerary(s, now))
                .filter(it -> q.constraints().accepts(it, q.arriveBy() ? it.departure().toInstant() : requested, now))
                .findFirst().map(it -> RouteResult.found(id, List.of(it)))
                .orElseGet(() -> status(RouteStatus.NOT_COVERED, "no matching indexed service"));
    }

    private RouteItinerary itinerary(Service s, Instant now) {
        var start = Instant.ofEpochSecond(s.start()).atZone(index.zone()).toOffsetDateTime();
        var end = Instant.ofEpochSecond(s.end()).atZone(index.zone()).toOffsetDateTime();
        int duration = Math.toIntExact(s.end() - s.start());
        String prefix = index.feed() + ":";
        var boarding = new RouteLeg.Boarding(prefix + s.route(), prefix + s.trip(), null, null, s.type(), null,
                prefix + s.origin(), prefix + s.destination(), null, null, index.serviceDate().toString(), null);
        var conditions = new BoardingConditions(null, null, null, null, null, s.accessible(), null, null, null, null, null, null);
        var leg = new RouteLeg(mode(s.type()), null, null, index.stops().get(s.origin()), index.stops().get(s.destination()),
                start, end, duration, null, null, null, false, false, boarding, null, conditions);
        var until = start.toInstant().isBefore(now.plus(settings.cacheTtl())) ? start.toInstant() : now.plus(settings.cacheTtl());
        var validity = new RouteSource.ScheduleValidity(null, until, true, index.serviceDate());
        var source = new RouteSource(id, RouteBasis.GTFS_SCHEDULE, settings.officialData(), index.attribution(), now, until, validity);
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
