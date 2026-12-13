package com.shg.trip.shgtrip.domain.place.repository;

import com.shg.trip.shgtrip.domain.place.integrity.PlaceFingerprints;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.entity.PlaceQualityHold;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.math.BigDecimal;
import java.time.OffsetDateTime;

public interface PlaceRepository extends JpaRepository<Place, Long> {

    /**
     * 장소명 + 주소로 기존 장소 조회 (AI 응답 → DB 매핑용, 활성 상태만).
     * 중복 행이 있으면 <b>데이터가 많은 쪽</b>(이미지 → Wikidata 매칭)을 고르고, 동률이면 최신순.
     *
     * <p>{@code source='google'} 행은 약관에 따라 Google 유래 필드를 지워 가장 빈약하므로 출처 이름으로 고르지 않는다.
     */
    @Query("""
            SELECT p FROM Place p
            WHERE p.name = :name AND p.address = :address AND p.active = true
            ORDER BY CASE WHEN p.imageUrl IS NOT NULL THEN 0 ELSE 1 END,
                     CASE WHEN p.wikidataSitelinks IS NOT NULL THEN 0 ELSE 1 END,
                     p.createdAt DESC
            """)
    List<Place> findByNameAndAddressList(@Param("name") String name, @Param("address") String address);

    default Optional<Place> findByNameAndAddress(String name, String address) {
        return findByNameAndAddressList(name, address).stream().findFirst();
    }

    /**
     * 자유입력 장소명을 DB에서 해소할 때 쓰는 이름 부분일치 검색. <b>여행지에서 가까운 순</b>이다.
     *
     * <p>좌표가 없거나 (0,0)인 행은 제외한다. 동선·지도에 쓸 수 없는 장소를 사용자가 지정한
     * 필수 방문지로 넣으면 그 스텝이 통째로 깨진다.
     *
     * <p>이름 길이순으로 자르면 "스타벅스"처럼 전국에 수백 건인 이름에서 여행지 안의 지점이 잘려 나가므로
     * 거리로 자른다. 거리 동률이면 이름이 짧은 쪽을 먼저 준다("성산일출봉 주차장"보다 "성산일출봉").
     *
     * <p>{@code searchByRadius}와 같은 Haversine 근사식을 쓴다(JPQL에서 검증된 형태).
     */
    @Query("""
            SELECT p FROM Place p
            WHERE p.active = true
              AND p.latitude IS NOT NULL AND p.longitude IS NOT NULL
              AND NOT (p.latitude = 0 AND p.longitude = 0)
              AND (LOWER(p.name) LIKE LOWER(CONCAT('%', :name, '%'))
                OR LOWER(p.nameKo) LIKE LOWER(CONCAT('%', :name, '%'))
                OR (:compact <> '' AND (CAST(function('place_name_key', p.name) AS String) LIKE CONCAT('%', :compact, '%')
                    OR CAST(function('place_name_key', p.nameKo) AS String) LIKE CONCAT('%', :compact, '%'))))
            ORDER BY (6371 * acos(
                cos(radians(:lat)) * cos(radians(p.latitude)) *
                cos(radians(p.longitude) - radians(:lng)) +
                sin(radians(:lat)) * sin(radians(p.latitude))
            )), LENGTH(p.name), p.id
            """)
    List<Place> findActiveByNameLikeNearest(@Param("name") String name,
                                            @Param("compact") String compact,
                                            @Param("lat") double lat,
                                            @Param("lng") double lng,
                                            Pageable pageable);

    String KEYWORD_MATCH = """
            ((p.active = true
              AND (p.placeRole IS NULL OR p.placeRole <> 'NOT_VISITABLE')
              AND (LOWER(p.name) LIKE CONCAT('%', :keyword, '%') ESCAPE '\\'
                OR LOWER(p.nameKo) LIKE CONCAT('%', :keyword, '%') ESCAPE '\\'
                OR p.id IN (SELECT a.placeId FROM PlaceSearchAlias a WHERE a.nameKey = :compact)
                OR LOWER(p.address) LIKE CONCAT('%', :keyword, '%') ESCAPE '\\'
                OR LOWER(p.description) LIKE CONCAT('%', :keyword, '%') ESCAPE '\\'
                OR (:compact <> '' AND (CAST(function('place_name_key', p.name) AS String) LIKE CONCAT('%', :compact, '%')
                    OR CAST(function('place_name_key', p.nameKo) AS String) LIKE CONCAT('%', :compact, '%'))))
              ) OR (p.active = false AND p.deactivatedReason = 'policy' AND p.mergedIntoId IS NULL
                AND :compact <> '' AND (CAST(function('place_name_key', p.name) AS String) = :compact
                    OR p.id IN (SELECT a.placeId FROM PlaceSearchAlias a WHERE a.nameKey = :compact))
                AND p.id IN (SELECT h.placeId FROM PlaceQualityHold h WHERE h.scope = 'name_only')))
            """;

    String CATEGORY_MATCH = """
             AND (:category IS NULL OR (p.active = true AND p.category = :category)
                OR (p.active = false AND p.id IN (SELECT h.placeId FROM PlaceQualityHold h
                        WHERE h.scope = 'name_only' AND h.listingCategory = :category)))
            """;

    String KEYWORD_RELEVANCE = """
            ORDER BY CASE
                       WHEN LOWER(p.name) = :exact OR LOWER(p.nameKo) = :exact THEN 0
                       WHEN p.id IN (SELECT a.placeId FROM PlaceSearchAlias a WHERE a.nameKey = :compact) THEN 0
                       WHEN :compact <> '' AND (CAST(function('place_name_key', p.name) AS String) = :compact
                         OR CAST(function('place_name_key', p.nameKo) AS String) = :compact) THEN 0
                       WHEN LOWER(p.name) LIKE CONCAT(:keyword, ' (%') ESCAPE '\\' THEN 0
                       WHEN LOWER(p.name) LIKE CONCAT(:keyword, '%') ESCAPE '\\'
                         OR LOWER(p.nameKo) LIKE CONCAT(:keyword, '%') ESCAPE '\\' THEN 1
                       WHEN LOWER(p.name) LIKE CONCAT('%', :keyword, '%') ESCAPE '\\'
                         OR LOWER(p.nameKo) LIKE CONCAT('%', :keyword, '%') ESCAPE '\\' THEN 2
                       ELSE 3
                     END,
            """;
    String KEYWORD_TIEBREAK = """
                     p.wikidataSitelinks DESC NULLS LAST,
                     p.rating DESC NULLS LAST,
                     LENGTH(p.name),
                     p.id
            """;
    String KEYWORD_RANK = KEYWORD_RELEVANCE + KEYWORD_TIEBREAK;

    /**
     * 평점은 대부분 비어 있어 평점순이면 설명에만 키워드가 든 장소가 실제 명소보다 앞선다.
     * 순서를 쿼리가 정하므로 Pageable에 정렬을 넣으면 안 된다.
     *
     * @param keyword  소문자로 바꾸고 LIKE 와일드카드(\\, %, _)를 이스케이프한 값
     * @param compact  {@code PlaceNames.exactKey}로 만든 값. 띄어쓰기만 다른 이름("후쿠오카타워")을 잇는다
     * @param category null이면 전체
     */
    @Query(value = "SELECT p FROM Place p WHERE " + KEYWORD_MATCH
            + CATEGORY_MATCH + KEYWORD_RANK,
            countQuery = "SELECT COUNT(p) FROM Place p WHERE " + KEYWORD_MATCH
            + CATEGORY_MATCH)
    Page<Place> searchByKeyword(@Param("keyword") String keyword,
                                @Param("exact") String exact,
                                @Param("compact") String compact,
                                @Param("category") String category,
                                Pageable pageable);

    /**
     * 이름 키({@code place_name_key})로 찾는다. 이름이 질의를 담거나, 질의가 이름(최소 {@code minLength}자)을 담는 행이다.
     * 모델이 쓴 "수원 통닭거리"와 DB의 "수원통닭거리"처럼 띄어쓰기만 다른 이름을 잇는다. 해외 장소는 원어 이름 대신
     * 한국어 이름(name_ko)으로도 찾는다. 역할이 아직 없는 행과 같은 곳으로 합쳐진 행도 돌려준다(호출부가 역할 짐작·대표 행으로 바꾼다).
     *
     * @param compact {@code PlaceNames.exactKey}로 만든 질의
     */
    @Query(value = """
            SELECT * FROM places
            WHERE active AND region IN (:regions) AND (place_role IN (:roles) OR place_role IS NULL)
              AND latitude IS NOT NULL AND longitude IS NOT NULL
              AND (place_name_key(name) LIKE '%' || :compact || '%'
                   OR (length(place_name_key(name)) >= :minLength AND position(place_name_key(name) IN :compact) > 0)
                   OR place_name_key(name_ko) LIKE '%' || :compact || '%'
                   OR (length(place_name_key(name_ko)) >= :minLength AND position(place_name_key(name_ko) IN :compact) > 0))
            ORDER BY merged_into_id IS NOT NULL, length(name), id
            LIMIT 200
            """, nativeQuery = true)
    List<Place> findActiveByCompactName(@Param("compact") String compact,
                                        @Param("minLength") int minLength,
                                        @Param("regions") Collection<String> regions,
                                        @Param("roles") Collection<String> roles);

    /** 전체 이름의 표기 변형을 한 번에 대조해 이름 일부만 같은 지점과 구별한다. */
    @Query(value = """
            SELECT p.* FROM places p WHERE p.active AND p.region IN (:regions)
              AND p.merged_into_id IS NULL AND p.place_role IN (:roles)
              AND (place_name_key(p.name) IN (:keys) OR place_name_key(p.name_ko) IN (:keys))
            ORDER BY p.id LIMIT 2
            """, nativeQuery = true)
    List<Place> findExactSpellings(@Param("keys") Collection<String> keys,
                                   @Param("regions") Collection<String> regions, @Param("roles") Collection<String> roles);

    /** 이름 컬럼으로 못 찾은 현역 거점만 공식 별칭으로 확인한다. 두 대표가 나오면 호출부에서 보류한다. */
    @Query(value = """
            SELECT p.* FROM places p
            WHERE p.active AND p.merged_into_id IS NULL AND p.place_role = 'TRANSIT'
              AND p.region IN (:regions) AND p.latitude IS NOT NULL AND p.longitude IS NOT NULL
              AND EXISTS (SELECT 1 FROM place_fact_claims c WHERE c.place_id = p.id
                  AND c.field = 'venue_identity' AND c.superseded_at IS NULL
                  AND c.source_kind IN ('OFFICIAL','OPEN_DATA','TOURISM')
                  AND lower(c.source_ref) NOT LIKE '%hotpepper.jp%'
                  AND coalesce(c.value->>'stale','false') = 'false'
                  AND coalesce(c.value->>'partial','false') = 'false'
                  AND EXISTS (SELECT 1 FROM jsonb_array_elements_text(
                      CASE WHEN jsonb_typeof(c.value->'aliases') = 'array' THEN c.value->'aliases'
                           ELSE '[]'::jsonb END) alias
                      WHERE place_name_key(alias) = :key))
            ORDER BY p.id LIMIT 2
            """, nativeQuery = true)
    List<Place> findTransitByIdentityAlias(@Param("key") String key, @Param("regions") Collection<String> regions);

    /** 이름 키(또는 한국어 이름 키)가 {@code head}로 시작하고 {@code tail}로 끝나는 행. 역할 없는 행·합쳐진 행 포함은 위와 같다. */
    @Query(value = """
            SELECT * FROM places
            WHERE active AND region IN (:regions) AND (place_role IN (:roles) OR place_role IS NULL)
              AND latitude IS NOT NULL AND longitude IS NOT NULL
              AND (place_name_key(name) LIKE :head || '%' || :tail OR place_name_key(name_ko) LIKE :head || '%' || :tail)
            ORDER BY merged_into_id IS NOT NULL, length(name), id
            LIMIT 50
            """, nativeQuery = true)
    List<Place> findActiveByNameEdges(@Param("head") String head,
                                      @Param("tail") String tail,
                                      @Param("regions") Collection<String> regions,
                                      @Param("roles") Collection<String> roles);

    @Query(value = """
            SELECT * FROM places
            WHERE active AND merged_into_id IS NULL AND place_role = 'LODGING' AND country = :country
              AND latitude BETWEEN :lat - :dy AND :lat + :dy
              AND longitude BETWEEN :lng - :dx AND :lng + :dx
              AND (price_level = 1 OR attributes ->> 'lodgingType' IN ('GUESTHOUSE', 'HOSTEL')
                   OR lower(category) LIKE '%hostel%' OR lower(category) LIKE '%guest%'
                   OR name ~* 'guest ?house|hostel|게스트하우스|호스텔')
            ORDER BY power((latitude - :lat) / :dy, 2) + power((longitude - :lng) / :dx, 2), id
            LIMIT 32
            """, nativeQuery = true)
    List<Place> findBudgetLodgingNear(String country, double lat, double lng, double dy, double dx);

    @Query(value = """
            SELECT * FROM places
            WHERE active AND merged_into_id IS NULL AND place_role = 'LODGING' AND country = :country
              AND latitude BETWEEN :lat - :dy AND :lat + :dy
              AND longitude BETWEEN :lng - :dx AND :lng + :dx
            ORDER BY power((latitude - :lat) / :dy, 2) + power((longitude - :lng) / :dx, 2), id
            LIMIT 16
            """, nativeQuery = true)
    List<Place> findLodgingNearGateway(String country, double lat, double lng, double dy, double dx);

    /**
     * 이름이나 관광공사 공식 메뉴(대표·취급 메뉴)·태그에 음식 이름이 든 식당·카페를 기준 좌표에서 가까운 순으로 찾는다.
     * 큰 도시는 "칼국수"만 수백 곳이라 거리 순서 없이 자르면 동선 근처 식당이 빠진다. 낱말 경계 확인은 호출부가 한다.
     */
    @Query(value = """
            SELECT * FROM places
            WHERE active AND merged_into_id IS NULL AND region IN (:regions) AND place_role IN ('MEAL', 'CAFE')
              AND latitude BETWEEN :lat - :dy AND :lat + :dy
              AND longitude BETWEEN :lng - :dx AND :lng + :dx
              AND (place_name_key(name) LIKE '%' || :word || '%'
                   OR place_name_key(name_ko) LIKE '%' || :word || '%'
                   OR coalesce(attributes -> 'official' ->> 'firstmenu', '') LIKE '%' || :word || '%'
                   OR coalesce(attributes -> 'official' ->> 'treatmenu', '') LIKE '%' || :word || '%'
                   OR array_to_string(tags, ' ') LIKE '%' || :word || '%')
            ORDER BY power(latitude - :lat, 2) + power((longitude - :lng) * 0.82, 2), id
            LIMIT 200
            """, nativeQuery = true)
    List<Place> findMealsByDishNear(@Param("word") String word, @Param("regions") Collection<String> regions,
                                    @Param("lat") double lat, @Param("lng") double lng,
                                    @Param("dy") double dy, @Param("dx") double dx);

    @Query(value = """
            SELECT p.* FROM places p
            WHERE p.active AND p.merged_into_id IS NULL AND p.country = :country
              AND p.region IN (:regions) AND p.place_role = 'MEAL'
              AND p.latitude BETWEEN :lat - :dy AND :lat + :dy
              AND (p.longitude BETWEEN :lng - :dx AND :lng + :dx
                   OR :lng - :dx < -180 AND p.longitude >= :lng - :dx + 360
                   OR :lng + :dx > 180 AND p.longitude <= :lng + :dx - 360)
              AND EXISTS (SELECT 1 FROM unnest(string_to_array(p.category, '>')) AS part(label)
                          WHERE lower(trim(part.label)) = :category)
            ORDER BY power(sin(radians(p.latitude - :lat) / 2), 2)
                   + cos(radians(p.latitude)) * cos(radians(:lat)) * power(sin(radians(p.longitude - :lng) / 2), 2), p.id
            LIMIT 50
            """, nativeQuery = true)
    List<Place> findMealsByCuisineNear(String country, Collection<String> regions, String category,
                                       double lat, double lng, double dy, double dx);

    /** 짧은 음식명은 완전한 태그로만 고른다. 경도 경계 양쪽을 같은 반경으로 검색한다. */
    @Query(value = """
            SELECT * FROM places
            WHERE active AND merged_into_id IS NULL AND region IN (:regions) AND place_role IN ('MEAL', 'CAFE')
              AND latitude BETWEEN :lat - :dy AND :lat + :dy
              AND (longitude BETWEEN :lng - :dx AND :lng + :dx
                   OR :lng - :dx < -180 AND longitude >= :lng - :dx + 360
                   OR :lng + :dx > 180 AND longitude <= :lng + :dx - 360)
              AND EXISTS (SELECT 1 FROM unnest(tags) AS dish(tag) WHERE place_name_key(dish.tag) = :word)
            ORDER BY power(sin(radians(latitude - :lat) / 2), 2)
                   + cos(radians(latitude)) * cos(radians(:lat)) * power(sin(radians(longitude - :lng) / 2), 2), id
            LIMIT 50
            """, nativeQuery = true)
    List<Place> findMealsByExactDishTagNear(String word, Collection<String> regions,
                                           double lat, double lng, double dy, double dx);

    /**
     * 웹에서 모은 메뉴·소개 글에 음식 이름이 든 식당·카페를 기준 좌표에서 가까운 순으로 찾는다. 어느 출처의 글을 근거로
     * 믿을지는 장소 사실을 읽는 쪽이 정하고, 이 조회는 후보만 모은다.
     */
    @Query(value = """
            SELECT p.* FROM places p
            WHERE p.active AND p.merged_into_id IS NULL AND p.region IN (:regions) AND p.place_role IN ('MEAL', 'CAFE')
              AND p.latitude BETWEEN :lat - :dy AND :lat + :dy
              AND p.longitude BETWEEN :lng - :dx AND :lng + :dx
              AND EXISTS (SELECT 1 FROM place_fact_claims c
                          WHERE c.place_id = p.id AND c.superseded_at IS NULL AND c.field IN ('menu', 'description')
                            AND c.source_kind <> 'MODEL' AND c.source_ref NOT LIKE '%hotpepper.jp%'
                            AND (c.value::text LIKE '%' || :word || '%' OR (
                                c.field = 'menu' AND c.source_kind IN ('OFFICIAL', 'TOURISM', 'OPEN_DATA')
                                AND c.value ->> 'stale' IS DISTINCT FROM 'true'
                                AND c.value ->> 'partial' IS DISTINCT FROM 'true'
                                AND c.value ->> 'seasonal' IS DISTINCT FROM 'true'
                                AND EXISTS (SELECT 1 FROM jsonb_array_elements_text(
                                    CASE WHEN jsonb_typeof(c.value -> 'aliases') = 'array'
                                         THEN c.value -> 'aliases' ELSE '[]'::jsonb END) AS a(name)
                                    WHERE place_name_key(a.name) = :word))))
            ORDER BY power(p.latitude - :lat, 2) + power((p.longitude - :lng) * 0.82, 2), p.id
            LIMIT 50
            """, nativeQuery = true)
    List<Place> findMealsByDishClaimNear(@Param("word") String word, @Param("regions") Collection<String> regions,
                                         @Param("lat") double lat, @Param("lng") double lng,
                                         @Param("dy") double dy, @Param("dx") double dx);

    /** 같은 좌표에 있어도 소속 근거가 있는 독립 식당만 시설 내부 식사에 사용한다. */
    @Query(value = """
            SELECT p.* FROM places p
            WHERE p.active AND p.merged_into_id IS NULL AND p.place_role IN ('MEAL', 'CAFE')
              AND EXISTS (SELECT 1 FROM place_fact_claims c
                          WHERE c.place_id = p.id AND c.field = 'venue_membership' AND c.superseded_at IS NULL
                            AND c.source_kind IN ('OFFICIAL', 'TOURISM', 'OPEN_DATA')
                            AND c.source_ref NOT ILIKE '%hotpepper.jp%'
                            AND c.value ->> 'stale' IS DISTINCT FROM 'true'
                            AND c.value ->> 'partial' IS DISTINCT FROM 'true'
                            AND c.value ->> 'relation' = 'inside'
                            AND c.value ->> 'parent_place_id' = CAST(:parentId AS text)
                            AND (:visitingParent OR c.value ->> 'requires_park_admission' = 'false'))
            ORDER BY p.id LIMIT 24
            """, nativeQuery = true)
    List<Place> findDiningInside(@Param("parentId") Long parentId, @Param("visitingParent") boolean visitingParent);

    /**
     * 같은 곳으로 보는 장소 행의 대표 id. 같은 곳으로 합쳐진 행(SAME)·같은 위키데이터 항목·같은 Foursquare id를 따라가고,
     * 합쳐진 행은 대표 행 id로 바꾼다. 딸린 일부(PART)는 다른 곳이라 넣지 않는다.
     */
    @Query(value = """
            WITH q AS (
                SELECT CASE WHEN merge_relation = 'SAME' AND merged_into_id IS NOT NULL THEN merged_into_id ELSE id END AS rep
                FROM places WHERE id = :id),
            ids AS (
                SELECT p.wikidata_id, p.fsq_place_id FROM places p, q WHERE p.id = :id OR p.id = q.rep)
            SELECT DISTINCT CASE WHEN p.merge_relation = 'SAME' AND p.merged_into_id IS NOT NULL
                                 THEN p.merged_into_id ELSE p.id END
            FROM places p, q
            WHERE p.active
              AND (p.id = q.rep
                   OR (p.merged_into_id = q.rep AND p.merge_relation = 'SAME')
                   OR (p.merge_relation IS DISTINCT FROM 'PART'
                       AND (p.wikidata_id IN (SELECT wikidata_id FROM ids WHERE wikidata_id IS NOT NULL)
                            OR p.fsq_place_id IN (SELECT fsq_place_id FROM ids WHERE fsq_place_id IS NOT NULL))))
            ORDER BY 1
            LIMIT 20
            """, nativeQuery = true)
    List<Long> findSamePlaceIds(@Param("id") Long id);

    String NEAR_DISTANCE = """
            (power(sin(radians(p.latitude - :lat) / 2.0), 2)
             + cos(radians(:lat)) * cos(radians(p.latitude)) * power(sin(radians(p.longitude - :lng) / 2.0), 2))
            """;

    /** 일정에 넣을 후보는 요청 이름의 일치도를 지키고 같은 등급 안에서 그날 동선에 가까운 순으로 반환한다. */
    @Query("SELECT p FROM Place p WHERE " + KEYWORD_MATCH + " AND p.mergedIntoId IS NULL"
            + " AND (p.placeRole IS NULL OR p.placeRole NOT IN ('LODGING', 'TRANSIT'))"
            + " AND NOT (p.latitude = 0 AND p.longitude = 0)"
            + " AND p.latitude BETWEEN :minLat AND :maxLat"
            + " AND (p.longitude BETWEEN :minLng AND :maxLng"
            + " OR (:minLng > :maxLng AND (p.longitude >= :minLng OR p.longitude <= :maxLng)))"
            + " AND " + NEAR_DISTANCE + " <= :maxDistance " + KEYWORD_RELEVANCE + NEAR_DISTANCE + ", " + KEYWORD_TIEBREAK)
    List<Place> searchByKeywordWithin(String keyword, String exact, String compact,
                                      double lat, double lng, double minLat, double maxLat, double minLng, double maxLng,
                                      double maxDistance, Pageable pageable);

    @Query("""
            SELECT p FROM Place old, Place p
            WHERE old.id = :id AND old.active = false AND old.mergeRelation = 'SAME'
              AND old.mergedIntoId = p.id AND p.active = true AND p.mergedIntoId IS NULL
              AND (p.placeRole IS NULL OR p.placeRole <> 'NOT_VISITABLE')
            """)
    Optional<Place> findSearchRepresentative(@Param("id") long id);

    @Query("SELECT COUNT(k) > 0 FROM PlaceSearchRegion k WHERE k.placeId = :id AND k.region IN :regions")
    boolean hasSearchRegion(@Param("id") long id, @Param("regions") Collection<String> regions);

    @Query("SELECT h FROM PlaceQualityHold h WHERE h.placeId = :id")
    Optional<PlaceQualityHold> findQualityHold(@Param("id") long id);

    /** {@link #searchByKeyword}와 같은 조건·순서를 여행지 지역 안에서만 쓴다. */
    @Query("SELECT p FROM Place p WHERE " + KEYWORD_MATCH
            + " AND p.id IN (SELECT b.id FROM Place b WHERE b.region IN :regions UNION ALL SELECT k.placeId FROM PlaceSearchRegion k WHERE k.region IN :regions) " + KEYWORD_RANK)
    List<Place> searchByKeywordInRegions(@Param("keyword") String keyword,
                                         @Param("exact") String exact,
                                         @Param("compact") String compact,
                                         @Param("regions") Collection<String> regions,
                                         Pageable pageable);

    @Query("""
            SELECT p FROM Place p
            WHERE p.active = true AND p.mergedIntoId IS NULL AND (6371 * acos(
                cos(radians(:lat)) * cos(radians(p.latitude)) *
                cos(radians(p.longitude) - radians(:lng)) +
                sin(radians(:lat)) * sin(radians(p.latitude))
            )) <= :radiusKm
            """)
    Page<Place> searchByRadius(
            @Param("lat") double lat,
            @Param("lng") double lng,
            @Param("radiusKm") double radiusKm,
            Pageable pageable
    );


    /** 보여 줄 사진 [url, credit, license, page_url]. 순서는 웹 사실 배치({@code PlaceWebFactJob})가 정한다. */
    @Query(value = """
            SELECT url, credit, license, page_url FROM place_images
            WHERE place_id = :placeId AND display_rank IS NOT NULL AND status = 'OK'
              AND usage = 'SERVE' AND license IS NOT NULL AND url LIKE 'https://%'
            ORDER BY display_rank, id LIMIT 6
            """, nativeQuery = true)
    List<Object[]> findShownImages(@Param("placeId") Long placeId);

    boolean existsBySourceAndRegionAndName(String source, String region, String name);

    /** 여행지 장소 가운데 주소에 이 낱말이 든 장소 수. 배로만 가는 섬 토큰이 지역 이름인지 가릴 때 쓴다. */
    @Query("SELECT count(p) FROM Place p WHERE p.region IN :regions AND p.active = true AND p.mergedIntoId IS NULL"
            + " AND p.address LIKE CONCAT('%', :token, '%')")
    long countActiveByRegionsAndAddressContaining(@Param("regions") Collection<String> regions,
                                                  @Param("token") String token);

    @Query("SELECT count(p) FROM Place p WHERE p.region IN :regions AND p.active = true AND p.mergedIntoId IS NULL")
    long countActiveByRegions(@Param("regions") Collection<String> regions);

    /** 역할마다 생성에 쓸 수 있는 장소 수. 여행지에 장소가 적재되어 있는지 생성 전에 본다. */
    @Query(value = """
            SELECT place_role, count(*) FROM places
            WHERE active AND merged_into_id IS NULL AND region IN (:regions)
              AND latitude IS NOT NULL AND longitude IS NOT NULL AND place_role IS NOT NULL
            GROUP BY place_role
            """, nativeQuery = true)
    List<Object[]> countRolesByRegions(@Param("regions") Collection<String> regions);

    @Query(value = """
            SELECT place_role, count(*) FROM places
            WHERE active AND merged_into_id IS NULL AND country = :country AND region IN (:regions)
              AND latitude IS NOT NULL AND longitude IS NOT NULL AND place_role IS NOT NULL
            GROUP BY place_role
            """, nativeQuery = true)
    List<Object[]> countRolesByCountryAndRegions(@Param("country") String country,
                                                 @Param("regions") Collection<String> regions);

    /** 해외 여행지 관문(공항·역). 배치가 destinations.json gateways로 넣는다. */
    @Query("SELECT p FROM Place p WHERE p.region IN :regions AND p.source = 'gateway' AND p.active = true"
            + " AND p.mergedIntoId IS NULL ORDER BY p.id")
    List<Place> findGatewaysByRegions(@Param("regions") List<String> regions);

    /**
     * 숙소 후보 보완용. region 목록 내 Lodging 카테고리 장소를 평점 순으로 준다. 호텔 부대시설은
     * {@code CandidatePolicy.isCertainlyNotVisitable}과 같은 기준으로 뺀다(보강이 LODGING 역할을 붙인 행도 있다).
     */
    @Query("""
            SELECT p FROM Place p
            WHERE p.region IN :regions
              AND LOWER(p.category) LIKE '%lodging%'
              AND LOWER(p.category) NOT LIKE '%> hotel pool'
              AND LOWER(p.category) NOT LIKE '%> hotel gym'
              AND (p.placeRole IS NULL OR p.placeRole <> 'NOT_VISITABLE')
              AND p.active = true
              AND p.mergedIntoId IS NULL
            ORDER BY p.rating DESC NULLS LAST, p.id
            """)
    List<Place> findTopAccommodationsByRegions(@Param("regions") List<String> regions, Pageable pageable);

    String NO_PENDING_PROVIDER = " AND NOT EXISTS (SELECT d.placeId FROM PlaceEnrichDispatch d"
            + " WHERE d.placeId = p.id AND d.providerStage IS NOT NULL)";

    @Query("SELECT p FROM Place p WHERE p.embedding IS NULL AND p.active = true" + NO_PENDING_PROVIDER
            + " AND (p.placeRole IS NULL OR p.placeRole <> 'NOT_VISITABLE')")
    Page<Place> findByEmbeddingIsNullAndActiveTrue(Pageable pageable);

    @Query("SELECT p FROM Place p WHERE p.embedding IS NULL AND p.active = true AND p.region IN :regions" + NO_PENDING_PROVIDER
            + " AND (p.placeRole IS NULL OR p.placeRole <> 'NOT_VISITABLE')")
    Page<Place> findByEmbeddingIsNullAndActiveTrueAndRegionIn(@Param("regions") List<String> regions,
                                                             Pageable pageable);


    @Query("SELECT p FROM Place p WHERE p.embedding IS NULL AND p.active = true AND p.country = :country"
            + NO_PENDING_PROVIDER + " AND (p.placeRole IS NULL OR p.placeRole <> 'NOT_VISITABLE') ORDER BY p.id")
    Page<Place> findEmbeddingTargetsByCountry(@Param("country") String country, Pageable pageable);

    /**
     * 지역별 좌표 경계 상자(bbox)를 <b>백분위수</b>로 계산한다. Wikidata SPARQL 질의 범위용.
     *
     * <p>좌표가 오염된 행이 섞여 있어 min/max를 쓰면 서울 위도 하한이 동남아까지 내려가므로 2~98% 구간으로 자른다.
     *
     * @return {@code [region, minLat, minLon, maxLat, maxLon, placeCount]} 행 목록
     */
    @Query(value = """
            SELECT region,
                   percentile_cont(0.02) WITHIN GROUP (ORDER BY latitude)  AS min_lat,
                   percentile_cont(0.02) WITHIN GROUP (ORDER BY longitude) AS min_lon,
                   percentile_cont(0.98) WITHIN GROUP (ORDER BY latitude)  AS max_lat,
                   percentile_cont(0.98) WITHIN GROUP (ORDER BY longitude) AS max_lon,
                   count(*) AS place_count
            FROM places
            WHERE active = true
              AND latitude IS NOT NULL AND longitude IS NOT NULL
              AND NOT (latitude = 0 AND longitude = 0)
            GROUP BY region
            HAVING count(*) >= :minPlaces
            ORDER BY count(*) DESC
            """, nativeQuery = true)
    List<Object[]> findRegionBoundingBoxes(@Param("minPlaces") int minPlaces);

    /**
     * Wikidata 매칭 후보: 지역의 좌표 있는 활성 장소. 행: (id, name, latitude, longitude, category, source).
     *
     * <p>엔티티에는 임베딩이 실려 있어 통째로 올리면 서울만 수백 MB라 컬럼만 읽는다.
     */
    @Query(value = """
            SELECT id, name, latitude, longitude, category, source
            FROM places
            WHERE active = true
              AND region = :region
              AND latitude IS NOT NULL AND longitude IS NOT NULL
            """, nativeQuery = true)
    List<Object[]> findWikidataCandidates(@Param("region") String region);

    /**
     * 지역 전체를 "항목 없음"(sitelinks 0)으로 덮는다. 직후에 매칭된 장소만 다시 쓰므로
     * 호출부가 같은 트랜잭션으로 묶는다. 매칭 실패도 시각을 찍어야 미조회(NULL)와 구분된다.
     */
    @Modifying
    @Query(value = """
            UPDATE places
               SET wikidata_id = NULL, wikidata_sitelinks = 0, wikidata_matched_at = now()
             WHERE active = true
               AND region = :region
               AND latitude IS NOT NULL AND longitude IS NOT NULL
            """, nativeQuery = true)
    int resetWikidataForRegion(@Param("region") String region);

    /** 같은 Wikidata 항목의 출처별 행. 언어판 조건은 부분 인덱스 idx_places_region_sitelinks를 타게 한다. */
    @Query("""
            SELECT p FROM Place p
             WHERE p.active = true AND p.wikidataSitelinks > 0
               AND p.region IN :regions AND p.wikidataId IN :qids
            """)
    List<Place> findActiveByWikidataIds(@Param("qids") Collection<String> qids,
                                        @Param("regions") Collection<String> regions);

    /**
     * 이미 DB에 있는 Wikidata 항목 id(활성·비활성 모두). 명소 적재의 재실행 중복 방지용.
     * 인기도 매칭이 지역을 다시 계산하며 wikidata_id를 비울 수 있어, 명소 적재 행은 출처 URL의 id도 본다.
     */
    @Query(value = """
            SELECT wikidata_id FROM places WHERE wikidata_id IS NOT NULL
            UNION
            SELECT substring(source_url FROM 'Q[0-9]+$') FROM places
             WHERE source = 'wikidata' AND source_url ~ 'Q[0-9]+$'
            """, nativeQuery = true)
    List<String> findAllWikidataIds();

    /**
     * 해외 명소 적재가 "이미 있다"고 볼 Wikidata 항목 id. 활성 행의 wikidata_id와 명소 적재 행(상태 무관)의 출처 id다.
     * 비활성 FSQ 행의 wikidata_id까지 보면 그 행이 추출에서 빠진 뒤로 명소가 다시 들어오지 못한다.
     */
    @Query(value = """
            SELECT wikidata_id FROM places WHERE wikidata_id IS NOT NULL AND active = true
            UNION
            SELECT substring(source_url FROM 'Q[0-9]+$') FROM places
             WHERE source = 'wikidata' AND source_url ~ 'Q[0-9]+$'
            """, nativeQuery = true)
    List<String> findKnownLandmarkQids();

    /**
     * 비어 있는 한국어 표시 이름을 Wikidata 한국어 라벨로 채운다. 라벨이 정식명("로쿠온지")인 곳이 있어
     * 보강·보정표가 이미 정한 이름은 덮지 않는다. 보강이 끝난 행은 임베딩을 다시 만든다. 보강 전인 행은 보강 결과를
     * 반영할 때 다시 만들어지므로 그때까지 검색에 남겨 둔다.
     */
    @Modifying
    @Query(value = """
            UPDATE places SET name_ko = :nameKo,
                   embedding = CASE WHEN enriched_at IS NOT NULL THEN NULL ELSE embedding END
             WHERE id = :id AND name_ko IS NULL
            """, nativeQuery = true)
    int fillNameKo(@Param("id") long id, @Param("nameKo") String nameKo);

    /**
     * 해외 Wikidata 명소 행의 이름·여행지를 지금 규칙(현지 라벨, 가장 가까운 여행지)에 맞추고 비어 있는
     * 한국어 이름을 채운다({@link #fillNameKo}와 같은 이유로 덮지 않는다). 주소가 적재 때 만든 "이름, 지역" 꼴이면
     * 같이 바꾼다(SET의 name·region은 바꾸기 전 값이다). 임베딩은 이름·지역이 바뀔 때와, 보강이 끝난 행에
     * name_ko가 새로 채워질 때만 지운다({@link #fillNameKo}와 같은 규칙). 지우면 다음 임베딩 단계까지 검색 후보에서 빠진다.
     *
     * @return 바뀐 행 수(이미 같으면 0)
     */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE places
               SET name = :name, name_ko = COALESCE(name_ko, CAST(:nameKo AS varchar)), region = :region,
                   address = CASE WHEN address = name || ', ' || region THEN :name || ', ' || :region ELSE address END,
                   embedding = CASE WHEN name <> :name OR region IS DISTINCT FROM :region
                                         OR (name_ko IS NULL AND CAST(:nameKo AS varchar) IS NOT NULL
                                             AND enriched_at IS NOT NULL)
                                    THEN NULL ELSE embedding END
             WHERE source = 'wikidata' AND source_url = :sourceUrl
               AND (name <> :name OR region IS DISTINCT FROM :region
                    OR (name_ko IS NULL AND CAST(:nameKo AS varchar) IS NOT NULL))
            """, nativeQuery = true)
    int refreshWikidataLandmark(@Param("sourceUrl") String sourceUrl, @Param("name") String name,
                                @Param("nameKo") String nameKo, @Param("region") String region);

    @Modifying
    @Query(value = """
            UPDATE places
               SET wikidata_id = :wikidataId, wikidata_sitelinks = :sitelinks, wikidata_matched_at = now()
             WHERE id = :id
            """, nativeQuery = true)
    int updateWikidataMatch(@Param("id") long id, @Param("wikidataId") String wikidataId,
                            @Param("sitelinks") int sitelinks);

    /** 보강 응답이 이만큼 실패한 행은 배치와 승격 장소 즉시 보강 모두 다시 묻지 않는다. */
    int MAX_ENRICH_ATTEMPTS = 3;

    /**
     * 보강 대상: 미보강(enriched_at IS NULL)·활성. BatchEnrichScheduler가 첫 페이지만 반복 조회한다.
     * 카테고리만으로 비방문(NOT_VISITABLE)이 확정된 곳은 보강해도 일정에 안 나오므로 뺀다.
     * Wikidata 매칭을 아직 거치지 않은 행도 뺀다. 인기도 없이 보강하면 유명 식당이 설명 없이 보강 완료로 남는다.
     * 응답이 3번 실패한 행(enrich_attempts)도 뺀다. 매 실행 같은 행을 다시 사는 비용만 든다.
     *
     * <p><b>순서</b>: 유명한 곳(Wikidata sitelinks) → 식당·카페가 아닌 곳 → 이름 → id. 보강은 하루 가까이 걸릴 수
     * 있어서, 중간에 끊겨도 일정에 자주 나오는 곳은 끝나 있게 한다. 이름 순은 체인 지점처럼 요청이 같은 장소를 한 페이지에
     * 모아 요청 하나로 묻게 한다.
     *
     * <p><b>excludedIds</b>: 이번 실행에서 이미 실패한 장소. 메모리에서 거르면 실패가 한 페이지를 넘을 때
     * 남은 장소를 두고 끝나므로 쿼리에서 뺀다. 빈 컬렉션은 호출부가 -1 하나로 바꿔 넘긴다.
     *
     * @param categoryPrefix 카테고리 접두어(예: "Dining and Drinking"). 빈 문자열이면 전체다
     */
    /** v1 보강 대상 조건. 대상 조회와 견적이 같은 조건을 쓰도록 여기 한 곳에 둔다. */
    String ENRICH_TARGETS = " p.enrichedAt IS NULL AND p.active = true" + NO_PENDING_PROVIDER
            + " AND p.wikidataMatchedAt IS NOT NULL"
            + " AND p.enrichAttempts < " + MAX_ENRICH_ATTEMPTS
            + " AND (p.placeRole IS NULL OR p.placeRole <> 'NOT_VISITABLE')"
            + " AND (:categoryPrefix = '' OR p.category LIKE CONCAT(:categoryPrefix, '%')) ";

    String ENRICH_TARGET_ORDER = """
            ORDER BY COALESCE(p.wikidataSitelinks, 0) DESC,
                     CASE WHEN p.category LIKE 'Dining and Drinking%' THEN 1 ELSE 0 END,
                     p.name, p.id
            """;

    @Query("SELECT p FROM Place p WHERE " + ENRICH_TARGETS + " AND p.id NOT IN :excludedIds " + ENRICH_TARGET_ORDER)
    List<Place> findEnrichTargets(@Param("categoryPrefix") String categoryPrefix,
                                  @Param("excludedIds") Collection<Long> excludedIds, Pageable pageable);

    /** 식당 프롬프트 대상(DiningEnrichment.isDiningVenue와 같은 판정: 식음료이되 야시장이 아님)이면 1. */
    String DINING_VENUE_FLAG = "CASE WHEN LOWER(p.category) LIKE 'dining and drinking%' "
            + "AND LOWER(p.category) NOT LIKE '%night market%' THEN 1 ELSE 0 END";

    /**
     * v1 보강 대상 수. 실행 전 견적에 쓴다. 행: [국가(없으면 빈 문자열), 식당 프롬프트 대상이면 1, 건수].
     * allRegions가 true면 지역 조건을 끈다.
     */
    @Query("SELECT COALESCE(p.country, ''), " + DINING_VENUE_FLAG + ", COUNT(p) FROM Place p WHERE " + ENRICH_TARGETS
            + " AND (:allRegions = true OR p.region IN :regions) GROUP BY COALESCE(p.country, ''), " + DINING_VENUE_FLAG)
    List<Object[]> countEnrichTargetsByKind(@Param("allRegions") boolean allRegions,
                                           @Param("regions") List<String> regions,
                                           @Param("categoryPrefix") String categoryPrefix);

    /** 그 나라 활성 장소의 지역. 보강 국가 범위를 지역 범위로 바꿀 때 쓴다(공급처·적재 경로와 무관하게 DB에 있는 지역). */
    @Query(value = "SELECT DISTINCT region FROM places WHERE active AND region IS NOT NULL AND country IN (:countries)",
            nativeQuery = true)
    List<String> findActiveRegionsInCountries(@Param("countries") Collection<String> countries);

    /** Wikidata 매칭을 기다리느라 {@link #findEnrichTargets}에서 빠진 행 수. */
    @Query(value = """
            SELECT count(*) FROM places
            WHERE enriched_at IS NULL AND active = true AND wikidata_matched_at IS NULL
              AND (place_role IS NULL OR place_role <> 'NOT_VISITABLE')
            """, nativeQuery = true)
    long countEnrichWaitingForWikidata();

    /**
     * 보강 컬럼만 쓴다. 엔티티째 저장하면 결과를 기다린 동안(최대 하루) 바뀐 컬럼을 그때 읽은 값으로 되돌린다.
     * 배열은 chr(31)로 이은 문자열로 받고, name_ko는 비어 있을 때만 채운다(Wikidata 라벨·보정표 우선).
     * 주재료는 옛 태그·설명을 보고 받은 답이라 지운다.
     * 이미 보강된 행과 요청 뒤 이름·카테고리·지역·국가가 바뀐 행은 쓰지 않는다. 쓰면 옛 결과가 새 입력의 지문을 달고 남아
     * 무효화 작업이 다시 잡지 못한다. 웹에서 확인한 입장료(admission_fee_source)는 모델 추정으로 덮지 않는다.
     *
     * @return 바뀐 행 수(그사이 보강됐거나 입력이 바뀌었으면 0)
     */
    String WRITE_ENRICHMENT_COLUMNS = """
            UPDATE places SET
                tags = string_to_array(CAST(:tags AS text), chr(31)),
                description = CAST(:description AS text),
                recommended_time_slots = string_to_array(CAST(:slots AS text), chr(31)),
                recommended_duration_minutes = CAST(:duration AS integer),
                admission_fee = CASE WHEN admission_fee_source IS NULL THEN CAST(:fee AS integer) ELSE admission_fee END,
                admission_fee_local = CASE WHEN admission_fee_source IS NULL THEN CAST(:feeLocal AS integer)
                                           ELSE admission_fee_local END,
                admission_currency = CASE WHEN admission_fee_source IS NULL THEN CAST(:currency AS varchar)
                                          ELSE admission_currency END,
                place_role = CAST(:role AS varchar),
                cuisine = CAST(:cuisine AS varchar),
                name_ko = COALESCE(name_ko, CAST(:nameKo AS varchar)),
                traveler_fame = COALESCE(CAST(:fame AS smallint), traveler_fame),
                enriched_at = CAST(:enrichedAt AS timestamptz),
                enrich_input_fp = CAST(:inputFp AS varchar),
                attributes = attributes - 'ingredients',
                description_rewrite_attempts = 0,
                updated_at = now()
             WHERE id = :id AND enriched_at IS NULL
               AND name = :name AND category = :category
               AND region IS NOT DISTINCT FROM CAST(:region AS varchar)
               AND country IS NOT DISTINCT FROM CAST(:country AS varchar)
            """;

    @Modifying
    @Transactional
    @Query(value = WRITE_ENRICHMENT_COLUMNS, nativeQuery = true)
    int writeEnrichmentColumns(@Param("id") long id, @Param("tags") String tags,
                               @Param("description") String description, @Param("slots") String slots,
                               @Param("duration") Integer duration, @Param("fee") Integer fee,
                               @Param("feeLocal") Integer feeLocal, @Param("currency") String currency,
                               @Param("role") String role, @Param("cuisine") String cuisine,
                               @Param("nameKo") String nameKo, @Param("fame") Short fame,
                               @Param("enrichedAt") OffsetDateTime enrichedAt, @Param("inputFp") String inputFp,
                               @Param("name") String name, @Param("category") String category,
                               @Param("region") String region, @Param("country") String country);

    boolean existsByTourapiContentId(String tourapiContentId);

    String ARRAY_SEPARATOR = "\u001f";

    /** 보강 입력 지문도 함께 남겨 이름·카테고리가 바뀌면 PlaceInvalidationJob이 다시 묻게 한다. */
    default int writeEnrichment(Place p) {
        return writeEnrichmentColumns(p.getId(), joinArray(p.getTags()), p.getDescription(),
                joinArray(p.getRecommendedTimeSlots()), p.getRecommendedDurationMinutes(), p.getAdmissionFee(),
                p.getAdmissionFeeLocal(), p.getAdmissionCurrency(), p.getPlaceRole(), p.getCuisine(), p.getNameKo(),
                p.getTravelerFame(), p.getEnrichedAt(),
                PlaceFingerprints.enrichInput(p.getName(), p.getCategory(), p.getRegion(), p.getCountry()),
                p.getName(), p.getCategory(), p.getRegion(), p.getCountry());
    }

    /**
     * 임베딩을 만든 텍스트의 지문. ids와 fingerprints는 같은 순서로 쉼표로 이은 값이다(지문은 16진수라 쉼표가 없다).
     */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE places p SET embedding_text_fp = v.fp
            FROM unnest(CAST(string_to_array(:ids, ',') AS bigint[]), string_to_array(:fingerprints, ',')) AS v(id, fp)
            WHERE p.id = v.id
            """, nativeQuery = true)
    int stampEmbeddingTextFingerprints(@Param("ids") String ids, @Param("fingerprints") String fingerprints);

    static String joinArray(List<String> values) {
        return values == null ? null : String.join(ARRAY_SEPARATOR, values);
    }

    /** 보강 응답이 {@link #MAX_ENRICH_ATTEMPTS}번 실패해 대상에서 빠진 활성 미보강 행 수. */
    @Query(value = "SELECT count(*) FROM places WHERE active = true AND enriched_at IS NULL AND enrich_attempts >= "
            + MAX_ENRICH_ATTEMPTS, nativeQuery = true)
    long countEnrichExhausted();

    @Query(value = "SELECT count(*) FROM places WHERE active AND description_rewrite_attempts >= 3", nativeQuery = true)
    long countDescriptionRewriteExhausted();

    @Modifying
    @Transactional
    @Query(value = "UPDATE places SET description_rewrite_attempts = description_rewrite_attempts + 1 WHERE id IN (:ids)",
            nativeQuery = true)
    int incrementDescriptionRewriteAttempts(@Param("ids") Collection<Long> ids);

    /** 장소 탓인 보강 실패만 센다(BatchEnrichScheduler.applyResults). */
    @Modifying
    @Transactional
    @Query(value = "UPDATE places SET enrich_attempts = enrich_attempts + 1 WHERE id IN (:ids)", nativeQuery = true)
    int incrementEnrichAttempts(@Param("ids") Collection<Long> ids);

    /**
     * 보정표 한국어 이름(QID 기준). 바뀐 행은 임베딩을 다시 만든다(임베딩 텍스트에 name_ko가 들어간다).
     * 식음료 행은 뺀다. 체인 항목은 지점명을 뗀 이름으로 여러 지점에 붙어 있어 지점 이름이 모두 같아진다.
     */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE places SET name_ko = :nameKo, embedding = NULL
             WHERE (wikidata_id = :qid OR (source = 'wikidata' AND source_url = 'https://www.wikidata.org/wiki/' || :qid))
               AND category NOT LIKE 'Dining and Drinking%'
               AND name_ko IS DISTINCT FROM :nameKo
            """, nativeQuery = true)
    int overrideNameKoByQid(@Param("qid") String qid, @Param("nameKo") String nameKo);

    /** 보정표 한국어 이름(국가·원문 이름 기준). Wikidata에 연결되지 않은 장소용. */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE places SET name_ko = :nameKo, embedding = NULL
             WHERE country = :country AND name = :name AND name_ko IS DISTINCT FROM :nameKo
            """, nativeQuery = true)
    int overrideNameKoByName(@Param("country") String country, @Param("name") String name,
                             @Param("nameKo") String nameKo);

    /**
     * 역할 미확정 활성 장소의 (id, name, category)를 id 순으로 준다. {@code PlaceRoleBackfillJob}이 keyset 페이지로 읽는다.
     * 엔티티로 읽으면 임베딩 컬럼까지 실려 매 실행 수 GB를 읽는다.
     */
    @Query(value = """
            SELECT id, name, category FROM places
            WHERE active = true AND place_role IS NULL AND id > :afterId
            ORDER BY id
            LIMIT :limit
            """, nativeQuery = true)
    List<Object[]> findRoleBackfillTargets(@Param("afterId") long afterId, @Param("limit") int limit);

    /** 카테고리로 비방문이 확정된 장소에 역할을 기록한다. 보강이 이미 역할을 정한 행은 건드리지 않는다. */
    @Modifying
    @Transactional
    @Query(value = "UPDATE places SET place_role = 'NOT_VISITABLE' WHERE id IN (:ids) AND place_role IS NULL",
            nativeQuery = true)
    int markNotVisitable(@Param("ids") List<Long> ids);

    /** TourAPI 시딩 중복 방지. 같은 지역에 같은 이름의 장소가 이미 있으면 삽입하지 않는다. */
    boolean existsByNameAndRegion(String name, String region);

    /** 같은 지역·같은 이름·같은 대분류(카테고리 첫 단계)인 장소가 있는지. TourAPI 중복 판정용. */
    boolean existsByNameAndRegionAndCategoryStartingWith(String name, String region, String categoryPrefix);

    /**
     * 총칭 "Restaurant"로 적재된 TourAPI 음식점의 업종 카테고리를 갱신한다. category가 임베딩 텍스트에
     * 들어가므로 임베딩을 비워 다음 배치가 다시 만들게 한다. 보강 결과(태그·역할·음식 종류)도 옛 업종
     * 기준이라 함께 비운다(주재료 포함). 안 비우면 베이커리로 바뀐 행에 "식당" 태그가 남아 식사도 카페도 아닌 상태가 된다.
     * 배치 호출이라 트랜잭션이 필요하다.
     *
     * @return 고친 행 수
     */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE places
            SET category = :category, embedding = NULL, enriched_at = NULL, place_role = NULL, cuisine = NULL,
                attributes = attributes - 'ingredients', updated_at = now()
            WHERE name = :name AND region = :region AND source = 'tourapi'
              AND category = 'Dining and Drinking > Restaurant'
            """, nativeQuery = true)
    int refineGenericTourApiDiningCategory(@Param("name") String name, @Param("region") String region,
                                           @Param("category") String category);

    /**
     * 좌표가 깨진 TourAPI 행((0,0) 또는 좌표 변환 오류로 생긴 남중국해 고정점)을 정상 좌표로 고치고 되살린다.
     *
     * <p>V40이 이 행들을 비활성화했는데, 시더는 같은 이름이 있으면 새로 넣지 않으므로 여기서 고치지
     * 않으면 영영 빠진다. 호출부(배치)에 트랜잭션이 없어 {@code @Transactional}이 빠지면
     * TransactionRequiredException이 난다. 새 좌표의 유효성은 호출부(TourApiSeeder.toPlace)가 보장한다.
     *
     * @return 고친 행 수
     */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE places
            SET latitude = :lat, longitude = :lng, active = true, deactivated_at = NULL, deactivated_reason = NULL,
                updated_at = now()
            WHERE name = :name AND region = :region AND source = 'tourapi'
              AND ((latitude = 0 AND longitude = 0)
                   OR (abs(latitude - 19.694) < 0.01 AND abs(longitude - 117.993) < 0.01))
            """, nativeQuery = true)
    int repairBrokenTourApiCoordinates(@Param("name") String name, @Param("region") String region,
                                       @Param("lat") java.math.BigDecimal lat,
                                       @Param("lng") java.math.BigDecimal lng);

    /**
     * TourAPI 이미지 백필 대상: 같은 지역·같은 이름이면서 <b>이미지가 비어 있는</b> 활성 행.
     * 시더는 중복을 건너뛰기만 해서 Google 데이터 삭제로 비워진 {@code image_url}은 여기서만 채워진다.
     */
    @Query("""
            SELECT p FROM Place p
            WHERE p.name = :name AND p.region = :region
              AND p.active = true AND p.imageUrl IS NULL
            """)
    List<Place> findImagelessByNameAndRegion(@Param("name") String name, @Param("region") String region);

    /** 위키미디어 공용 사진을 찾아볼 행. */
    interface ImageTarget {
        Long getId();

        String getWikidataId();
    }

    /** 사진이 없고 Wikidata 항목이 있는 활성 방문지. 유명한 곳이 먼저다. */
    @Query("""
            SELECT p.id AS id, p.wikidataId AS wikidataId FROM Place p
            WHERE p.active = true AND p.wikidataId IS NOT NULL AND p.imageUrl IS NULL
              AND (p.placeRole IS NULL OR p.placeRole <> 'NOT_VISITABLE')
            ORDER BY p.wikidataSitelinks DESC NULLS LAST, p.id
            """)
    List<ImageTarget> findCommonsImageTargets();

    /** 사진이 그사이 채워진 행(TourAPI)이나 항목이 바뀐 행은 쓰지 않는다. */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE places
               SET image_url = :imageUrl, image_credit = :credit, image_license = :license,
                   image_source_url = :sourceUrl, image_wikidata_id = :wikidataId
             WHERE id = :id AND image_url IS NULL AND wikidata_id = :wikidataId
               AND NOT EXISTS (SELECT 1 FROM place_images i WHERE i.place_id=:id AND i.url=:imageUrl
                               AND i.status IN ('BROKEN','ROBOTS','NOT_IMAGE','TOO_SMALL','STALE'))
            """, nativeQuery = true)
    int updateAttributedImage(@Param("id") long id, @Param("imageUrl") String imageUrl,
                              @Param("credit") String credit, @Param("license") String license,
                              @Param("sourceUrl") String sourceUrl, @Param("wikidataId") String wikidataId);

    /** {@link #clearStaleCommonsImages}가 지울 행 수. */
    @Query(value = """
            SELECT count(*) FROM places
             WHERE image_wikidata_id IS NOT NULL AND image_wikidata_id IS DISTINCT FROM wikidata_id
            """, nativeQuery = true)
    long countStaleCommonsImages();

    @Query(value = "SELECT count(*) FROM places WHERE image_wikidata_id IS NOT NULL", nativeQuery = true)
    long countCommonsImages();

    /** 다른 항목의 사진이 남으면 이 장소에 다른 곳의 사진과 저작자를 보여 준다. */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE places
               SET image_url = NULL, image_credit = NULL, image_license = NULL, image_source_url = NULL,
                   image_wikidata_id = NULL
             WHERE image_wikidata_id IS NOT NULL AND image_wikidata_id IS DISTINCT FROM wikidata_id
            """, nativeQuery = true)
    int clearStaleCommonsImages();

    /** 일정 표지 대체 후보: 그 지역에서 사진이 있는 가장 유명한 관광지. */
    @Query("""
            SELECT p FROM Place p
            WHERE p.active = true AND p.region = :region AND p.imageUrl IS NOT NULL AND p.mergedIntoId IS NULL
              AND (p.category LIKE 'Landmarks%' OR p.category LIKE 'Arts and Entertainment%')
            ORDER BY p.wikidataSitelinks DESC NULLS LAST, p.id
            """)
    List<Place> findCoverCandidates(@Param("region") String region, Pageable pageable);

    /**
     * 이미지가 없는 관광지. TourAPI 키워드 백필 대상이다.
     *
     * <p>TourAPI가 일부 레코드의 {@code areacode}를 빈 값으로 내려줘 지역 기반 조회(areaBasedList2)로는
     * 닿지 않으므로, DB 쪽에서 빠진 행을 꺼내 이름으로 역조회한다.
     *
     * <p>인기도가 있는 행을 먼저 준다. 일정에 실제로 뽑히는 건 그쪽이라 상한에 잘려도
     * 체감 품질에 기여하는 순서로 채워진다.
     */
    @Query("""
            SELECT p FROM Place p
            WHERE p.active = true AND p.region = :region AND p.imageUrl IS NULL
              AND (p.category LIKE 'Landmarks%' OR p.category LIKE 'Arts and Entertainment%')
            ORDER BY p.wikidataSitelinks DESC NULLS LAST, p.id
            """)
    List<Place> findImagelessAttractions(@Param("region") String region, Pageable pageable);

    /**
     * {@link #findEnrichTargets}의 지역 스코프판. BATCH_ENRICH_REGIONS로 지역 단위(예: Jeju부터)
     * 점진 실행할 때 쓴다. 순서·제외 규칙은 같다.
     */
    @Query("SELECT p FROM Place p WHERE " + ENRICH_TARGETS + " AND p.region IN :regions AND p.id NOT IN :excludedIds "
            + ENRICH_TARGET_ORDER)
    List<Place> findEnrichTargetsInRegions(@Param("regions") List<String> regions,
                                           @Param("categoryPrefix") String categoryPrefix,
                                           @Param("excludedIds") Collection<Long> excludedIds,
                                           Pageable pageable);

    /**
     * 속성 보강(v2) 대상: 후보로 등장했거나 인기도가 있는 장소 중 v2 속성이 없는 것.
     * 교통 거점은 분류할 필드가 없어 뺀다.
     * 최근 후보 등장 → 인기도 순이라 중간에 끊겨도 일정에 자주 나오는 곳부터 끝나 있다.
     */
    @Query("""
            SELECT p FROM Place p
            WHERE p.active = true
              AND (p.placeRole IS NULL OR p.placeRole NOT IN ('NOT_VISITABLE', 'TRANSIT'))
              AND p.region IN :regions
              AND (p.lastCandidateAt IS NOT NULL OR p.wikidataSitelinks > 0)
              AND (p.enrichVersion IS NULL OR p.enrichVersion < 2)
              AND p.id NOT IN :excludedIds
            ORDER BY CASE WHEN p.lastCandidateAt IS NULL THEN 1 ELSE 0 END,
                     p.lastCandidateAt DESC,
                     COALESCE(p.wikidataSitelinks, 0) DESC,
                     p.id
            """)
    List<Place> findAttributeTargetsInRegions(@Param("regions") List<String> regions,
                                              @Param("excludedIds") Collection<Long> excludedIds,
                                              Pageable pageable);

    @Query("""
            SELECT COUNT(p) FROM Place p
            WHERE p.active = true
              AND (p.placeRole IS NULL OR p.placeRole NOT IN ('NOT_VISITABLE', 'TRANSIT'))
              AND p.region IN :regions
              AND (p.lastCandidateAt IS NOT NULL OR p.wikidataSitelinks > 0)
              AND (p.enrichVersion IS NULL OR p.enrichVersion < 2)
            """)
    long countAttributeTargetsInRegions(@Param("regions") List<String> regions);

    /**
     * 속성 분류만 교체한다. 엔티티 save는 배치 대기(수 시간) 전에 읽은 값으로 행 전체를 덮어써
     * 그사이 갱신된 last_candidate_at·TourAPI 원문(official)을 되돌린다. 이미 이 버전으로 분류된 행은 쓰지 않는다.
     *
     * @param classifiedJson official·주재료를 뺀 {@link com.shg.trip.shgtrip.domain.place.entity.PlaceAttributes} JSON
     * @return 바뀐 행 수(그사이 분류됐으면 0)
     */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE places
            SET attributes = (COALESCE(attributes, CAST('{}' AS jsonb))
                              - ARRAY['venue', 'subType', 'visitStyle', 'hikeLevel', 'lodgingType', 'breakfast'])
                             || CAST(:classifiedJson AS jsonb),
                enrich_version = :version
            WHERE id = :id AND (enrich_version IS NULL OR enrich_version < :version)
            """, nativeQuery = true)
    int writeAttributeClassification(@Param("id") Long id, @Param("classifiedJson") String classifiedJson,
                                     @Param("version") short version);

    /**
     * 주재료를 아직 묻지 않은 끼니·술집 식당과 간식·노점. 태그·설명이 물을 근거라 v1 보강을 마친 행만 고른다.
     * 역할·업종이 없는 식음료 행은 생성 단계({@code CandidatePolicy.estimateRole})가 이름으로 끼니를 가려 넓게 넣는다.
     */
    String INGREDIENT_TARGETS = """
            active AND region IN (:regions) AND enriched_at IS NOT NULL
              AND (attributes IS NULL OR attributes -> 'ingredients' IS NULL)
              AND (place_role IN ('MEAL', 'BAR')
                   OR (place_role = 'CAFE' AND (attributes ->> 'venue' = 'SNACK' OR category ILIKE '%snack place%'
                       OR category ILIKE '%food truck%' OR category ILIKE '%food stand%'))
                   OR (place_role IS NULL AND attributes ->> 'lodgingType' IS NULL
                       AND (attributes ->> 'venue' IN ('MEAL', 'BAR', 'SNACK')
                            OR (attributes ->> 'venue' IS NULL AND category ILIKE 'Dining and Drinking%'))))
            """;

    @Query(value = "SELECT * FROM places WHERE " + INGREDIENT_TARGETS + """
              AND id NOT IN (:excludedIds)
            ORDER BY last_candidate_at DESC NULLS LAST, COALESCE(wikidata_sitelinks, 0) DESC, id
            """, nativeQuery = true)
    List<Place> findIngredientTargetsInRegions(@Param("regions") List<String> regions,
                                               @Param("excludedIds") Collection<Long> excludedIds,
                                               Pageable pageable);

    @Query(value = "SELECT COUNT(*) FROM places WHERE " + INGREDIENT_TARGETS, nativeQuery = true)
    long countIngredientTargetsInRegions(@Param("regions") List<String> regions);

    /**
     * 주재료 키만 넣는다. 속성 보강·TourAPI 원문이 쓰는 다른 키는 그대로 둔다.
     *
     * @param ingredientsJson {@link com.shg.trip.shgtrip.domain.place.entity.PlaceAttributes#INGREDIENTS} 값의 JSON 배열
     */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE places
            SET attributes = COALESCE(attributes, CAST('{}' AS jsonb))
                             || jsonb_build_object('ingredients', CAST(:ingredientsJson AS jsonb))
            WHERE id = :id
            """, nativeQuery = true)
    int writeIngredients(@Param("id") Long id, @Param("ingredientsJson") String ingredientsJson);

    /**
     * 소개 다시 쓰기 후보: 보강을 마친 방문 장소 중 평판·권유 문구가 있거나, 해외가 아닌 장소 소개의 한글에 한자·가나가
     * 붙은 행. 이름 속 낱말·한자까지 걸리는 거친 조건이라 {@code DescriptionRewrite.needsRewrite}로 한 번 더 거른다.
     * 고쳐 쓰기에 3번 실패한 행은 뺀다.
     * allRegions가 true면 지역 조건을 끈다(regions에는 자리값을 넘긴다).
     * 글자 범위를 이스케이프로 쓰는 것은 호환 한자(U+F900)가 정규화되면 범위가 한글까지 넓어지기 때문이다.
     */
    String DESCRIPTION_REWRITE_TARGETS = """
            active AND enriched_at IS NOT NULL AND btrim(COALESCE(description, '')) <> ''
              AND description_rewrite_attempts < 3
              AND (place_role IS NULL OR place_role <> 'NOT_VISITABLE')
              AND (:allRegions OR region IN (:regions))
              AND (description ~ :reputation
                   OR ((country IS NULL OR country !~ '^[A-Z]{2}$' OR country IN (:domestic))
                       AND description ~ '[\\uAC00-\\uD7A3][\\u3005-\\u3007\\u3021-\\u3029\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uF900-\\uFAFF\\U00020000-\\U0003134F\\u3040-\\u30FF]|[\\u3005-\\u3007\\u3021-\\u3029\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uF900-\\uFAFF\\U00020000-\\U0003134F\\u3040-\\u30FF][\\uAC00-\\uD7A3]'))
            """;

    @Query(value = "SELECT * FROM places WHERE " + DESCRIPTION_REWRITE_TARGETS + """
              AND id NOT IN (:excludedIds)
            ORDER BY last_candidate_at DESC NULLS LAST, COALESCE(wikidata_sitelinks, 0) DESC, id
            """, nativeQuery = true)
    List<Place> findDescriptionRewriteTargets(@Param("allRegions") boolean allRegions,
                                              @Param("regions") List<String> regions,
                                              @Param("domestic") List<String> domesticCountries,
                                              @Param("reputation") String reputationRegex,
                                              @Param("excludedIds") Collection<Long> excludedIds,
                                              Pageable pageable);

    @Query(value = "SELECT COUNT(*) FROM places WHERE " + DESCRIPTION_REWRITE_TARGETS, nativeQuery = true)
    long countDescriptionRewriteTargets(@Param("allRegions") boolean allRegions,
                                        @Param("regions") List<String> regions,
                                        @Param("domestic") List<String> domesticCountries,
                                        @Param("reputation") String reputationRegex);

    /**
     * 요청을 보낼 때의 소개가 그대로일 때만 바꾼다. 결과를 기다리는 사이 v1 보강이 새로 쓴 소개를 덮지 않는다.
     *
     * @return 바뀐 행 수(그사이 소개가 바뀌었으면 0)
     */
    @Modifying
    @Transactional
    @Query(value = "UPDATE places SET description = :description WHERE id = :id AND description = :expected",
            nativeQuery = true)
    int writeDescription(@Param("id") Long id, @Param("description") String description,
                         @Param("expected") String expected);

    /**
     * TourAPI 매칭 대상 (id, name, category, latitude, longitude). 후보 등장·인기 장소 중 아직 시도하지 않은 것.
     * 숙소·교통·행사는 영업시간을 쓰지 않아 뺀다.
     */
    @Query(value = """
            SELECT id, name, category, latitude, longitude FROM places
            WHERE active AND region IN (:regions)
              AND tourapi_content_id IS NULL AND tourapi_checked_at IS NULL
              AND (last_candidate_at IS NOT NULL OR wikidata_sitelinks > 0)
              AND (place_role IS NULL OR place_role NOT IN ('NOT_VISITABLE', 'TRANSIT', 'LODGING'))
              AND category NOT ILIKE '%lodging%'
              AND category NOT LIKE 'Travel and Transportation%'
              AND category NOT LIKE 'Event%'
            ORDER BY last_candidate_at DESC NULLS LAST, COALESCE(wikidata_sitelinks, 0) DESC, id
            LIMIT :limit
            """, nativeQuery = true)
    List<Object[]> findTourApiMatchTargets(@Param("regions") List<String> regions, @Param("limit") int limit);

    /** 매칭 결과를 기록한다. 못 찾았으면 contentId·type이 null이고 시도 시각만 남는다. */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE places
            SET tourapi_content_id = COALESCE(CAST(:contentId AS varchar), tourapi_content_id),
                tourapi_content_type = COALESCE(CAST(:contentType AS smallint), tourapi_content_type),
                tourapi_checked_at = now()
            WHERE id = :id
            """, nativeQuery = true)
    int writeTourApiMatch(@Param("id") Long id, @Param("contentId") String contentId,
                          @Param("contentType") Short contentType);

    /**
     * 상세 원문을 attributes.official에 넣고, 판독된 영업시간·요금만 덮어쓴다(null이면 기존 값 유지).
     * 분류 키는 건드리지 않는다. 대표 메뉴({@code IngredientEnrichment.MENU_FIELDS})가 바뀌면 주재료는
     * 그 메뉴를 보고 다시 묻도록 지운다.
     */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE places
            SET attributes = (CASE WHEN attributes -> 'official' ->> 'firstmenu'
                                            IS DISTINCT FROM CAST(:officialJson AS jsonb) ->> 'firstmenu'
                                        OR attributes -> 'official' ->> 'treatmenu'
                                            IS DISTINCT FROM CAST(:officialJson AS jsonb) ->> 'treatmenu'
                                   THEN COALESCE(attributes, CAST('{}' AS jsonb)) - 'ingredients'
                                   ELSE COALESCE(attributes, CAST('{}' AS jsonb)) END)
                             || jsonb_build_object('official', CAST(:officialJson AS jsonb)),
                opening_hours = CASE WHEN opening_hours_source = 'site' THEN opening_hours
                                     ELSE COALESCE(CAST(:hours AS varchar), opening_hours) END,
                opening_hours_source = CASE WHEN CAST(:hours AS varchar) IS NULL OR opening_hours_source = 'site'
                                            THEN opening_hours_source ELSE 'official' END,
                admission_fee = CASE WHEN admission_fee_source IS NULL THEN COALESCE(CAST(:fee AS integer), admission_fee)
                                     ELSE admission_fee END,
                tourapi_detail_at = now()
            WHERE id = :id AND (tourapi_detail_at IS NULL
                OR attributes -> 'official' IS DISTINCT FROM CAST(:officialJson AS jsonb)
                OR (CAST(:hours AS varchar) IS NOT NULL AND opening_hours_source IS DISTINCT FROM 'site'
                    AND (opening_hours IS DISTINCT FROM CAST(:hours AS varchar)
                         OR opening_hours_source IS DISTINCT FROM 'official'))
                OR (CAST(:fee AS integer) IS NOT NULL AND admission_fee_source IS NULL
                    AND admission_fee IS DISTINCT FROM CAST(:fee AS integer)))
            """, nativeQuery = true)
    int writeTourApiDetail(@Param("id") Long id, @Param("officialJson") String officialJson,
                           @Param("hours") String hours, @Param("fee") Integer fee);

    /** 공식 요금 원문이 있는 장소 (id, 원문)을 id 순으로 준다. 문화시설은 usefee, 레포츠는 usefeeleports에 있다. */
    @Query(value = """
            SELECT id, COALESCE(attributes -> 'official' ->> 'usefee', attributes -> 'official' ->> 'usefeeleports')
            FROM places
            WHERE id > :afterId
              AND (attributes -> 'official' ->> 'usefee' IS NOT NULL
                   OR attributes -> 'official' ->> 'usefeeleports' IS NOT NULL)
            ORDER BY id
            LIMIT :limit
            """, nativeQuery = true)
    List<Object[]> findOfficialFeeTexts(@Param("afterId") long afterId, @Param("limit") int limit);

    /**
     * 웹에서 확인한 입장료(admission_fee_source가 있는 행)는 PlaceWebFactJob이 관광공사 원문과 견줘 정하므로 덮지 않는다.
     *
     * @return 바뀐 행 수(같은 금액이면 0)
     */
    @Modifying
    @Transactional
    @Query(value = "UPDATE places SET admission_fee = :fee, updated_at = now() WHERE id = :id "
            + "AND admission_fee IS DISTINCT FROM :fee AND admission_fee_source IS NULL", nativeQuery = true)
    int writeOfficialFee(@Param("id") long id, @Param("fee") int fee);

    /**
     * 보강 성공 장소의 임베딩을 초기화한다. 임베딩 텍스트가 tags/description을 포함하고 embedding 컬럼은
     * updatable=false라 엔티티 flush로는 못 바꾼다. NULL이 되면 다음 임베딩 배치가 다시 잡는다.
     */
    @Modifying
    @Transactional
    @Query(value = "UPDATE places SET embedding = NULL WHERE id IN (:ids)", nativeQuery = true)
    int resetEmbeddings(@Param("ids") List<Long> ids);

    /**
     * 배치 시작 시각 이후 신규 등록된 장소 수 (inserted).
     * created_at >= since 이고 created_at = updated_at 이면 이번 배치에서 처음 생성된 row.
     */
    @Query(value = """
            SELECT COUNT(*) FROM places
            WHERE source = 'foursquare'
              AND created_at >= :since
              AND created_at = updated_at
            """, nativeQuery = true)
    int countInsertedSince(@Param("since") OffsetDateTime since);

    /**
     * 배치 시작 시각 이후 갱신된 장소 수 (updated).
     * updated_at >= since 이고 updated_at > created_at 이면 이번 배치에서 기존 row가 갱신된 것.
     */
    @Query(value = """
            SELECT COUNT(*) FROM places
            WHERE source = 'foursquare'
              AND updated_at >= :since
              AND updated_at > created_at
            """, nativeQuery = true)
    int countUpdatedSince(@Param("since") OffsetDateTime since);

    /** 이번 적재(seenSince) 전부터 있던 활성 Foursquare 행 수. 빠진 비율의 분모다. */
    @Query(value = """
            SELECT count(*) FROM places
            WHERE source = 'foursquare' AND active AND country = :country AND region = :region
              AND created_at < :seenSince
            """, nativeQuery = true)
    int countExistingFoursquare(@Param("country") String country, @Param("region") String region,
                                @Param("seenSince") OffsetDateTime seenSince);

    /**
     * 이번 적재(seenSince 이후 upsert)에서 다시 나오지 않은 활성 Foursquare 행의 연속 누락 횟수를 올린다.
     * 추출 파일마다 한 번만 센다. 실패한 배치를 같은 추출로 다시 돌려도 한 번 빠진 행이 두 번 빠진 행이 되지 않는다.
     */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE places
            SET missing_runs = LEAST(missing_runs + 1, 32767), missing_since = COALESCE(missing_since, now()),
                missing_source = :source
            WHERE source = 'foursquare' AND active AND country = :country AND region = :region
              AND saved_at < :seenSince AND missing_source IS DISTINCT FROM :source
            """, nativeQuery = true)
    int markMissingFoursquare(@Param("country") String country, @Param("region") String region,
                              @Param("seenSince") OffsetDateTime seenSince, @Param("source") String source);

    String STALE_FOURSQUARE = """
            source = 'foursquare' AND active AND country = :country AND region = :region
              AND saved_at < :seenSince AND missing_runs >= :minMissingRuns
              AND wikidata_id IS NULL AND tourapi_content_id IS NULL
              AND NOT EXISTS (SELECT 1 FROM places m WHERE m.merged_into_id = places.id AND m.active)
            """;

    /**
     * 연속 {@code minMissingRuns}번 적재에서 빠진 활성 Foursquare 행 수. 공급처에서 한 번 빠진 것만으로는 폐업으로 보지 않는다.
     * Wikidata·TourAPI와 연결된 행은 다른 시더가 중복 판정에 써서 끄면 대표 명소가 다시 들어오지 않고,
     * 같은 곳으로 합쳐진 활성 행이 가리키는 대표 행을 끄면 묶인 행까지 검색에서 사라져 뺀다.
     */
    @Query(value = "SELECT count(*) FROM places WHERE " + STALE_FOURSQUARE, nativeQuery = true)
    int countStaleFoursquare(@Param("country") String country, @Param("region") String region,
                             @Param("seenSince") OffsetDateTime seenSince,
                             @Param("minMissingRuns") int minMissingRuns);

    /**
     * 위 행을 최대 limit건 deactivated_reason = 'stale'로 끈다. 다음 적재에 다시 나오면 upsert가 되살린다.
     * 한 번에 다 끄면 후보 등장 기록을 반영하는 배치가 행 잠금을 오래 기다린다.
     *
     * @return 끈 행 수. limit보다 작으면 남은 대상이 없다.
     */
    @Modifying
    @Transactional
    @Query(value = "UPDATE places SET active = false, deactivated_at = now(), deactivated_reason = 'stale', "
            + "updated_at = now() WHERE id IN (SELECT id FROM places WHERE " + STALE_FOURSQUARE + " LIMIT :limit)",
            nativeQuery = true)
    int deactivateStaleFoursquare(@Param("country") String country, @Param("region") String region,
                                  @Param("seenSince") OffsetDateTime seenSince,
                                  @Param("minMissingRuns") int minMissingRuns, @Param("limit") int limit);

    /**
     * Foursquare 시딩용 네이티브 upsert. fsq_place_id(FSQ 전역 고유 ID) 충돌 시 원문 필드만 갱신한다.
     * 이름·카테고리가 바뀐 행의 보강·임베딩·장소 사실은 이 쿼리가 아니라 PlaceInvalidationJob이 입력 지문으로 비운다.
     *
     * <p>enriched_at IS NOT NULL이면 tags/description을 덮어쓰지 않는다. CSV의 tags는 카테고리 복사·파편이라
     * LLM 보강 결과보다 항상 저품질이다. 한글 이름이 한글 없는 이름으로만 바뀌면 같은 곳의 언어 표기 차이라 이름을 두고,
     * 이름이 바뀌면 옛 이름을 보고 받은 한국어 이름을 비운다. 보강 실패 횟수는 그 입력에 대한 것이라 이름·카테고리가 바뀌면 0이다.
     * 역할은 보강 전에도 카테고리로 정해지므로(역할 기록 배치) 카테고리가 바뀌면 비워 다시 정하게 한다.
     *
     * <p>월간 추출에서 빠져 꺼진 행(deactivated_reason = 'stale')이 다시 나오면 되살리고 연속 누락 횟수를 지운다.
     * 정책으로 끈 행('policy')은 그대로 둔다.
     */
    @Modifying
    @Transactional
    @Query(value = """
            INSERT INTO places
                (fsq_place_id, name, address, latitude, longitude, country, region, category,
                 tags, description, source_url, source, active, saved_at, created_at, updated_at)
            VALUES
                (:fsqPlaceId, :name, :address, :latitude, :longitude, :country, :region, :category,
                 CAST(:tags AS TEXT[]), :description, :sourceUrl, 'foursquare', true, now(), now(), now())
            ON CONFLICT (fsq_place_id) DO UPDATE SET
                name = CASE WHEN places.name ~ '[가-힣]' AND EXCLUDED.name !~ '[가-힣]' THEN places.name
                            ELSE EXCLUDED.name END,
                name_ko = CASE WHEN (places.name !~ '[가-힣]' OR EXCLUDED.name ~ '[가-힣]')
                                    AND places.name IS DISTINCT FROM EXCLUDED.name
                               THEN NULL ELSE places.name_ko END,
                place_role = CASE WHEN places.category IS DISTINCT FROM EXCLUDED.category
                                  THEN NULL ELSE places.place_role END,
                enrich_attempts = CASE WHEN places.category IS DISTINCT FROM EXCLUDED.category
                                            OR ((places.name !~ '[가-힣]' OR EXCLUDED.name ~ '[가-힣]')
                                                AND places.name IS DISTINCT FROM EXCLUDED.name)
                                       THEN 0 ELSE places.enrich_attempts END,
                address = EXCLUDED.address,
                latitude = EXCLUDED.latitude,
                longitude = EXCLUDED.longitude,
                country = EXCLUDED.country,
                region = EXCLUDED.region,
                category = EXCLUDED.category,
                active = CASE WHEN places.deactivated_reason = 'stale' THEN true ELSE places.active END,
                deactivated_at = CASE WHEN places.deactivated_reason = 'stale' THEN NULL
                                      ELSE places.deactivated_at END,
                deactivated_reason = CASE WHEN places.deactivated_reason = 'stale' THEN NULL
                                          ELSE places.deactivated_reason END,
                tags = CASE WHEN places.enriched_at IS NOT NULL THEN places.tags
                            ELSE EXCLUDED.tags END,
                description = CASE WHEN places.enriched_at IS NOT NULL THEN places.description
                                   ELSE COALESCE(NULLIF(EXCLUDED.description, ''), places.description) END,
                source_url = COALESCE(EXCLUDED.source_url, places.source_url),
                source = 'foursquare',
                missing_runs = 0,
                missing_since = NULL,
                missing_source = NULL,
                saved_at = now(),
                updated_at = now()
            """, nativeQuery = true)
    void upsertFoursquarePlace(
            @Param("fsqPlaceId") String fsqPlaceId,
            @Param("name") String name,
            @Param("address") String address,
            @Param("latitude") BigDecimal latitude,
            @Param("longitude") BigDecimal longitude,
            @Param("country") String country,
            @Param("region") String region,
            @Param("category") String category,
            @Param("tags") String tags,
            @Param("description") String description,
            @Param("sourceUrl") String sourceUrl
    );
}
