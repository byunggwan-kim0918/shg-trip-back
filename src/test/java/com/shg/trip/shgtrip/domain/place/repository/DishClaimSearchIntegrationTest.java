package com.shg.trip.shgtrip.domain.place.repository;

import com.shg.trip.shgtrip.domain.place.entity.Place;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 웹 메뉴·소개 글로 요청 음식 식당을 찾는 조회가 출처·대체 여부·역할 조건을 지키는지 실제 PostgreSQL에서 확인한다. */
@SpringBootTest
@ActiveProfiles("test")
@Tag("integration")
@Transactional
class DishClaimSearchIntegrationTest {

    private static final String REGION = "ZZ_DISH_TEST";

    @MockBean
    S3Client s3Client;

    @Autowired
    PlaceRepository placeRepository;

    @Autowired
    PlaceFactsReader placeFactsReader;

    @Autowired
    JdbcTemplate jdbc;

    private long place(String name, String role, double lat) {
        return place(name, role, lat, 135.50);
    }

    private long place(String name, String role, double lat, double lng) {
        return jdbc.queryForObject("""
                INSERT INTO places (name, address, latitude, longitude, category, region, country, active, place_role)
                VALUES (?, ?, ?, ?, 'Dining and Drinking > Restaurant', ?, 'JP', true, ?) RETURNING id
                """, Long.class, name, name + " 住所", lat, lng, REGION, role);
    }

    private void claim(long placeId, String field, String value, String kind, String ref) {
        jdbc.update("""
                INSERT INTO place_fact_claims (place_id, field, value, source_kind, source_ref, method, observed_at)
                VALUES (?, ?, ?::jsonb, ?, ?, 'text_rule', now())
                """, placeId, field, value, kind, ref);
    }

    @Test
    @DisplayName("메뉴·소개 글에 음식 이름이 든 식당만 가까운 순으로 찾고, 모델 추정·숙소는 찾지 않으며 메뉴 글이 장소 사실에 실린다")
    void findsMealsByWebMenu() {
        long near = place("串かつ近", "MEAL", 34.651);
        long far = place("串かつ遠", "MEAL", 34.700);
        long model = place("推定の店", "MEAL", 34.652);
        long hotel = place("串カツ旅館", "LODGING", 34.651);
        claim(near, "menu", "{\"items\":[{\"name\":\"串カツ盛り\",\"price\":1200}],\"currency\":\"JPY\"}", "OFFICIAL",
                "https://near.example/menu");
        claim(far, "description", "{\"lang\":\"ja\",\"text\":\"名物の串カツ\"}", "OFFICIAL", "https://far.example/");
        claim(model, "menu", "{\"items\":[{\"name\":\"串カツ\",\"price\":900}]}", "MODEL", "model:x");
        claim(hotel, "description", "{\"lang\":\"ja\",\"text\":\"串カツ食べ放題\"}", "OFFICIAL", "https://hotel.example/");

        List<Place> found = placeRepository.findMealsByDishClaimNear("串カツ", List.of(REGION), 34.650, 135.50,
                0.1, 0.12);

        assertThat(found).extracting(Place::getId).containsExactly(near, far);
        Map<Long, PlaceFactsReader.PlaceFact> facts = placeFactsReader.find(List.of(near));
        assertThat(facts.get(near).visit().dishes()).containsExactly("串カツ盛り");
    }

    @Test
    void shortDishSearchUsesExactTagsOnBothSidesOfTheDateLine() {
        long across = place("Across", "CAFE", -16.2, -179.995);
        long sameSide = place("Same side", "CAFE", -16.2, 179.93);
        long partial = place("Partial 茶", "CAFE", -16.2, 179.97);
        jdbc.update("UPDATE places SET tags = ARRAY['茶'] WHERE id IN (?, ?)", across, sameSide);
        jdbc.update("UPDATE places SET tags = ARRAY['茶室'] WHERE id = ?", partial);

        var found = placeRepository.findMealsByExactDishTagNear("茶", List.of(REGION), -16.2, 179.98, 0.1, 0.11);

        assertThat(found).extracting(Place::getId).containsExactly(across, sameSide);
    }

    @Test
    void confirmedMenuAliasesUseTheSameNormalizedKeyAsTheQuery() {
        long bakery = place("Bakery", "CAFE", 34.651);
        long oldBakery = place("Old bakery", "CAFE", 34.652);
        long listing = place("Listing", "CAFE", 34.653);
        claim(bakery, "menu", """
                {"items":[{"name":"かぼちゃロール"}],"aliases":["K-Roll"]}
                """, "OFFICIAL", "https://bakery.example/menu");
        claim(oldBakery, "menu", """
                {"aliases":["K-Roll"],"stale":true}
                """, "OFFICIAL", "https://old.example/menu");
        claim(listing, "menu", """
                {"aliases":["K-Roll"]}
                """, "LISTING", "https://listing.example/menu");

        var found = placeRepository.findMealsByDishClaimNear("kroll", List.of(REGION), 34.650, 135.50, 0.1, 0.12);

        assertThat(found).extracting(Place::getId).containsExactly(bakery);
        var facts = placeFactsReader.find(List.of(bakery, oldBakery, listing));
        assertThat(facts.get(bakery).visit().dishes()).containsExactly("K-Roll", "かぼちゃロール");
        assertThat(facts.values()).filteredOn(fact -> fact.visit().dishes().contains("K-Roll")).hasSize(1);
    }
}
