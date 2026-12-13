package com.shg.trip.shgtrip.domain.place.destination;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** 목록 밖 마을을 장소 주소의 행정 이름으로 잇고, 사전 좌표가 다른 같은 이름 마을이면 주소가 모인 곳을 고르는지 본다. */
@SpringBootTest
@ActiveProfiles("test")
@Tag("integration")
@Transactional
class TownResolverIntegrationTest {

    @MockBean
    S3Client s3Client;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    TownResolver towns;

    private void destination(String key, String name, String nameKo, String aliases, double lat, double lng, int pop) {
        jdbcTemplate.update("""
                INSERT INTO destinations (destination_key, country, kind, name, name_ko, alias_keys, latitude, longitude,
                                          population, status, source)
                VALUES (?, 'KR', 'town', ?, ?, CAST(? AS text[]), ?, ?, ?, 'CANDIDATE', 'test')""",
                key, name, nameKo, aliases, lat, lng, pop);
    }

    private void places(String address, String region, String role, double lat, double lng, int n) {
        for (int i = 0; i < n; i++) {
            jdbcTemplate.update("""
                    INSERT INTO places (name, address, latitude, longitude, category, region, country, source, active, place_role)
                    VALUES (?, ?, ?, ?, 'Landmarks and Outdoors', ?, 'KR', 'test', true, ?)""",
                    "테스트장소" + address.hashCode() + "-" + i, address + " " + i, lat + i * 0.002, lng, region, role);
        }
    }

    @Test
    @DisplayName("사전 좌표가 다른 곳인 같은 이름이면 주소가 모인 곳을 중심으로 삼고 둘레 지역 값을 돌려준다")
    void addressDecidesTown() {
        destination("KR:gn:t1", "Zznamhae", "즈남해", "{zznamhae,즈남해}", 36.45, 127.41, 0);
        places("경상남도 즈남해군 남해읍", "ZzGyeongnam", "SIGHT", 34.83, 127.89, 25);
        places("경상남도 즈남해군 남해읍", "ZzGyeongnam", "MEAL", 34.84, 127.90, 5);

        Destination town = towns.resolveRegion("Zznamhae", "KR").orElseThrow();

        assertThat(town.lat()).isCloseTo(34.85, within(0.05));
        assertThat(town.nameKo()).isEqualTo("즈남해");
        assertThat(towns.regionsAround(town)).contains("ZzGyeongnam");
        assertThat(towns.rolesWithin(town)).containsEntry("SIGHT", 25L).containsEntry("MEAL", 5L);
        jdbcTemplate.update("""
                INSERT INTO places (name, address, latitude, longitude, category, region, country, source, active, place_role)
                VALUES ('같은 권역명 다른 나라', 'other', ?, ?, 'Museum', 'ZzGyeongnam', 'JP', 'test', true, 'SIGHT')""",
                town.lat(), town.lng());
        assertThat(towns.rolesInTrip("KR", java.util.List.of("ZzGyeongnam"), java.util.List.of(town, town)))
                .containsEntry("SIGHT", 25L).containsEntry("MEAL", 5L);
    }

    @Test
    @DisplayName("사전에 없어도 한글 이름이 주소 행정 이름이면 찾고, 주소가 적으면 찾지 않는다")
    void hangulNameWithoutDictionary() {
        places("경상남도 즈통영시 중앙동", "ZzGyeongnam", "SIGHT", 34.85, 128.43, 22);
        places("강원특별자치도 즈양양군 손양면", "ZzGangwon", "SIGHT", 38.07, 128.62, 3);

        assertThat(towns.resolveRegion("즈통영", "KR")).map(Destination::nameKo).contains("즈통영");
        assertThat(towns.resolve("즈통영", "KR")).as("들를 곳 이름은 사전에 있을 때만 찾는다").isEmpty();
        assertThat(towns.resolveRegion("즈양양", "KR")).isEmpty();
        assertThat(towns.resolveRegion("즈통영", "US")).isEmpty();
    }

    @Test
    @DisplayName("같은 이름 사전 항목 둘이 모두 주소로 확인되면 인구가 크게 앞설 때만 고르고, 하나만 확인되면 사전 이름으로 찾는다")
    void sameNameTowns() {
        destination("KR:gn:g1", "Zzgoseong", "즈고성", "{zzgoseong,즈고성}", 38.38, 128.47, 30000);
        destination("KR:gn:g2", "Zzgoseong", "즈고성", "{zzgoseong,즈고성}", 34.97, 128.32, 50000);
        places("강원특별자치도 즈고성군 간성읍", "ZzGangwon", "SIGHT", 38.38, 128.47, 22);
        places("경상남도 즈고성군 고성읍", "ZzGyeongnam", "SIGHT", 34.97, 128.32, 22);
        assertThat(towns.resolveRegion("즈고성", "KR")).isEmpty();

        destination("KR:gn:k1", "Zzkochi", "즈고치", "{zzkochi,즈고치}", 33.55, 133.53, 330000);
        destination("KR:gn:k2", "Zzkochi", "즈고치", "{zzkochi,즈고치}", 36.0, 127.0, 7000);
        places("고지현 즈고치시 중앙", "ZzKochi", "SIGHT", 33.55, 133.53, 22);
        places("충청 즈고치시 읍내", "ZzChung", "SIGHT", 36.0, 127.0, 22);
        assertThat(towns.resolveRegion("Zzkochi", "KR")).as("인구가 크게 앞서는 쪽").map(Destination::lat)
                .hasValueSatisfying(lat -> assertThat(lat).isCloseTo(33.57, within(0.05)));

        destination("KR:gn:p1", "Zzpyeong", "즈평", "{zzpyeong,즈평}", 37.4, 128.4, 40000);
        destination("KR:gn:p2", "Zzpyeong", "즈평", "{zzpyeong,즈평}", 35.1, 126.9, 0);
        places("강원특별자치도 즈평군 대화면", "ZzGangwon", "SIGHT", 37.4, 128.4, 22);
        assertThat(towns.resolve("즈평", "KR")).map(Destination::name).contains("Zzpyeong");
    }
}
