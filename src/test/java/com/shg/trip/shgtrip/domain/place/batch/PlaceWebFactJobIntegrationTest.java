package com.shg.trip.shgtrip.domain.place.batch;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.place.dto.PlaceResponse;
import com.shg.trip.shgtrip.domain.place.entity.Place;
import com.shg.trip.shgtrip.domain.place.repository.PlaceRepository;
import com.shg.trip.shgtrip.domain.place.service.PlaceService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import software.amazon.awssdk.services.s3.S3Client;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 웹 수집 사실·사진 반영 SQL과 보강·무효화와의 경계를 실제 PostgreSQL에서 확인한다. */
@SpringBootTest
@ActiveProfiles("test")
@Tag("integration")
@Transactional
class PlaceWebFactJobIntegrationTest {

    private static final String REGION = "ZZ_WEB_FACTS_TEST";

    @MockBean
    S3Client s3Client;

    @Autowired
    PlaceRepository placeRepository;

    @Autowired
    PlaceService placeService;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    NamedParameterJdbcTemplate namedJdbc;

    @Autowired
    org.springframework.transaction.support.TransactionTemplate transactionTemplate;

    @jakarta.persistence.PersistenceContext
    jakarta.persistence.EntityManager entityManager;

    private Place place(String name, String country) {
        return placeRepository.saveAndFlush(Place.builder().name(name).address("addr " + name)
                .latitude(BigDecimal.valueOf(34.99)).longitude(BigDecimal.valueOf(135.78))
                .category("Landmarks and Outdoors > Temple").region(REGION).country(country).source("test")
                .placeRole("SIGHT").build());
    }

    private long page(String url) {
        return jdbc.queryForObject("INSERT INTO web_pages (url, host, status, final_url) VALUES (?, 'x', 'OK', ?) "
                + "RETURNING id", Long.class, url, url);
    }

    private void claim(long placeId, String field, String value, String kind, String ref) {
        jdbc.update("INSERT INTO place_fact_claims (place_id, field, value, source_kind, source_ref, method, evidence) "
                + "VALUES (?, ?, CAST(? AS jsonb), ?, ?, 'text_rule', 'e')", placeId, field, value, kind, ref);
    }

    private PlaceWebFactJob job() {
        return new PlaceWebFactJob(namedJdbc, new ObjectMapper());
    }

    @Test
    @DisplayName("공식 사이트 사실로 영업시간·입장료·홈페이지·전화를 쓰고 사진 없는 장소에 공개 라이선스 사진을 붙인다")
    void writesFactsAndImage() {
        Place p = place("清水寺", "JP");
        long pageId = page("https://www.kiyomizudera.or.jp/");
        jdbc.update("INSERT INTO place_web_sources (place_id, page_id, kind, discovered_by, match_score, status) "
                + "VALUES (?, ?, 'OFFICIAL', 'wikidata', 0.7, 'CONFIRMED')", p.getId(), pageId);
        claim(p.getId(), "opening_hours", "{\"days\": {\"mon\": [[360, 1080]], \"tue\": [[360, 1080]]}}", "OFFICIAL",
                "https://www.kiyomizudera.or.jp/");
        claim(p.getId(), "closed_days", "{\"days\": [\"tue\"], \"seasonal\": false}", "OFFICIAL",
                "https://www.kiyomizudera.or.jp/");
        claim(p.getId(), "admission_fee", "{\"amount\": 500, \"currency\": \"JPY\", \"free\": false}", "OFFICIAL",
                "https://www.kiyomizudera.or.jp/");
        claim(p.getId(), "phone", "{\"number\": \"075-551-1234\"}", "OFFICIAL", "https://www.kiyomizudera.or.jp/");
        jdbc.update("INSERT INTO place_images (place_id, url, source, page_url, usage, license, credit, width, match_basis, "
                + "score, status) VALUES (?, 'https://upload.wikimedia.org/a.jpg', 'commons', 'https://c/File:a', 'SERVE', "
                + "'CC BY-SA 4.0', 'Someone', 960, 'commons_geo', 0.65, 'OK'), "
                + "(?, 'https://www.kiyomizudera.or.jp/top.jpg', 'official_site', 'https://www.kiyomizudera.or.jp/', "
                + "'CANDIDATE', NULL, NULL, 1200, 'og_official', 0.7, 'OK')", p.getId(), p.getId());

        PlaceWebFactJob.Counts counts = job().run();

        Map<String, Object> row = jdbc.queryForMap("SELECT opening_hours, opening_hours_source, admission_fee, "
                + "admission_fee_local, admission_currency, admission_fee_source, website_url, phone, image_url, "
                + "image_license, image_credit FROM places WHERE id = ?", p.getId());
        assertThat(row.get("opening_hours")).isEqualTo("월요일: 06:00 ~ 18:00, 화요일: 휴무");
        assertThat(row.get("opening_hours_source")).isEqualTo("site");
        assertThat(row.get("admission_fee")).isNull();
        assertThat(row.get("admission_fee_local")).isEqualTo(500);
        assertThat(row.get("admission_currency")).isEqualTo("JPY");
        assertThat(row.get("admission_fee_source")).isEqualTo("site");
        assertThat(row.get("website_url")).isEqualTo("https://www.kiyomizudera.or.jp/");
        assertThat(row.get("phone")).isEqualTo("075-551-1234");
        assertThat(row.get("image_url")).isEqualTo("https://upload.wikimedia.org/a.jpg");
        assertThat(row.get("image_license")).isEqualTo("CC BY-SA 4.0");
        assertThat(counts.images()).isGreaterThanOrEqualTo(1);

        assertThat(job().run().hours()).as("다시 돌려도 바뀔 것이 없다").isZero();
    }

    @Test
    @DisplayName("보여 줄 사진 순서는 대표 사진이 1번이고, 여러 장소가 함께 쓰는 이미지·띠 배너·미확인 사진은 빠지며 상세 조회가 그 순서를 쓴다")
    void ranksShownImages() {
        Place p = place("金閣寺", "JP");
        Place other1 = place("銀閣寺", "JP");
        Place other2 = place("龍安寺", "JP");
        String insert = "INSERT INTO place_images (place_id, url, source, page_url, usage, license, credit, width, height, "
                + "match_basis, score, status) VALUES (?, ?, 'commons', 'https://c/p', ?, 'CC BY 4.0', 'c', ?, ?, "
                + "'commons_geo', ?, 'OK')";
        jdbc.update(insert, p.getId(), "https://img/main.jpg", "SERVE", 1200, 800, 0.9);
        jdbc.update(insert, p.getId(), "https://img/second.jpg", "SERVE", 1000, 700, 0.6);
        jdbc.update(insert, p.getId(), "https://img/banner.jpg", "SERVE", 2000, 300, 0.8);
        jdbc.update(insert, p.getId(), "https://img/hidden.jpg", "CANDIDATE", 900, 600, 0.95);
        for (Place q : List.of(p, other1, other2)) {
            jdbc.update(insert, q.getId(), "https://img/logo.png", "SERVE", 600, 600, 0.99);
        }

        job().run();

        assertThat(jdbc.queryForList("SELECT url FROM place_images WHERE place_id = ? AND display_rank IS NOT NULL "
                + "ORDER BY display_rank", String.class, p.getId()))
                .containsExactly("https://img/main.jpg", "https://img/second.jpg");
        entityManager.clear();
        assertThat(placeService.getPlace(p.getId()).images()).extracting(PlaceResponse.Image::url)
                .containsExactly("https://img/second.jpg");

        jdbc.update("UPDATE place_images SET status='BROKEN' WHERE place_id=? AND url='https://img/main.jpg'", p.getId());
        job().run();
        entityManager.clear();
        assertThat(placeService.getPlace(p.getId()).imageUrl()).isEqualTo("https://img/second.jpg");
        assertThat(placeService.getPlace(p.getId()).images()).isEmpty();
        assertThat(job().run().images()).isZero();
    }

    @Test
    @DisplayName("웹에서 확인한 입장료는 보강 결과 쓰기가 모델 추정으로 덮지 않는다")
    void enrichmentKeepsWebFee() {
        Place p = place("国立博物館", "JP");
        claim(p.getId(), "admission_fee", "{\"amount\": 1000, \"currency\": \"JPY\", \"free\": false}", "TOURISM", "u");
        job().run();
        // 보강 배치는 트랜잭션 밖에서 읽은 행으로 쓴다. 관리 상태 엔티티를 고치면 자동 flush가 먼저 덮는다.
        entityManager.detach(p);
        p.enrichWith(java.util.List.of("박물관"), "국립 박물관이다", java.util.List.of("afternoon"), 90, null);
        p.recordAdmissionLocal(300, "JPY");
        placeRepository.writeEnrichment(p);

        Map<String, Object> row = jdbc.queryForMap("SELECT admission_fee_local, admission_fee_source, enriched_at "
                + "FROM places WHERE id = ?", p.getId());
        assertThat(row.get("enriched_at")).isNotNull();
        assertThat(row.get("admission_fee_local")).isEqualTo(1000);
        assertThat(row.get("admission_fee_source")).isEqualTo("tourism");
    }

    @Test
    @DisplayName("이름이 바뀌어 보강을 비우면 웹 사실을 거두고 웹에서 쓴 영업시간·입장료·홈페이지를 지운다")
    void invalidationWithdrawsWebFacts() {
        Place p = place("旧名寺", "JP");
        claim(p.getId(), "opening_hours", "{\"days\": {\"mon\": [[540, 1020]]}}", "OFFICIAL", "u");
        claim(p.getId(), "admission_fee", "{\"amount\": 400, \"currency\": \"JPY\", \"free\": false}", "OFFICIAL", "u");
        job().run();
        jdbc.update("UPDATE places SET enriched_at = now(), website_url = 'https://x.jp/' WHERE id = ?", p.getId());
        PlaceInvalidationJob invalidation = new PlaceInvalidationJob(jdbc, namedJdbc, transactionTemplate);
        invalidation.adopt();
        jdbc.update("UPDATE places SET name = '新名寺' WHERE id = ?", p.getId());

        invalidation.run();

        Map<String, Object> row = jdbc.queryForMap("SELECT opening_hours, opening_hours_source, admission_fee_local, "
                + "admission_fee_source, website_url FROM places WHERE id = ?", p.getId());
        assertThat(row).containsEntry("opening_hours", null).containsEntry("opening_hours_source", null)
                .containsEntry("admission_fee_local", null).containsEntry("admission_fee_source", null)
                .containsEntry("website_url", null);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM place_fact_claims WHERE place_id = ? "
                + "AND superseded_at IS NULL", Integer.class, p.getId())).isZero();
    }
}
