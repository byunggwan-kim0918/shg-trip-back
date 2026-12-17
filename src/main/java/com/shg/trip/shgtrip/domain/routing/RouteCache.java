package com.shg.trip.shgtrip.domain.routing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 공급자별 경로 결과 캐시. 출발 시각은 공급자 설정의 간격으로 묶고, 실제로 물어본 시각을 함께 둔다.
 * 묶인 결과를 다른 출발 시각에 그대로 쓰지 않도록 꺼낼 때 {@link #fitTo}로 맞춘다.
 */
@Slf4j
@Component
public class RouteCache {

    private static final String PREFIX = "route:v4:";
    /**
     * 요청 시각 칸에 없으면 앞 칸 몇 개도 본다. 일정을 다시 맞추면 출발이 수십 분 늦어지는데, 앞서 물은 시각의 가장 빨리 닿는
     * 편이 요청 시각 뒤에 떠나면 그 시각에 다시 물어도 같은 편이라 그대로 쓸 수 있다({@link #fitTo}).
     */
    static final int LOOKBACK_BUCKETS = 3;
    /** 끝점을 정류장으로 옮긴 거리를 걷는 속도(OTP 기본 보행 속도, m/s). */
    private static final double GAP_WALK_METERS_PER_SECOND = 1.33;

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    /** 저장 단위. queriedAt은 공급자에 실제로 넘긴 출발 시각이다. */
    record Entry(OffsetDateTime queriedAt, RouteResult result) {}

    public RouteCache(StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.redis = redis;
        // 기본 설정은 읽을 때 시각을 UTC로 바꿔 현지 시각 표시가 어긋난다.
        this.mapper = objectMapper.copy().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE);
    }

    public Optional<RouteResult> get(RouteProvider provider, RouteQuery q) {
        return get(provider, q, provider.dataVersion());
    }

    /** @param version 지금 공급자가 답하는 데이터의 판. 다른 판에서 낸 결과는 꺼내지 않는다 */
    public Optional<RouteResult> get(RouteProvider provider, RouteQuery q, String version) {
        if (provider.bypassRouteCache()) return Optional.empty();
        try {
            List<String> keys = new java.util.ArrayList<>();
            int lookback = q.arriveBy() || q.stops() != null || q.mode() != TravelMode.TRANSIT ? 0 : LOOKBACK_BUCKETS;
            for (int back = 0; back <= lookback; back++) keys.add(key(provider, q, version, back));
            if (indexedByDeparture(provider, q, version)) return byDeparture(q, keys);
            return matching(redis.opsForValue().multiGet(keys), q);
        } catch (RuntimeException | JsonProcessingException e) {
            log.warn("route cache read failed provider={} cause={}", provider.id(), e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /** 칸에는 시각만 둔다. 같은 시각의 정상·미운행 응답은 한 키를 교체하므로 옛 결과가 되살아나지 않는다. */
    private Optional<RouteResult> byDeparture(RouteQuery q, List<String> buckets) throws JsonProcessingException {
        var keys = new java.util.ArrayList<>(buckets);
        keys.addFirst(at(buckets.getFirst(), q.departAt().toInstant()));
        var values = redis.opsForValue();
        List<String> index = values.multiGet(keys);
        if (index == null || index.isEmpty()) return Optional.empty();
        if (index.getFirst() != null) return matching(List.of(index.getFirst()), q);
        var candidates = new java.util.ArrayList<String>();
        for (int i = 1; i < index.size(); i++) {
            String timestamp = index.get(i);
            if (timestamp == null) continue;
            Instant previous = Instant.parse(timestamp);
            if (previous.isBefore(q.departAt().toInstant())) candidates.add(at(keys.get(i), previous));
        }
        return candidates.isEmpty() ? Optional.empty() : matching(values.multiGet(candidates), q);
    }

    private static String at(String key, Instant time) {
        return key + ":at:" + time;
    }

    private Optional<RouteResult> matching(List<String> entries, RouteQuery q) throws JsonProcessingException {
        if (entries == null) return Optional.empty();
        Instant now = Instant.now();
        for (String json : entries) {
            if (json == null) continue;
            Entry e = mapper.readValue(json, Entry.class);
            if (!cacheable(e.result(), now)) continue;
            Optional<RouteResult> fitted = fitTo(e.result(), e.queriedAt(), q);
            if (fitted.isPresent()) return fitted;
        }
        return Optional.empty();
    }

    public void put(RouteProvider provider, RouteQuery q, RouteResult result) {
        put(provider, q, result, provider.dataVersion());
    }

    /** @param version 조회를 시작할 때의 데이터 판. 조회 중 그래프가 바뀌어도 옛 결과를 새 판 키로 두지 않는다 */
    public void put(RouteProvider provider, RouteQuery q, RouteResult result, String version) {
        if (provider.bypassRouteCache()) return;
        Duration ttl = switch (result.status()) {
            case FOUND -> provider.settings().cacheTtl();
            case NO_CONNECTION, NOT_COVERED -> provider.settings().noConnectionTtl();
            case UNAVAILABLE -> null;
        };
        if (ttl == null || ttl.isZero() || ttl.isNegative()) return;
        if (!cacheable(result, Instant.now())) return;
        try {
            Entry e = new Entry(q.departAt().toOffsetDateTime(), result.withAttempts(List.of()));
            String key = key(provider, q, version);
            String json = mapper.writeValueAsString(e);
            var values = redis.opsForValue();
            if (indexedByDeparture(provider, q, version)) {
                Instant departure = q.departAt().toInstant();
                values.set(at(key, departure), json, ttl);
                if (result.status() == RouteStatus.FOUND) values.setIfAbsent(key, departure.toString(), ttl);
            } else {
                values.set(key, json, ttl);
            }
        } catch (RuntimeException | JsonProcessingException e) {
            log.warn("route cache write failed provider={} cause={}", provider.id(), e.getClass().getSimpleName());
        }
    }

    private static boolean indexedByDeparture(RouteProvider provider, RouteQuery q, String version) {
        return version != null && !version.isBlank() && "otp".equals(provider.settings().type())
                && q.mode() == TravelMode.TRANSIT && !q.arriveBy() && q.stops() == null
                && q.constraints().equals(JourneyConstraints.DEFAULT) && provider.settings().cacheBucket().isPositive();
    }

    private static boolean cacheable(RouteResult result, Instant now) {
        // 그래프 판은 실시간 갱신을 구분하지 못한다. 실시간 경로는 공급자에 다시 묻는다.
        return result.itineraries().stream().allMatch(it -> it.source() != null
                && it.source().basis() != RouteBasis.REALTIME
                && it.source().expiresAt() != null && it.source().expiresAt().isAfter(now)
                && it.legs().stream().noneMatch(l -> l.realtime()
                        || l.conditions() != null && l.conditions().live()));
    }

    static String key(RouteProvider provider, RouteQuery q) {
        return key(provider, q, provider.dataVersion());
    }

    static String key(RouteProvider provider, RouteQuery q, String version) {
        return key(provider, q, version, 0);
    }

    /** @param back 요청 시각 칸에서 몇 칸 앞인지 */
    private static String key(RouteProvider provider, RouteQuery q, String version, int back) {
        long bucketSeconds = Math.max(60, provider.settings().cacheBucket().toSeconds());
        long bucket = q.departAt().toEpochSecond() / bucketSeconds - back;
        var limits = q.constraints();
        var parts = new java.util.ArrayList<>(List.of(q.origin().toString(), q.destination().toString(),
                Long.toString(bucket), q.departAt().getZone().getId(), Boolean.toString(q.arriveBy())));
        if (q.arriveBy() || q.stops() != null || !limits.equals(JourneyConstraints.DEFAULT)) {
            parts.add(q.departAt().toInstant().toString());
            parts.add(limits.excluded().stream().sorted().toList().toString());
            parts.add(limits.excludedServices().stream().sorted().toList().toString());
            parts.add(String.valueOf(limits.maxWalkMeters()));
            parts.add(String.valueOf(limits.maxTransfers()));
            parts.add(Boolean.toString(limits.accessible()));
            parts.add(Boolean.toString(limits.baggage()));
            parts.add(Boolean.toString(limits.vehicle()));
            parts.add(Boolean.toString(limits.requireBooking()));
            parts.add(Boolean.toString(limits.requireDispatch()));
        }
        String type = provider.settings().type();
        if ("valhalla-cli".equals(type) || "otp".equals(type)) parts.add("polyline6");
        if ("otp".equals(type)) parts.add("static-timetable-v2");
        var pair = q.stops();
        if (pair != null) parts.addAll(List.of(pair.feed(), pair.from(), pair.to(), pair.serviceDate().toString()));
        try {
            var sha = MessageDigest.getInstance("SHA-256");
            for (String part : parts) sha.update((part.length() + ":" + part).getBytes(StandardCharsets.UTF_8));
            return PREFIX + provider.id() + (version == null ? "" : "@" + version) + ":" + q.mode() + ":"
                    + HexFormat.of().formatHex(sha.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 도로 경로는 소요 시간이 출발 시각과 무관하다고 보고 요청 시각으로 옮긴다. 대중교통은 시간표라 옮기지 않고, 다른 시각에
     * 물은 결과는 {@link #provenFor}일 때만 쓴다.
     */
    static Optional<RouteResult> fitTo(RouteResult cached, OffsetDateTime queriedAt, RouteQuery q) {
        if (q.arriveBy()) {
            return q.departAt().toInstant().equals(queriedAt.toInstant()) ? Optional.of(cached) : Optional.empty();
        }
        if (q.mode() != TravelMode.TRANSIT) {
            if (cached.status() != RouteStatus.FOUND) return Optional.of(cached);
            if (cached.itineraries().stream().anyMatch(RouteItinerary::usesTransit)
                    && !queriedAt.isEqual(q.departAt().toOffsetDateTime())) return Optional.empty();
            return Optional.of(new RouteResult(RouteStatus.FOUND,
                    cached.itineraries().stream().map(it -> it.usesTransit() ? it : shift(it, q)).toList(),
                    cached.providerId(), cached.reason(), List.of()));
        }
        boolean sameTime = q.departAt().toInstant().equals(queriedAt.toInstant());
        if (sameTime) return Optional.of(cached);
        if (q.departAt().toInstant().isBefore(queriedAt.toInstant())) return Optional.empty();
        // 연결 없음·데이터 밖(운행 기간 밖 날짜를 빌린 시각의 답 포함)은 물은 시각에 따라 달라 그 시각에만 쓴다.
        if (cached.status() != RouteStatus.FOUND || !provenFor(cached, queriedAt, q)) return Optional.empty();
        List<RouteItinerary> fitted = cached.itineraries().stream()
                .filter(it -> onRequestedTimetable(it, q) && catchable(it, q)).toList();
        return Optional.of(new RouteResult(RouteStatus.FOUND, fitted, cached.providerId(), cached.reason(), List.of()));
    }

    /**
     * 앞선 시각 t0에 가장 빨리 닿는 편이 요청 시각 t 뒤에 떠나면 그 편은 t에도 탈 수 있고, 가장 빨리 닿는 탐색이라면 t의 답도
     * 같다. OTP는 비용 필터로 거른 몇 개만 주므로 최선이라는 보장은 OTP가 t0에 준 답과 같은 수준이다. 그 편이 t보다 먼저
     * 떠났으면 t의 답을 알 수 없다. 날짜가 바뀌면 운행 달력이 달라 쓰지 않는다.
     */
    static boolean provenFor(RouteResult cached, OffsetDateTime queriedAt, RouteQuery q) {
        java.time.ZoneId zone = q.departAt().getZone();
        if (!queriedAt.atZoneSameInstant(zone).toLocalDate().equals(q.departAt().toLocalDate())) return false;
        RouteItinerary best = cached.earliestArrival().orElse(null);
        return best != null && onRequestedTimetable(best, q) && catchable(best, q);
    }

    private static boolean onRequestedTimetable(RouteItinerary itinerary, RouteQuery query) {
        if (itinerary.source() == null) return false;
        RouteBasis basis = itinerary.source().basis();
        RouteSource.ScheduleValidity validity = itinerary.source().validity();
        return (basis == RouteBasis.GTFS_SCHEDULE || basis == RouteBasis.OFFICIAL_SCHEDULE)
                && (validity == null || (validity.requestedDateCovered()
                        && query.departAt().toLocalDate().equals(validity.timetableDate())))
                && itinerary.usesTransit()
                && itinerary.legs().stream().noneMatch(leg -> leg.realtime() || leg.unverifiedSchedule());
    }

    /**
     * 요청 시각에 떠나 그 편의 출발에 닿는지. 끝점을 정류장으로 옮긴 경로는 출발이 정류장 시각이라, 옮긴 거리를 걷는 시간을
     * 더해도 늦지 않아야 탈 수 있다. 간격은 출발·도착 끝점 합이라 출발 쪽만큼보다 길게 잡는다.
     */
    private static boolean catchable(RouteItinerary it, RouteQuery q) {
        long walkSeconds = Math.round(it.endpointGapMeters() / GAP_WALK_METERS_PER_SECOND);
        return !it.departure().toInstant().isBefore(q.departAt().toInstant().plusSeconds(walkSeconds));
    }

    private static RouteItinerary shift(RouteItinerary it, RouteQuery q) {
        Duration d = Duration.between(it.departure().toInstant(), q.departAt().toInstant());
        if (d.isZero()) return it;
        List<RouteLeg> legs = it.legs().stream().map(l -> l.shifted(
                l.departure().plus(d).atZoneSameInstant(q.departAt().getZone()).toOffsetDateTime(),
                l.arrival().plus(d).atZoneSameInstant(q.departAt().getZone()).toOffsetDateTime())).toList();
        return new RouteItinerary(q.departAt().toOffsetDateTime(),
                it.arrival().plus(d).atZoneSameInstant(q.departAt().getZone()).toOffsetDateTime(), it.durationSeconds(), it.transfers(),
                legs, it.fares(), it.source(), it.endpointGapMeters());
    }
}
