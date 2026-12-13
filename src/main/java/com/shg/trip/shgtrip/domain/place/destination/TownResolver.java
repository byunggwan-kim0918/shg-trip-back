package com.shg.trip.shgtrip.domain.place.destination;

import com.shg.trip.shgtrip.domain.place.catalog.PlaceCatalog;
import com.shg.trip.shgtrip.domain.place.name.PlaceNames;
import com.shg.trip.shgtrip.domain.place.service.PlaceService;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 여행지 목록 밖 시·군·마을을 여행지로 잇는다. 장소는 목록 도시·광역 지역 값으로 적재돼 있어 마을 이름으로는 찾지 못하므로,
 * 주소에 그 행정 이름이 든 장소들이 모인 곳을 중심으로 삼고 그 둘레 장소의 지역 값을 검색 지역으로 쓴다.
 * 여행지 사전(GeoNames)은 이름 해석과 같은 이름 마을 가리기에 쓴다. 사전 좌표만 믿으면 같은 이름의 다른 마을로 간다.
 */
@Slf4j
@Component
public class TownResolver {

    public static final String KIND = "town";

    /** 여행자가 말하는 이름 뒤에 붙는 주소의 행정 단위. 나라마다 주소 표기가 달라 나라별로 둔다. */
    private static final Map<String, List<String>> MUNICIPALITY_SUFFIXES = Map.of(
            "KR", List.of("시", "군", "광역시", "특별자치시"),
            "JP", List.of("市", "町", "村"));
    /** 주소에 쓰는 글자. 다른 나라 글자로 된 별칭(일본 마을의 한국어 이름)은 주소에 나오지 않는다. */
    private static final Map<String, Pattern> ADDRESS_SCRIPT = Map.of(
            "KR", Pattern.compile("^[가-힣]+$"),
            "JP", Pattern.compile("^[\\u3040-\\u30ff\\u4e00-\\u9fff々]+$"));
    /** 행정 이름 바로 앞에 올 수 있는 글자. 앞 글자를 보지 않으면 "남양주시"가 "양주시"로 잡힌다. */
    private static final Map<String, String> NAME_BOUNDARY = Map.of("KR", " ", "JP", " 都道府県郡");

    /** 한 행정 구역으로 볼 최소 장소 수. 이보다 적으면 우연히 같은 낱말이 든 주소다. */
    static final int MIN_TOWN_PLACES = 20;
    /** 사전 좌표와 주소 중심이 이보다 멀면 같은 이름의 다른 마을이다. */
    static final double SAME_TOWN_KM = 30;
    /** 반경 하한·상한(km). 읍 하나부터 군 하나(평균 약 500km²)까지다. */
    static final double MIN_RADIUS_KM = 5;
    static final double MAX_RADIUS_KM = 25;
    /** 상한 반경 안에 모여야 하는 몫. 같은 행정 이름이 나라 곳곳에 있으면 한 마을이 아니다. */
    static final double CORE_SHARE = 0.8;
    /** 반경은 이 분위 거리다. 가장 먼 주소는 산간·섬 끝이라 반경을 키운다. */
    private static final double RADIUS_QUANTILE = 0.9;
    private static final int ADDRESS_SAMPLE = 3000;
    private static final int DICTIONARY_MATCHES = 8;
    private static final double KM_PER_DEGREE = 111.0;
    /** 같은 이름 마을의 인구가 이만큼 차이 나면 여행자가 말한 곳은 큰 쪽이다(고치시와 河津町). */
    static final int DOMINANT_POPULATION_RATIO = 10;
    /** 생성 요청 안에서 도는 조회라 느린 조회는 끊고 목록 밖 여행지를 모르는 것으로 둔다. */
    private static final int QUERY_TIMEOUT_SECONDS = 3;

    /** 한 생성이 같은 이름을 도시·들를 곳·숙박에서 여러 번 묻는다. 보강 배치가 장소를 채우면 이 시간 뒤부터 반영된다. */
    private static final long CACHE_MILLIS = 10 * 60 * 1000L;
    private static final int CACHE_MAX = 1000;

    private final DestinationCatalog catalog;
    private final NamedParameterJdbcTemplate jdbc;
    private final PlaceCatalog placeCatalog;
    private final Map<String, Cached> cache = new java.util.concurrent.ConcurrentHashMap<>();

    private record Cached(Optional<Destination> town, long at) {}

    public TownResolver(DestinationCatalog catalog, DataSource dataSource, PlaceCatalog placeCatalog) {
        JdbcTemplate template = new JdbcTemplate(dataSource);
        template.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        this.catalog = catalog;
        this.jdbc = new NamedParameterJdbcTemplate(template);
        this.placeCatalog = placeCatalog;
    }

    /**
     * 목록 밖 지역 이름을 여행지로. 이름(영어·한국어·현지어)이 사전이나 주소 행정 이름에 있고, 그 주소의 장소가 한곳에 모였을 때만
     * 찾는다. 사전으로 찾으면 이름은 사전 이름이라 다른 표기로 말해도 같은 여행지가 된다. 같은 이름 마을이 둘이면 찾지 않는다.
     * 사전에 없는 이름은 찾지 않는다. 들를 곳 이름(롯데월드)마다 나라 전체 주소를 읽지 않게 한다.
     *
     * @param country ISO 국가 코드. 주소 표기를 모르는 나라는 찾지 않는다
     */
    public Optional<Destination> resolve(String text, String country) {
        return resolve(text, country, false);
    }

    /**
     * {@link #resolve}에 더해 사전에 없는 현지어 이름(통영)도 주소 행정 이름으로 찾는다. 입력 보강이 여행 도시로 고른 지역 이름에만
     * 쓴다. 나라 전체 주소를 읽어 느리다.
     */
    public Optional<Destination> resolveRegion(String text, String country) {
        return resolve(text, country, true);
    }

    private Optional<Destination> resolve(String text, String country, boolean nameOnly) {
        if (text == null || text.isBlank() || country == null || country.isBlank()) return Optional.empty();
        String cc = country.trim().toUpperCase(Locale.ROOT);
        String key = cc + "|" + nameOnly + "|" + text.strip();
        long now = System.currentTimeMillis();
        Cached hit = cache.get(key);
        if (hit != null && now - hit.at() < CACHE_MILLIS) return hit.town();
        Optional<Destination> town;
        try {
            town = find(text.strip(), cc, nameOnly);
        } catch (DataAccessException e) {
            log.warn("목록 밖 여행지 조회 실패({}): {}", text, e.getMessage());
            return Optional.empty();
        }
        if (cache.size() >= CACHE_MAX) cache.clear();
        cache.put(key, new Cached(town, now));
        return town;
    }

    private Optional<Destination> find(String text, String cc, boolean nameOnly) {
        List<String> suffixes = MUNICIPALITY_SUFFIXES.get(cc);
        if (suffixes == null) return Optional.empty();
        List<DestinationCatalog.Entry> entries = catalog.matches(text, cc, DICTIONARY_MATCHES).stream()
                .filter(e -> e.status() != DestinationCatalog.Status.ACTIVE && KIND.equals(e.kind())).toList();
        List<Destination> confirmed = new ArrayList<>();
        List<Integer> populations = new ArrayList<>();
        for (DestinationCatalog.Entry e : entries) {
            if (e.lat() == 0 && e.lng() == 0) continue;
            Set<String> own = tokens(e.aliasKeys(), e.nameKo(), cc, suffixes);
            if (own.isEmpty()) continue;
            List<double[]> near = addressPoints(cc, own, new double[]{e.lat(), e.lng(), SAME_TOWN_KM}).stream()
                    .map(Point::at).toList();
            Optional<double[]> at = cluster(near);
            if (at.isEmpty() || confirmed.stream().anyMatch(c -> GeoUtils.haversine(c.lat(), c.lng(), at.get()[0],
                    at.get()[1]) <= SAME_TOWN_KM)) continue;
            confirmed.add(town(cc, e.name(), e.shownName(), at.get()));
            populations.add(e.population());
        }
        // 사전 항목은 인구 순이라 첫 항목이 가장 크다.
        if (confirmed.size() > 1 && populations.get(0) >= (long) DOMINANT_POPULATION_RATIO * Math.max(1, populations.get(1))) {
            return Optional.of(confirmed.get(0));
        }
        if (confirmed.size() > 1) {
            log.info("같은 이름 여행지가 여럿이라 고르지 않음: {} → {}", text, confirmed.stream().map(Destination::nameKo).toList());
            return Optional.empty();
        }
        if (confirmed.size() == 1) return Optional.of(confirmed.get(0));
        if (entries.isEmpty() && !nameOnly) return Optional.empty();
        // 사전 좌표가 틀린 마을(같은 이름 다른 마을 좌표)이나 사전에 없는 이름은 나라 전체 주소로 찾는다.
        Map<String, String> shownByToken = new LinkedHashMap<>();
        for (DestinationCatalog.Entry e : entries) {
            tokens(e.aliasKeys(), e.nameKo(), cc, suffixes).forEach(t -> shownByToken.putIfAbsent(t, e.shownName()));
        }
        tokens(List.of(), text, cc, suffixes).forEach(t -> shownByToken.putIfAbsent(t, text));
        if (shownByToken.isEmpty()) return Optional.empty();
        return largestCluster(addressPoints(cc, shownByToken.keySet(), null))
                .map(found -> town(cc, text, shownByToken.get(found.token()), found.at()));
    }

    /** 여행지 둘레 장소의 지역 값(DB·카탈로그). 반경보다 조금 넓은 상자로 본다. 조회가 실패하면 비어 있다. */
    public List<String> regionsAround(Destination d) {
        double[] box = box(d.lat(), d.lng(), d.radiusKm());
        Set<String> out = new LinkedHashSet<>();
        try {
            out.addAll(jdbc.queryForList("""
                    SELECT DISTINCT region FROM places
                    WHERE active AND merged_into_id IS NULL AND region IS NOT NULL AND country = :country
                      AND latitude BETWEEN :minLat AND :maxLat AND longitude BETWEEN :minLng AND :maxLng
                    """, boxParams(box).addValue("country", d.country()), String.class));
        } catch (DataAccessException e) {
            log.warn("목록 밖 여행지 둘레 지역 조회 실패({}): {}", d.name(), e.getMessage());
        }
        out.addAll(placeCatalog.regionsInBox(d.country(), d.lat(), d.lng(), box[1] - d.lat(), box[3] - d.lng()));
        return List.copyOf(out);
    }

    /**
     * 반경 안 역할별 장소 수. 생성 전 장소가 충분한지 본다({@code PlaceRepository.countRolesByRegions}와 같은 조건).
     * 조회가 실패하면 비어 있어 장소가 모자란 여행지로 안내한다.
     */
    public Map<String, Long> rolesWithin(Destination d) {
        Map<String, Long> out = new LinkedHashMap<>();
        try {
            jdbc.query("""
                    SELECT place_role, count(*) FROM places
                    WHERE active AND merged_into_id IS NULL AND place_role IS NOT NULL AND country = :country
                      AND latitude BETWEEN :minLat AND :maxLat AND longitude BETWEEN :minLng AND :maxLng
                      AND 6371 * acos(least(1, cos(radians(:lat)) * cos(radians(latitude))
                            * cos(radians(longitude) - radians(:lng)) + sin(radians(:lat)) * sin(radians(latitude)))) <= :km
                    GROUP BY place_role
                    """, boxParams(box(d.lat(), d.lng(), d.radiusKm())).addValue("lat", d.lat()).addValue("lng", d.lng())
                    .addValue("km", d.radiusKm()).addValue("country", d.country()), rs -> {
                out.put(rs.getString(1), rs.getLong(2));
            });
        } catch (DataAccessException e) {
            log.warn("목록 밖 여행지 장소 수 조회 실패({}): {}", d.name(), e.getMessage());
            return Map.of();
        }
        return out;
    }

    public static boolean isTown(Destination d) {
        return d != null && KIND.equals(d.kind());
    }

    /** 목록 밖 여행지의 좌표에 더해 같은 행정 구역의 주소인지 확인한다. */
    public static boolean matchesTownAddress(Destination town, String address) {
        List<String> suffixes = MUNICIPALITY_SUFFIXES.getOrDefault(town.country(), List.of());
        List<String> names = new ArrayList<>(town.aliases());
        names.add(town.name());
        var local = tokens(names.stream().map(PlaceNames::exactKey).toList(), town.nameKo(), town.country(), suffixes);
        return tokenIn(address, local, NAME_BOUNDARY.getOrDefault(town.country(), " ")) != null;
    }

    /** 광역 지역과 마을 반경의 합집합으로 센다. 겹치는 조건이 여럿이어도 대표 장소 한 행은 한 번만 센다. */
    public Map<String, Long> rolesInTrip(String country, List<String> regions, List<Destination> towns) {
        var params = new MapSqlParameterSource("country", country);
        List<String> filters = new ArrayList<>();
        if (!regions.isEmpty()) {
            filters.add("region IN (:regions)");
            params.addValue("regions", regions);
        }
        for (Destination town : towns) {
            if (!country.equalsIgnoreCase(town.country())) continue;
            double[] bounds = box(town.lat(), town.lng(), town.radiusKm());
            int index = filters.size();
            boxParams(bounds).getValues().forEach((name, value) -> params.addValue(name + index, value));
            params.addValue("lat" + index, town.lat()).addValue("lng" + index, town.lng())
                    .addValue("km" + index, town.radiusKm());
            filters.add("""
                    (latitude BETWEEN :minLat%1$d AND :maxLat%1$d AND longitude BETWEEN :minLng%1$d AND :maxLng%1$d
                    AND 6371 * acos(greatest(-1, least(1, cos(radians(:lat%1$d)) * cos(radians(latitude))
                       * cos(radians(longitude) - radians(:lng%1$d)) + sin(radians(:lat%1$d)) * sin(radians(latitude))))) <= :km%1$d)
                    """.formatted(index));
        }
        if (filters.isEmpty()) return Map.of();
        Map<String, Long> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT place_role, count(*) FROM places
                WHERE active AND merged_into_id IS NULL AND country = :country
                  AND place_role IS NOT NULL AND latitude IS NOT NULL AND longitude IS NOT NULL
                  AND (%s) GROUP BY place_role
                """.formatted(String.join(" OR ", filters)), params, rs -> {
            out.put(rs.getString(1), rs.getLong(2));
        });
        return out;
    }

    /** [최소 위도, 최대 위도, 최소 경도, 최대 경도]. */
    private static double[] box(double lat, double lng, double km) {
        double dLat = km / KM_PER_DEGREE;
        double dLng = km / (KM_PER_DEGREE * Math.max(0.1, Math.cos(Math.toRadians(lat))));
        return new double[]{lat - dLat, lat + dLat, lng - dLng, lng + dLng};
    }

    /** 좌표 열이 numeric이라 경계도 numeric으로 넘겨야 좌표 인덱스를 탄다. double로 넘기면 열 쪽을 바꿔 전체를 읽는다. */
    private static MapSqlParameterSource boxParams(double[] box) {
        return new MapSqlParameterSource("minLat", BigDecimal.valueOf(box[0])).addValue("maxLat", BigDecimal.valueOf(box[1]))
                .addValue("minLng", BigDecimal.valueOf(box[2])).addValue("maxLng", BigDecimal.valueOf(box[3]));
    }

    private static Destination town(String country, String name, String nameKo, double[] at) {
        return new Destination(country, name.strip(), nameKo, at[0], at[1], at[2], KIND, null, List.of(), List.of());
    }

    /**
     * 주소에 찾을 행정 이름. 이미 단위가 붙은 별칭(가평군·倉敷市)은 그대로, 단위 없는 현지어 이름(속초)은 단위마다 붙인다.
     * 그 나라 주소 글자가 아닌 이름(로마자·다른 나라 글자)은 주소에 나오지 않아 쓰지 않는다.
     */
    static Set<String> tokens(List<String> aliasKeys, String localName, String country, List<String> suffixes) {
        Pattern script = ADDRESS_SCRIPT.get(country);
        Set<String> out = new LinkedHashSet<>();
        List<String> names = new ArrayList<>(aliasKeys);
        if (localName != null) names.add(PlaceNames.exactKey(localName));
        for (String name : names) {
            if (name == null || name.length() < 2 || script == null || !script.matcher(name).matches()) continue;
            if (suffixes.stream().anyMatch(name::endsWith)) out.add(name);
            else suffixes.forEach(s -> out.add(name + s));
        }
        return out;
    }

    record Point(String token, double[] at) {}

    record Found(String token, double[] at) {}

    /**
     * 주소에 행정 이름이 든 장소의 좌표. around([위도, 경도, km])를 주면 그 둘레 상자 안만 본다(좌표 인덱스).
     * 운영 DB에 모자라면 전국 카탈로그에서 더 본다. 운영 DB에는 목록 여행지 장소가 대부분이다.
     */
    private List<Point> addressPoints(String country, Set<String> tokens, double[] around) {
        String boundary = NAME_BOUNDARY.getOrDefault(country, " ");
        List<String> patterns = tokens.stream().map(t -> "%" + PlaceService.escapeLike(t) + "%").toList();
        MapSqlParameterSource params = new MapSqlParameterSource("country", country)
                .addValue("patterns", patterns.toArray(String[]::new)).addValue("limit", ADDRESS_SAMPLE);
        double[] box = around == null ? null : box(around[0], around[1], around[2]);
        String inBox = "";
        if (box != null) {
            params.addValues(boxParams(box).getValues());
            inBox = " AND latitude BETWEEN :minLat AND :maxLat AND longitude BETWEEN :minLng AND :maxLng";
        }
        List<Point> out = new ArrayList<>();
        jdbc.query("SELECT address, latitude, longitude FROM places WHERE active AND merged_into_id IS NULL"
                + " AND country = :country AND latitude IS NOT NULL AND address LIKE ANY (CAST(:patterns AS text[]))"
                + inBox + " LIMIT :limit", params, rs -> {
            String token = tokenIn(rs.getString(1), tokens, boundary);
            if (token != null) out.add(new Point(token, new double[]{rs.getDouble(2), rs.getDouble(3)}));
        });
        if (out.size() < MIN_TOWN_PLACES) {
            for (Object[] row : placeCatalog.addressesContaining(country, tokens, box, ADDRESS_SAMPLE)) {
                String token = tokenIn((String) row[0], tokens, boundary);
                if (token != null) out.add(new Point(token, new double[]{(Double) row[1], (Double) row[2]}));
            }
        }
        return out;
    }

    /** 주소에서 앞 글자가 경계(공백·광역 단위)인 첫 행정 이름. 긴 이름을 먼저 봐 "남해군"보다 짧은 겹침을 고르지 않는다. */
    static String tokenIn(String address, Set<String> tokens, String boundary) {
        if (address == null) return null;
        String spaced = address.strip();
        for (String token : tokens.stream().sorted(Comparator.comparingInt(String::length).reversed()).toList()) {
            int at = spaced.indexOf(token);
            while (at >= 0) {
                if (at == 0 || boundary.indexOf(spaced.charAt(at - 1)) >= 0) return token;
                at = spaced.indexOf(token, at + 1);
            }
        }
        return null;
    }

    /**
     * 점들이 한 마을에 모였으면 [위도, 경도, 반경 km]. 중심은 중앙값이라 멀리 떨어진 같은 이름 주소에 끌리지 않는다.
     * 멀리 떨어진 점도 한 마을만큼 있으면 같은 이름 마을이 둘이라 고르지 않는다.
     */
    static Optional<double[]> cluster(List<double[]> points) {
        if (points.size() < MIN_TOWN_PLACES) return Optional.empty();
        double lat = median(points.stream().mapToDouble(p -> p[0]).toArray());
        double lng = median(points.stream().mapToDouble(p -> p[1]).toArray());
        double[] km = points.stream().mapToDouble(p -> GeoUtils.haversine(lat, lng, p[0], p[1])).sorted().toArray();
        long core = Arrays.stream(km).filter(k -> k <= MAX_RADIUS_KM).count();
        long far = Arrays.stream(km).filter(k -> k > 2 * MAX_RADIUS_KM).count();
        if (core < MIN_TOWN_PLACES || core < points.size() * CORE_SHARE || far >= MIN_TOWN_PLACES) {
            return Optional.empty();
        }
        double radius = km[(int) Math.min(km.length - 1, Math.floor(km.length * RADIUS_QUANTILE))];
        return Optional.of(new double[]{lat, lng, Math.max(MIN_RADIUS_KM, Math.min(MAX_RADIUS_KM, radius))});
    }

    private static Optional<Found> largestCluster(List<Point> points) {
        Map<String, List<double[]>> byToken = new LinkedHashMap<>();
        points.forEach(p -> byToken.computeIfAbsent(p.token(), k -> new ArrayList<>()).add(p.at()));
        return byToken.entrySet().stream().sorted(Comparator.comparingInt(
                        (Map.Entry<String, List<double[]>> e) -> e.getValue().size()).reversed())
                .flatMap(e -> cluster(e.getValue()).map(at -> new Found(e.getKey(), at)).stream())
                .findFirst();
    }

    private static double median(double[] values) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int mid = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) / 2;
    }
}
