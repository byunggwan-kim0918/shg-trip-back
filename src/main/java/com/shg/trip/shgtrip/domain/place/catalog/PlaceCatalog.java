package com.shg.trip.shgtrip.domain.place.catalog;

import com.shg.trip.shgtrip.domain.place.destination.Destination;
import com.shg.trip.shgtrip.global.util.GeoUtils;
import lombok.extern.slf4j.Slf4j;
import org.duckdb.DuckDBConnection;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Array;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * 운영 DB 밖 장소 카탈로그. 나라별 Parquet 파일(place-pipeline 기준 선별 전체)을 DuckDB로 읽는다.
 * 운영 DB는 국가별 품질과 수요에 따라 핵심 장소를 관리한다. 초안이 고른 장소가 DB에 없을 때 여기서 찾아 DB로 올린다.
 * 경로가 비어 있으면 꺼져 있고 조회는 빈 결과다. 빈은 {@link PlaceCatalogConfig}가 만든다.
 *
 * <p>파일 열: name·name_key·name_ko·name_ko_key·address·latitude·longitude·category·region·country·source·
 * fsq_place_id·wikidata_id·wikidata_sitelinks·place_role·cuisine·description·tags·embedding, 있으면 bare_key·readings·latin·
 * alias_keys(같은 곳으로 합쳐진 원천 행의 이름 키)·source_ref(이 행의 원천 id)·member_refs(합쳐진 원천 행의 원천 id)·
 * wikidata_checked(구축이 Wikidata 스냅샷과 견줬는지).
 * 이름 키는 DB {@code place_name_key}로 만든 값이라 {@code PlaceRepository} 이름 조회와 같은 규칙으로 맞춘다.
 */
@Slf4j
public class PlaceCatalog implements AutoCloseable {

    private static final int COMPACT_LIMIT = 200;
    private static final int EDGES_LIMIT = 50;
    /** 이름 대조에 읽는 열. 임베딩은 행당 수 KB라 DB로 새로 올릴 한 행만 {@link #embeddingOf}로 읽는다. */
    private static final String BASE_COLUMNS = "name, name_ko, address, latitude, longitude, category, region, country, "
            + "source, fsq_place_id, wikidata_id, wikidata_sitelinks, place_role, cuisine, description, tags";
    /** 원천 id 열이 없는 파일은 빈 목록이다. 승격은 그때 fsq id·이름·주소·좌표로만 같은 장소를 찾는다. */
    private final String columns;
    private final String archiveColumns;

    private final DuckDBConnection connection;
    /** 이름 읽기 열은 현지어 이름 확인에만 써서 같은 행 조회({@link #twinOf})에서만 읽는다. 열이 없는 파일은 빈 목록이다. */
    private final String twinColumns;
    private final boolean hasBareKey;
    private final boolean hasAliasKeys;
    private final boolean hasArchiveId;
    private final boolean hasSourceRef;
    private final boolean hasListingState;
    /** 한 일정을 짓는 동안 같은 이름을 요구 확인·위치·항목 단계에서 여러 번 해석하고, 파일은 실행 중에 바뀌지 않는다. */
    private final java.util.Map<String, List<CatalogPlace>> cache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger cachedRows = new java.util.concurrent.atomic.AtomicInteger();
    /** 행 하나가 설명·태그를 합쳐 1KB 안팎이라 캐시를 수십 MB 안에 둔다. */
    private static final int CACHE_MAX_ROWS = 50_000;

    private final java.util.function.Supplier<java.util.Set<String>> outdated;

    public PlaceCatalog(String path) {
        this(path, java.util.Set::of);
    }

    PlaceCatalog(String path, java.util.function.Supplier<java.util.Set<String>> outdated) {
        this.outdated = outdated;
        this.connection = path == null || path.isBlank() ? null : open(path);
        this.hasBareKey = hasColumn("bare_key");
        this.hasAliasKeys = hasColumn("alias_keys");
        this.hasArchiveId = hasColumn("archive_place_id");
        this.hasSourceRef = hasColumn("source_ref");
        this.hasListingState = hasColumn("listing_state");
        this.columns = BASE_COLUMNS + (hasSourceRef && hasColumn("member_refs")
                ? ", list_prepend(source_ref, member_refs) AS source_refs" : ", []::VARCHAR[] AS source_refs")
                + (hasColumn("wikidata_checked") ? ", coalesce(wikidata_checked, false) AS wikidata_checked"
                        : ", false AS wikidata_checked");
        this.archiveColumns = "embedding, " + optionalText("opening_hours") + ", "
                + optionalText("opening_hours_source") + ", " + optionalText("recognized_evidence_json");
        this.twinColumns = columns + (hasColumn("readings") ? ", readings" : ", []::VARCHAR[] AS readings")
                + (hasColumn("latin") ? ", latin" : ", []::VARCHAR[] AS latin");
    }

    boolean current(String country) {
        return country != null && !outdated.get().contains(country);
    }

    private List<CatalogPlace> currentRows(List<CatalogPlace> rows) {
        if (rows.isEmpty()) return rows;
        var excluded = outdated.get();
        return excluded.isEmpty() ? rows : rows.stream().filter(row -> !excluded.contains(row.country())).toList();
    }

    private boolean hasColumn(String column) {
        if (connection == null) return false;
        try (Statement s = connection.createStatement();
             ResultSet rs = s.executeQuery("SELECT 1 FROM (DESCRIBE catalog) WHERE column_name = '" + column + "'")) {
            return rs.next();
        } catch (SQLException e) {
            return false;
        }
    }

    private String optionalText(String field) {
        return hasColumn(field) ? field : "NULL::VARCHAR AS " + field;
    }

    /**
     * DB 장소와 같은 카탈로그 행의 이름 읽기. 같은 이름·지역에서 가장 가까운 행이고 {@link #TWIN_METERS} 밖이면 없는 것이다.
     * DB에는 보강이 지은 한국어 이름 하나뿐이라 현지어 이름으로 찾은 장소를 확인할 때 이 읽기를 쓴다.
     */
    public CatalogPlace twinOf(String name, String region, double latitude, double longitude) {
        if (connection == null || name == null || region == null) return null;
        String key = name + "|" + region + "|" + latitude + "|" + longitude;
        java.util.Optional<CatalogPlace> hit = twins.get(key);
        if (hit != null) return hit.filter(row -> current(row.country())).orElse(null);
        CatalogPlace found = findTwin(name, region, latitude, longitude);
        if (twins.size() >= CACHE_MAX_ROWS) twins.clear();
        twins.put(key, java.util.Optional.ofNullable(found));
        return found != null && current(found.country()) ? found : null;
    }

    private final java.util.Map<String, java.util.Optional<CatalogPlace>> twins = new java.util.concurrent.ConcurrentHashMap<>();

    private CatalogPlace findTwin(String name, String region, double latitude, double longitude) {
        String sql = "SELECT " + twinColumns + " FROM catalog WHERE region = ? AND name = ? ORDER BY "
                + "abs(latitude - ?) + abs(longitude - ?) LIMIT 1";
        try (DuckDBConnection d = (DuckDBConnection) connection.duplicate(); PreparedStatement ps = d.prepareStatement(sql)) {
            ps.setString(1, region);
            ps.setString(2, name);
            ps.setDouble(3, latitude);
            ps.setDouble(4, longitude);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                CatalogPlace c = row(rs, true);
                return GeoUtils.haversine(latitude, longitude, c.latitude(), c.longitude())
                        * 1000 <= TWIN_METERS ? c : null;
            }
        } catch (SQLException e) {
            log.warn("장소 카탈로그 같은 행 조회 실패: {}", e.getMessage());
            return null;
        }
    }

    /** DB에 적재할 때 좌표를 그대로 옮기므로 같은 행은 사실상 같은 좌표다. */
    private static final double TWIN_METERS = 50;
    /** 이름 조회는 열 몇 개만 읽어 수십 MB면 되고, 운영 컨테이너는 2GB를 JVM과 나눈다. */
    private static final String MEMORY_LIMIT = "256MB";
    private static final int THREADS = 2;

    private static DuckDBConnection open(String path) {
        if (!Files.isDirectory(Path.of(path))) {
            throw new IllegalStateException("장소 카탈로그 폴더가 없다: " + path);
        }
        try {
            DuckDBConnection c = (DuckDBConnection) DriverManager.getConnection("jdbc:duckdb:");
            try (Statement s = c.createStatement()) {
                // 이름 조회마다 Parquet 메타데이터를 다시 읽지 않게 한다. 파일은 실행 중에 바뀌지 않는다.
                s.execute("SET GLOBAL parquet_metadata_cache = true");
                // DuckDB는 기본으로 기기 메모리의 80%·전체 코어를 잡아 같은 컨테이너의 JVM과 다툰다.
                s.execute("SET memory_limit = '" + MEMORY_LIMIT + "'");
                s.execute("SET threads = " + THREADS);
                // 나라마다 다른 때 만든 파일은 열이 다를 수 있어, 없는 열은 NULL로 읽는다.
                s.execute("CREATE VIEW catalog AS SELECT * FROM read_parquet('"
                        + Path.of(path).resolve("*.parquet").toString().replace("'", "''") + "', union_by_name = true)");
            }
            return c;
        } catch (SQLException e) {
            throw new IllegalStateException("DuckDB를 열지 못했다", e);
        }
    }

    public boolean enabled() {
        return connection != null;
    }

    public Optional<CatalogPlace> findArchived(long id, String country) {
        if (!hasArchiveId || country == null || country.isBlank()) return Optional.empty();
        String sql = "SELECT " + columns + " FROM catalog WHERE archive_place_id = ? AND country = ? LIMIT 2";
        try (DuckDBConnection c = (DuckDBConnection) connection.duplicate();
             PreparedStatement statement = c.prepareStatement(sql)) {
            statement.setLong(1, id);
            statement.setString(2, country);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                CatalogPlace place = row(result, false);
                return result.next() || !current(country) ? Optional.empty() : Optional.of(place);
            }
        } catch (SQLException e) {
            log.warn("장소 카탈로그 이전 ID 조회 실패: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** {@code PlaceRepository.findActiveByCompactName}과 같은 조건(이름·한국어 이름 키가 질의를 담거나 질의에 담김). */
    public List<CatalogPlace> findByCompactName(String compact, int minLength, Collection<String> regions,
                                                Collection<String> roles) {
        String where = "(contains(name_key, ?) OR (length(name_key) >= ? AND contains(?, name_key))"
                + " OR contains(name_ko_key, ?) OR (length(name_ko_key) >= ? AND contains(?, name_ko_key)))";
        return query(where, List.of(compact, minLength, compact, compact, minLength, compact), regions, roles,
                COMPACT_LIMIT);
    }

    /**
     * 이름·괄호 뗀 이름·한국어 이름·합쳐진 원천 행 이름 키가 key와 같은 행. 괄호 뗀 키 열이 없는 파일은 포함 조회로 대신한다.
     * 합쳐진 원천 행은 카탈로그에서 빠지므로 그 이름(青い池 → 대표 Blue Pond)은 대표 행의 별칭 키로만 찾는다.
     */
    public List<CatalogPlace> findByExactKey(String key, Collection<String> regions, Collection<String> roles) {
        if (!hasBareKey) return findByCompactName(key, key.length(), regions, roles);
        if (hasAliasKeys) {
            return query("(name_key = ? OR bare_key = ? OR name_ko_key = ? OR list_contains(alias_keys, ?))",
                    List.of(key, key, key, key), regions, roles, COMPACT_LIMIT);
        }
        return query("(name_key = ? OR bare_key = ? OR name_ko_key = ?)", List.of(key, key, key), regions, roles,
                COMPACT_LIMIT);
    }

    /** {@code PlaceRepository.findActiveByNameEdges}와 같은 조건(이름 키가 head로 시작하고 tail로 끝남). */
    public List<CatalogPlace> findByNameEdges(String head, String tail, Collection<String> regions,
                                              Collection<String> roles) {
        String where = "((starts_with(name_key, ?) AND ends_with(name_key, ?))"
                + " OR (starts_with(name_ko_key, ?) AND ends_with(name_ko_key, ?)))";
        return query(where, List.of(head, tail, head, tail), regions, roles, EDGES_LIMIT);
    }

    private List<CatalogPlace> query(String where, List<Object> params, Collection<String> regions,
                                     Collection<String> roles, int limit) {
        if (connection == null || regions == null || regions.isEmpty()) return List.of();
        List<String> roleList = roles == null ? List.of() : List.copyOf(roles);
        String roleFilter = roleList.isEmpty() ? "place_role IS NULL"
                : "(place_role IS NULL OR place_role IN (" + marks(roleList.size()) + "))";
        String sql = "SELECT " + columns + " FROM catalog WHERE region IN (" + marks(regions.size()) + ") AND "
                + roleFilter + " AND " + where + " ORDER BY length(name), name LIMIT " + limit;
        String cacheKey = sql + "|" + regions + "|" + roleList + "|" + params;
        List<CatalogPlace> cached = cache.get(cacheKey);
        if (cached != null) return currentRows(cached);
        List<CatalogPlace> out = new ArrayList<>();
        try (DuckDBConnection c = (DuckDBConnection) connection.duplicate();
             PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            for (String r : regions) ps.setString(i++, r);
            for (String r : roleList) ps.setString(i++, r);
            for (Object p : params) ps.setObject(i++, p);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(row(rs, false));
            }
        } catch (SQLException e) {
            // 카탈로그를 못 읽으면 DB 장소만으로 짓는다. 생성 자체를 실패시키지 않는다.
            log.warn("장소 카탈로그 조회 실패: {}", e.getMessage());
            return List.of();
        }
        List<CatalogPlace> result = List.copyOf(out);
        if (cachedRows.addAndGet(result.size()) > CACHE_MAX_ROWS) {
            cache.clear();
            cachedRows.set(result.size());
        }
        cache.put(cacheKey, result);
        return currentRows(result);
    }

    /** 방문지 주변에서 같은 행정 권역의 정규 식당 후보만 찾는다. */
    public List<CatalogPlace> nearbyMeals(String country, String region, double[] point, double radiusKm) {
        if (country == null || region == null || region.isBlank() || point == null || radiusKm <= 0) return List.of();
        var area = new Destination(country, region, null, point[0], point[1], radiusKm, "city", null, List.of(), List.of());
        return regionalCandidates(area, List.of("MEAL"), 8).stream()
                .filter(row -> region.equals(row.region()) && country.equals(row.country())).toList();
    }

    /** 이름을 아직 고르지 않은 여행의 후보. 승인된 권역과 역할 안에서 자격이 있는 행만 읽는다. */
    List<CatalogPlace> regionalCandidates(Destination destination, List<String> roles, int limit) {
        if (!hasListingState || !current(destination.country()) || roles.isEmpty() || limit <= 0
                || !Double.isFinite(destination.lat()) || Math.abs(destination.lat()) > 90
                || !Double.isFinite(destination.lng()) || Math.abs(destination.lng()) > 180
                || !Double.isFinite(destination.radiusKm()) || destination.radiusKm() < 0) return List.of();
        double radius = destination.radiusKm();
        double latitudeDelta = radius == 0 ? 180 : Math.toDegrees(radius / 6371.0);
        String sql = """
                WITH scoped AS (
                    SELECT *, 12742 * asin(sqrt(least(1,
                        pow(sin(radians(latitude - ?) / 2), 2) + cos(radians(?)) *
                        cos(radians(latitude)) * pow(sin(radians(longitude - ?) / 2), 2)))) AS distance_km
                    FROM catalog
                    WHERE country = ? AND listing_state = 'eligible' AND latitude BETWEEN ? AND ?
                      AND longitude BETWEEN -180 AND 180 AND place_role IN (%s)
                      AND (? > 0 OR region = ?)
                )
                SELECT %s FROM scoped WHERE ? = 0 OR distance_km <= ?
                ORDER BY (region = ?) DESC NULLS LAST, %s distance_km, name, address, source
                LIMIT ?
                """.formatted(marks(roles.size()), columns,
                        roles.contains("SIGHT") ? "wikidata_sitelinks DESC NULLS LAST," : "");
        List<CatalogPlace> out = new ArrayList<>();
        try (DuckDBConnection c = (DuckDBConnection) connection.duplicate();
             PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            ps.setDouble(i++, destination.lat());
            ps.setDouble(i++, destination.lat());
            ps.setDouble(i++, destination.lng());
            ps.setString(i++, destination.country());
            ps.setDouble(i++, Math.max(-90, destination.lat() - latitudeDelta));
            ps.setDouble(i++, Math.min(90, destination.lat() + latitudeDelta));
            for (String role : roles) ps.setString(i++, role);
            ps.setDouble(i++, radius);
            ps.setString(i++, destination.name());
            ps.setDouble(i++, radius);
            ps.setDouble(i++, radius);
            ps.setString(i++, destination.name());
            ps.setInt(i, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(row(rs, false));
            }
        } catch (SQLException e) {
            log.warn("장소 카탈로그 권역 후보 조회 실패: {} ({})", destination.name(), e.getMessage());
            return List.of();
        }
        return current(destination.country()) ? List.copyOf(out) : List.of();
    }

    /** 좌표 상자 안 카탈로그 행의 지역 값. 목록 밖 여행지 장소를 광역 지역 값으로 찾을 때 쓴다. 조회가 실패하면 비어 있다. */
    public List<String> regionsInBox(String country, double lat, double lng, double dLat, double dLng) {
        if (connection == null || !current(country)) return List.of();
        String sql = "SELECT DISTINCT region FROM catalog WHERE country = ? AND region IS NOT NULL"
                + " AND latitude BETWEEN ? AND ? AND longitude BETWEEN ? AND ?";
        List<String> out = new ArrayList<>();
        try (DuckDBConnection c = (DuckDBConnection) connection.duplicate(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, country);
            ps.setDouble(2, lat - dLat);
            ps.setDouble(3, lat + dLat);
            ps.setDouble(4, lng - dLng);
            ps.setDouble(5, lng + dLng);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        } catch (SQLException e) {
            log.warn("장소 카탈로그 지역 조회 실패: {}", e.getMessage());
            return List.of();
        }
        return current(country) ? List.copyOf(out) : List.of();
    }

    /**
     * 주소에 낱말 하나라도 든 행의 [주소, 위도, 경도]. 목록 밖 마을의 위치를 주소로 잡을 때 쓴다. 조회가 실패하면 비어 있다.
     *
     * @param box [최소 위도, 최대 위도, 최소 경도, 최대 경도]. null이면 나라 전체다
     */
    public List<Object[]> addressesContaining(String country, Collection<String> words, double[] box, int limit) {
        if (connection == null || words.isEmpty()) return List.of();
        String sql = "SELECT address, latitude, longitude FROM catalog WHERE country = ? AND latitude IS NOT NULL"
                + (box == null ? "" : " AND latitude BETWEEN ? AND ? AND longitude BETWEEN ? AND ?") + " AND ("
                + String.join(" OR ", Collections.nCopies(words.size(), "contains(address, ?)")) + ") LIMIT " + limit;
        List<Object[]> out = new ArrayList<>();
        try (DuckDBConnection c = (DuckDBConnection) connection.duplicate(); PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            ps.setString(i++, country);
            if (box != null) for (double v : box) ps.setDouble(i++, v);
            for (String w : words) ps.setString(i++, w);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new Object[]{rs.getString(1), rs.getDouble(2), rs.getDouble(3)});
            }
        } catch (SQLException e) {
            log.warn("장소 카탈로그 주소 조회 실패: {}", e.getMessage());
            return List.of();
        }
        return current(country) ? out : List.of();
    }

    record ArchiveDetails(String embedding, String hours, String hoursSource, String claims) {
        static final ArchiveDetails EMPTY = new ArchiveDetails(null, null, null, null);
    }

    public String embeddingOf(CatalogPlace place) {
        return archiveDetails(place).embedding();
    }

    /** 후보 순위에서는 읽지 않은 임베딩과 운영 근거를, 신원이 정해진 한 행에서만 읽는다. */
    ArchiveDetails archiveDetails(CatalogPlace place) {
        if (connection == null || !current(place.country())) return ArchiveDetails.EMPTY;
        boolean bySource = hasSourceRef && !place.sourceRefs().isEmpty();
        String sql = "SELECT " + archiveColumns + " FROM catalog WHERE name = ?"
                + " AND address IS NOT DISTINCT FROM ? AND source = ? AND latitude = ? AND longitude = ? AND country = ?"
                + (bySource ? " AND source_ref = ?" : "") + " LIMIT 2";
        try (DuckDBConnection d = (DuckDBConnection) connection.duplicate(); PreparedStatement ps = d.prepareStatement(sql)) {
            ps.setString(1, place.name());
            ps.setString(2, place.address());
            ps.setString(3, place.source());
            ps.setDouble(4, place.latitude());
            ps.setDouble(5, place.longitude());
            ps.setString(6, place.country());
            if (bySource) ps.setString(7, place.sourceRefs().getFirst());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return ArchiveDetails.EMPTY;
                var details = new ArchiveDetails(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4));
                return rs.next() || !current(place.country()) ? ArchiveDetails.EMPTY : details;
            }
        } catch (SQLException e) {
            log.warn("장소 카탈로그 운영 근거 조회 실패: {}", e.getMessage());
            return ArchiveDetails.EMPTY;
        }
    }

    private static String marks(int n) {
        return String.join(", ", Collections.nCopies(n, "?"));
    }

    private static CatalogPlace row(ResultSet rs, boolean withReadings) throws SQLException {
        Array tags = rs.getArray("tags");
        List<String> tagList = new ArrayList<>();
        if (tags != null) {
            for (Object t : (Object[]) tags.getArray()) if (t != null) tagList.add(t.toString());
        }
        Number sitelinks = (Number) rs.getObject("wikidata_sitelinks");
        return new CatalogPlace(rs.getString("name"), rs.getString("name_ko"), rs.getString("address"),
                rs.getDouble("latitude"), rs.getDouble("longitude"), rs.getString("category"), rs.getString("region"),
                rs.getString("country"), rs.getString("source"), rs.getString("fsq_place_id"),
                rs.getString("wikidata_id"), sitelinks == null ? null : sitelinks.intValue(), rs.getString("place_role"),
                rs.getString("cuisine"), rs.getString("description"), List.copyOf(tagList), null,
                withReadings ? strings(rs.getArray("readings")) : List.of(),
                withReadings ? strings(rs.getArray("latin")) : List.of(), strings(rs.getArray("source_refs")),
                rs.getBoolean("wikidata_checked"));
    }

    private static List<String> strings(Array array) throws SQLException {
        if (array == null) return List.of();
        List<String> out = new ArrayList<>();
        for (Object o : (Object[]) array.getArray()) if (o != null) out.add(o.toString());
        return out;
    }

    @Override
    public void close() throws SQLException {
        if (connection != null) connection.close();
    }
}
