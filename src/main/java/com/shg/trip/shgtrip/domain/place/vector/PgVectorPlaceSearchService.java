package com.shg.trip.shgtrip.domain.place.vector;

import com.shg.trip.shgtrip.global.util.GeoUtils;
import com.shg.trip.shgtrip.domain.place.destination.DomesticCities;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Array;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class PgVectorPlaceSearchService implements PlaceVectorSearchService {

    private static final int REGION_SPLIT_THRESHOLD = 1;

    /**
     * HNSW 탐색 폭. 기본값(40)은 전역 최근접 40개 안에서 WHERE를 적용해, 여행지·카테고리 필터가
     * 좁으면 결과가 통째로 빈다. iterative_scan을 켜 필터 통과분을 LIMIT만큼 채울 때까지 더 탐색하게 한다.
     */
    private static final int HNSW_EF_SEARCH = 200;

    /** iterative_scan이 읽는 튜플 상한. 기본값(2만)은 전체 행이 늘수록 작은 지역의 필터 통과분을 다 찾기 전에 멈춘다. */
    private static final int HNSW_MAX_SCAN_TUPLES = 100_000;
    private static final double WIDE_SEARCH_KM = 8;

    /**
     * 인기도 시딩 갈래의 상·하한. 유사도 갈래와 비슷한 규모로 두어 한쪽이 윈도를 독식하지 않게 한다.
     * 제주 관광지 기준 12건이면 sitelinks 상위를 모두 담는다.
     */
    private static final int POPULARITY_SEED_MIN = 5;
    private static final int POPULARITY_SEED_MAX = 20;

    private static final String SELECT_COLUMNS = """
            SELECT p.id, p.name, p.address, p.category, p.tags, p.region, p.country,
                   p.latitude, p.longitude, p.description, p.rating, p.user_rating_count,
                   p.wikidata_sitelinks, p.place_role, p.cuisine, p.wikidata_id,
                   p.attributes::text AS attributes, p.name_ko, p.traveler_fame,
                   (p.tourapi_content_id IS NOT NULL) AS tourism_listed,
                   1 - (p.embedding <=> ?::halfvec) AS similarity_score
            FROM places p
            """;

    private final JdbcTemplate jdbcTemplate;

    /**
     * 임베딩이 있는 활성 행이 이보다 적은 지역은 HNSW 대신 정확 검색을 한다. 전역 그래프는 질의와 먼 작은 지역의 최근접을
     * 놓치고, 정확 검색은 이 크기에서 약 50ms다(1천 행당 1.7ms).
     */
    static final int EXACT_SCAN_MAX_ROWS = 30_000;
    /** 지역 행 수는 월간 적재로만 크게 바뀌어 자주 다시 세지 않는다. */
    private static final java.time.Duration REGION_SIZE_TTL = java.time.Duration.ofMinutes(30);

    private volatile Map<String, Long> regionSizes = Map.of();
    private volatile java.time.Instant regionSizesAt = java.time.Instant.EPOCH;

    @Override
    @Transactional(readOnly = true)
    public List<VectorSearchResult> search(VectorSearchRequest request) {
        if (request.queryVector() == null || request.queryVector().length == 0) {
            return List.of();
        }

        applyAnnSearchSettings();

        List<String> regions = normalizedRegions(request.destination(), request.regions());

        // 반경 검색을 지역별 몫으로 나누면 반경이 SQL에 걸리지 않아 지역마다 먼 상위만 받고 호출부에서 다 버려진다.
        if (regions != null && regions.size() > REGION_SPLIT_THRESHOLD && request.center() == null) {
            return searchByRegions(request, regions);
        }

        return searchSingle(request, regions);
    }

    @Override
    @Transactional(readOnly = true)
    public List<VectorSearchResult> findPopular(float[] queryVector, String country, List<String> regions,
                                                int limitPerRegion) {
        if (queryVector == null || queryVector.length == 0 || regions == null || regions.isEmpty()) {
            return List.of();
        }
        // 인기 상위는 역·공항이 절반을 넘어 관광 대분류만 남기지 않으면 LIMIT 안에서 명소가 밀린다.
        String sql = SELECT_COLUMNS + """
                WHERE p.embedding IS NOT NULL
                  AND p.active = true
                  AND p.merged_into_id IS NULL
                  AND NOT EXISTS (SELECT 1 FROM place_quality_holds h WHERE h.place_id = p.id AND h.scope = 'vector')
                  AND p.country = ?
                  AND (p.region = ? OR p.id = ANY(ARRAY(SELECT place_id FROM place_search_regions WHERE region = ?)))
                  AND p.wikidata_sitelinks > 0
                  AND NOT (p.latitude = 0 AND p.longitude = 0)
                  AND (p.place_role IS NULL OR p.place_role NOT IN ('NOT_VISITABLE', 'TRANSIT'))
                  AND p.category NOT ILIKE 'Travel and Transportation%'
                  AND p.category NOT ILIKE 'Dining and Drinking%'
                ORDER BY p.wikidata_sitelinks DESC, p.id
                LIMIT ?
                """;
        String vectorString = toVectorString(queryVector);
        List<VectorSearchResult> out = new ArrayList<>();
        for (String region : normalizedRegions(country, regions)) {
            out.addAll(jdbcTemplate.query(sql, (rs, rowNum) -> mapRow(rs), vectorString, country, region, region,
                    limitPerRegion));
        }
        Set<Long> seen = new HashSet<>();
        out.removeIf(result -> !seen.add(result.placeId()));
        return out;
    }

    @Override
    @Transactional
    public void store(Long placeId, float[] embedding) {
        String vectorString = toVectorString(embedding);
        jdbcTemplate.update(
                "UPDATE places SET embedding = ?::halfvec WHERE id = ?",
                vectorString, placeId
        );
        log.debug("Stored embedding for place id={}", placeId);
    }

    @Override
    @Transactional
    public void delete(Long placeId) {
        jdbcTemplate.update(
                "UPDATE places SET embedding = NULL WHERE id = ?",
                placeId
        );
        log.debug("Deleted embedding for place id={}", placeId);
    }

    /** V48 마이그레이션과 같은 정의여야 한다. */
    private static final String ANN_INDEX_DDL = """
            CREATE INDEX IF NOT EXISTS idx_places_embedding_hnsw ON places
                USING hnsw (embedding halfvec_cosine_ops)
                WITH (m = 16, ef_construction = 64)
            """;

    @Override
    public void dropAnnIndex() {
        jdbcTemplate.execute("DROP INDEX IF EXISTS idx_places_embedding_hnsw");
        log.info("근사 검색 인덱스 제거");
    }

    /**
     * 그래프가 maintenance_work_mem(기본 64MB)을 넘으면 디스크로 넘겨 빌드가 수십 배 느려져 이 연결에서만 올린다.
     * DB 인스턴스 메모리의 1/4을 넘기면 빌드 중 DB가 메모리 부족으로 재시작된다.
     */
    @Override
    public void createAnnIndex() {
        long start = System.currentTimeMillis();
        jdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) con -> {
            try (java.sql.Statement st = con.createStatement()) {
                st.execute("SET maintenance_work_mem = '" + annBuildMemory + "'");
                try {
                    st.execute(ANN_INDEX_DDL);
                } finally {
                    st.execute("RESET maintenance_work_mem");
                }
            }
            return null;
        });
        log.info("근사 검색 인덱스 생성 {}ms", System.currentTimeMillis() - start);
    }

    @org.springframework.beans.factory.annotation.Value("${vector.ann-build-memory:1GB}")
    private String annBuildMemory = "1GB";

    @Override
    @Transactional
    public void storeBatch(Map<Long, float[]> embeddings) {
        if (embeddings == null || embeddings.isEmpty()) {
            return;
        }

        String sql = "UPDATE places SET embedding = ?::halfvec WHERE id = ?";

        List<Object[]> batchArgs = embeddings.entrySet().stream()
                .map(entry -> new Object[]{toVectorString(entry.getValue()), entry.getKey()})
                .toList();

        jdbcTemplate.batchUpdate(sql, batchArgs);
        log.info("Stored embeddings for {} places in batch", embeddings.size());
    }

    /**
     * 필터가 있는 ANN 검색의 리콜을 보장하는 세션 설정. 트랜잭션 로컬(SET LOCAL)이라 커넥션 풀에
     * 반납된 뒤 다른 쿼리에 영향을 주지 않는다. pgvector 확장이 늦게 로드되면 파라미터가 아직
     * 등록되지 않아 실패할 수 있으므로, 실패는 로그만 남기고 기본값으로 진행한다(검색 중단 방지).
     */
    private void applyAnnSearchSettings() {
        try {
            jdbcTemplate.execute("SET LOCAL hnsw.ef_search = " + HNSW_EF_SEARCH);
            jdbcTemplate.execute("SET LOCAL hnsw.iterative_scan = 'relaxed_order'");
            jdbcTemplate.execute("SET LOCAL hnsw.max_scan_tuples = " + HNSW_MAX_SCAN_TUPLES);
        } catch (Exception e) {
            log.warn("HNSW 검색 파라미터 설정 실패 (기본값으로 진행): {}", e.getMessage());
        }
    }

    private static List<String> normalizedRegions(String country, List<String> regions) {
        if (!"KR".equals(country) || regions == null) return regions;
        return regions.stream().map(region -> DomesticCities.find(region).map(city -> city.name()).orElse(region))
                .distinct().toList();
    }

    private List<VectorSearchResult> searchByRegions(VectorSearchRequest request, List<String> regions) {
        int limitPerRegion = Math.max(1, request.limit() / regions.size());
        String vectorString = toVectorString(request.queryVector());

        List<VectorSearchResult> allResults = new ArrayList<>();

        for (String region : regions) {
            List<VectorSearchResult> regionResults = executeRegionQuery(
                    vectorString, request.destination(), region, limitPerRegion,
                    request.excludedCategoryPatterns(), request.popularitySeed(), request.placeRole()
            );
            allResults.addAll(regionResults);
        }

        Set<Long> seen = new HashSet<>();
        allResults.removeIf(result -> !seen.add(result.placeId()));
        allResults.sort(Comparator.comparingDouble(VectorSearchResult::similarityScore).reversed());

        if (allResults.size() > request.limit()) {
            return allResults.subList(0, request.limit());
        }
        return allResults;
    }

    private List<VectorSearchResult> searchSingle(VectorSearchRequest request, List<String> regions) {
        String vectorString = toVectorString(request.queryVector());

        StringBuilder where = new StringBuilder("""
                WHERE p.embedding IS NOT NULL
                  AND p.active = true
                  AND p.merged_into_id IS NULL
                  AND NOT EXISTS (SELECT 1 FROM place_quality_holds h WHERE h.place_id = p.id AND h.scope = 'vector')
                  AND p.country = ?
                  AND NOT (p.latitude = 0 AND p.longitude = 0)
                  AND (p.place_role IS NULL OR p.place_role <> 'NOT_VISITABLE')
                """);
        List<Object> whereParams = new ArrayList<>();
        whereParams.add(request.destination());

        if (regions != null && !regions.isEmpty()) {
            String placeholders = String.join(", ", Collections.nCopies(regions.size(), "?"));
            where.append(" AND (p.region IN (").append(placeholders)
                    .append(") OR p.id = ANY(ARRAY(SELECT place_id FROM place_search_regions WHERE region IN (")
                    .append(placeholders).append("))))\n");
            whereParams.addAll(regions);
            whereParams.addAll(regions);
        }

        appendCategoryExclusions(where, whereParams, request.excludedCategoryPatterns());
        appendPlaceRole(where, whereParams, request.placeRole());
        appendRadiusFilter(where, whereParams, request.center(), request.radiusKm());

        boolean exact = regions != null && !regions.isEmpty() && smallEnoughForExactScan(regions);
        if (!exact && request.center() != null && request.radiusKm() >= WIDE_SEARCH_KM) {
            // 범위 확장 쿼리의 일반 계획은 지역별 밀도와 반경을 몰라 큰 결과를 읽고 정렬할 수 있다.
            jdbcTemplate.execute("SET LOCAL plan_cache_mode = force_custom_plan");
        }
        if (request.center() == null || !log.isDebugEnabled()) {
            return queryTwoLeg(vectorString, where.toString(), whereParams, request.limit(), request.popularitySeed(), exact);
        }
        long started = System.nanoTime();
        List<VectorSearchResult> results = queryTwoLeg(vectorString, where.toString(), whereParams, request.limit(),
                request.popularitySeed(), exact);
        log.debug("near-query country={} regions={} center={} radius={}km limit={} role={} excludes={} seed={} exact={} rows={} elapsedMs={}",
                request.destination(), regions, request.center(), request.radiusKm(), request.limit(), request.placeRole(),
                request.excludedCategoryPatterns(), request.popularitySeed(), exact, results.size(),
                (System.nanoTime() - started) / 1_000_000);
        return results;
    }

    /**
     * 후보 윈도를 <b>유사도 최근접</b>과 <b>인기도 상위</b> 두 갈래로 가져온다.
     *
     * <p>질의가 <b>일반 명사</b>("오름·해안")면 이름·태그가 그 일반어 자체인 장소가 이기고, 고유한
     * 정체성을 가진 명소는 어휘가 겹치지 않아 밀린다. 윈도 밖에 있으면 재랭킹으로 이길 수 없어 윈도 자체를 넓힌다.
     *
     * <p>두 갈래를 UNION할 뿐 채택은 하지 않는다. 호출부가 슬롯 최소 유사도로 거르고
     * 하이브리드 점수로 재랭킹한다. 명소가 슬롯 의미에 안 맞으면 거기서 탈락한다.
     *
     * <p>{@code popularitySeed}가 false면 유사도 갈래만 쓴다(관광 외 슬롯).
     */
    private List<VectorSearchResult> queryTwoLeg(
            String vectorString, String whereClause, List<Object> whereParams, int limit,
            boolean popularitySeed, boolean exact) {

        int seedLimit = Math.min(POPULARITY_SEED_MAX, Math.max(POPULARITY_SEED_MIN, limit));

        // "+ 0"을 붙이면 거리 식이 HNSW 연산자와 달라져 지역 인덱스로 좁힌 뒤 정확하게 정렬한다.
        String distance = exact ? "(p.embedding <=> ?::halfvec) + 0" : "p.embedding <=> ?::halfvec";
        String similarityLeg = "(" + SELECT_COLUMNS + whereClause + "ORDER BY " + distance + "\nLIMIT ?)";
        if (!popularitySeed) {
            List<Object> params = new ArrayList<>();
            params.add(vectorString);
            params.addAll(whereParams);
            params.add(vectorString);
            params.add(limit);
            return jdbcTemplate.query(similarityLeg, params.toArray(), (rs, rowNum) -> mapRow(rs));
        }

        // 출처별로 같은 장소가 여러 행이라 묶지 않으면 상위 자리를 중복 행이 먹는다. 대표 행은 실행마다 같아야 한다.
        // 관광공사에 연결된 장소를 먼저 담아 언어판 수만 높은 기관·시설(관광공사 미등록)이 자리를 덜 차지하게 한다.
        String sql = similarityLeg + "\n"
                + "UNION\n"
                + "(SELECT * FROM ("
                + SELECT_COLUMNS.replaceFirst("SELECT", "SELECT DISTINCT ON (COALESCE(p.wikidata_id, p.name))")
                + whereClause + "  AND p.wikidata_sitelinks > 0\n"
                + "  AND COALESCE(p.place_role, '') NOT IN ('TRANSIT', 'LODGING')\n"
                + "ORDER BY COALESCE(p.wikidata_id, p.name), p.tourapi_content_id IS NOT NULL DESC,"
                + " p.wikidata_sitelinks DESC, p.place_role = 'SIGHT' DESC, p.id) seed\n"
                + "ORDER BY seed.tourism_listed DESC, seed.wikidata_sitelinks DESC, seed.id\nLIMIT ?)";

        List<Object> params = new ArrayList<>();
        params.add(vectorString);          // 1번 갈래 SELECT의 similarity_score
        params.addAll(whereParams);
        params.add(vectorString);          // 1번 갈래 ORDER BY
        params.add(limit);
        params.add(vectorString);          // 2번 갈래 SELECT의 similarity_score
        params.addAll(whereParams);
        params.add(seedLimit);

        return jdbcTemplate.query(sql, params.toArray(), (rs, rowNum) -> mapRow(rs));
    }

    private List<VectorSearchResult> executeRegionQuery(
            String vectorString, String country, String targetRegion, int limitPerRegion,
            List<String> excludedCategoryPatterns, boolean popularitySeed, String placeRole) {

        StringBuilder where = new StringBuilder("""
                WHERE p.embedding IS NOT NULL
                  AND p.active = true
                  AND p.merged_into_id IS NULL
                  AND NOT EXISTS (SELECT 1 FROM place_quality_holds h WHERE h.place_id = p.id AND h.scope = 'vector')
                  AND p.country = ?
                  AND (p.region = ? OR p.id = ANY(ARRAY(SELECT place_id FROM place_search_regions WHERE region = ?)))
                  AND NOT (p.latitude = 0 AND p.longitude = 0)
                  AND (p.place_role IS NULL OR p.place_role <> 'NOT_VISITABLE')
                """);
        List<Object> whereParams = new ArrayList<>();
        whereParams.add(country);
        whereParams.add(targetRegion);
        whereParams.add(targetRegion);

        appendCategoryExclusions(where, whereParams, excludedCategoryPatterns);
        appendPlaceRole(where, whereParams, placeRole);

        return queryTwoLeg(vectorString, where.toString(), whereParams, limitPerRegion, popularitySeed,
                smallEnoughForExactScan(List.of(targetRegion)));
    }

    /** 모르는 지역(행 수를 세기 전 새 지역)은 HNSW로 둔다. 정확 검색이 큰 지역에 걸리면 수백 ms가 든다. */
    boolean smallEnoughForExactScan(Collection<String> regions) {
        Map<String, Long> sizes = regionSizes();
        long total = 0;
        for (String region : regions) {
            Long size = sizes.get(region);
            if (size == null) return false;
            total += size;
        }
        return total < EXACT_SCAN_MAX_ROWS;
    }

    private Map<String, Long> regionSizes() {
        if (java.time.Instant.now().isBefore(regionSizesAt.plus(REGION_SIZE_TTL))) return regionSizes;
        try {
            Map<String, Long> counted = new HashMap<>();
            jdbcTemplate.query("SELECT region, count(*) FROM places WHERE active AND embedding IS NOT NULL "
                    + "AND region IS NOT NULL GROUP BY region", rs -> {
                counted.put(rs.getString(1), rs.getLong(2));
            });
            regionSizes = Map.copyOf(counted);
        } catch (RuntimeException e) {
            log.warn("지역 행 수를 세지 못해 HNSW로 검색한다: {}", e.getMessage());
        }
        regionSizesAt = java.time.Instant.now();
        return regionSizes;
    }

    /**
     * 중심 좌표 기준 반경 필터를 덧붙인다. 위경도 bounding box로 좁힌 뒤 정확한 거리는 호출부가
     * 다시 거른다. box만으로 충분히 좁아져 ANN 리콜 손실 없이 "그 지역 안"을 보장할 수 있다.
     */
    private void appendRadiusFilter(StringBuilder sql, List<Object> params, double[] center, double radiusKm) {
        if (center == null || radiusKm <= 0) return;
        GeoUtils.RadiusBounds bounds = GeoUtils.radiusBounds(center[0], center[1], radiusKm);
        sql.append("  AND p.latitude BETWEEN ? AND ?\n");
        sql.append(bounds.west() > bounds.east()
                ? "  AND (p.longitude >= ? OR p.longitude <= ?)\n" : "  AND p.longitude BETWEEN ? AND ?\n");
        params.add(BigDecimal.valueOf(bounds.south()));
        params.add(BigDecimal.valueOf(bounds.north()));
        params.add(BigDecimal.valueOf(bounds.west()));
        params.add(BigDecimal.valueOf(bounds.east()));
    }

    private void appendPlaceRole(StringBuilder sql, List<Object> params, String placeRole) {
        if (placeRole == null) return;
        sql.append("  AND p.place_role = ?\n");
        params.add(placeRole);
    }

    /**
     * 슬롯에서 "명백히 틀린 대분류"만 배제하는 WHERE 절을 덧붙인다(소프트 필터의 하한선).
     * 마법사 카테고리 id와 DB category(Foursquare 계층 경로)는 형식이 달라 하드 매칭이 불가능하고
     * DB 오적재도 흔하므로, 의미 판별은 벡터 유사도에 맡기고 여기서는 카페 슬롯에 숙소가 나오는
     * 식의 명백한 오분류만 제거한다. 패턴이 비어 있으면 아무것도 배제하지 않는다.
     */
    private void appendCategoryExclusions(StringBuilder sql, List<Object> params, List<String> patterns) {
        if (patterns == null || patterns.isEmpty()) return;
        for (String pattern : patterns) {
            if (pattern == null || pattern.isBlank()) continue;
            // category가 NULL인 행은 판단할 수 없어 남긴다.
            sql.append("  AND (p.category IS NULL OR p.category NOT ILIKE ?)\n");
            params.add("%" + pattern.trim() + "%");
        }
    }

    private VectorSearchResult mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        List<String> tags = null;
        Array tagsArray = rs.getArray("tags");
        if (tagsArray != null) {
            String[] tagValues = (String[]) tagsArray.getArray();
            tags = tagValues != null ? Arrays.asList(tagValues) : null;
        }

        BigDecimal rating = rs.getBigDecimal("rating");

        // 리뷰 수는 백필 전에는 NULL이다. getInt는 NULL을 0으로 돌려주므로 wasNull로 구분해야
        // "리뷰 0개"와 "미상"이 섞이지 않는다. 랭킹이 둘을 다르게 다룬다.
        int reviewCountRaw = rs.getInt("user_rating_count");
        Integer userRatingCount = rs.wasNull() ? null : reviewCountRaw;

        // sitelinks도 NULL(미매칭) / 0(항목없음) / 1+(인기도) 세 상태를 구분해야 한다.
        // getInt가 NULL을 0으로 돌려주므로 wasNull 없이는 "아직 안 봤음"과 "봐도 없음"이 섞인다.
        int sitelinksRaw = rs.getInt("wikidata_sitelinks");
        Integer wikidataSitelinks = rs.wasNull() ? null : sitelinksRaw;
        short fameRaw = rs.getShort("traveler_fame");
        Short travelerFame = rs.wasNull() ? null : fameRaw;

        return new VectorSearchResult(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getString("address"),
                rs.getString("category"),
                tags,
                rs.getString("region"),
                rs.getString("country"),
                rs.getBigDecimal("latitude"),
                rs.getBigDecimal("longitude"),
                rs.getString("description"),
                rating,
                userRatingCount,
                wikidataSitelinks,
                rs.getDouble("similarity_score"),
                rs.getString("place_role"),
                rs.getString("cuisine"),
                rs.getString("wikidata_id"),
                com.shg.trip.shgtrip.domain.place.entity.PlaceAttributes.fromJson(rs.getString("attributes")),
                rs.getString("name_ko"),
                travelerFame,
                rs.getBoolean("tourism_listed")
        );
    }

    /**
     * pgvector 문자열 형식. 예: [0.1, 0.2, 0.3] → "[0.1,0.2,0.3]"
     */
    private String toVectorString(float[] vector) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) sb.append(",");
            sb.append(vector[i]);
        }
        sb.append("]");
        return sb.toString();
    }
}
