package com.shg.trip.shgtrip.domain.place.destination;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class TownResolverTest {

    @Test
    @DisplayName("주소에 찾을 행정 이름: 단위가 붙은 별칭은 그대로, 단위 없는 이름은 단위마다, 그 나라 글자가 아닌 이름은 뺀다")
    void tokens() {
        assertThat(TownResolver.tokens(List.of("gapyeong", "가평군", "加平郡"), "가평", "KR", List.of("시", "군")))
                .containsExactly("가평군", "가평시");
        assertThat(TownResolver.tokens(List.of("kurashiki", "倉敷市", "倉敷"), "구라시키 시", "JP", List.of("市", "町", "村")))
                .containsExactly("倉敷市", "倉敷町", "倉敷村");
        assertThat(TownResolver.tokens(List.of("sokcho"), "속초", "US", List.of("시"))).isEmpty();
    }

    @Test
    @DisplayName("행정 이름 앞이 공백·광역 단위일 때만 그 주소로 본다")
    void tokenBoundary() {
        Set<String> kr = Set.of("양주시");
        assertThat(TownResolver.tokenIn("경기도 양주시 백석읍", kr, " ")).isEqualTo("양주시");
        assertThat(TownResolver.tokenIn("경기도 남양주시 화도읍", kr, " ")).isNull();
        Set<String> jp = Set.of("倉敷市");
        assertThat(TownResolver.tokenIn("岡山県倉敷市中央1丁目", jp, " 都道府県郡")).isEqualTo("倉敷市");
        assertThat(TownResolver.tokenIn("岡山県新倉敷市", jp, " 都道府県郡")).isNull();
    }

    @Test
    @DisplayName("한곳에 모인 주소만 마을로 보고, 반경은 분위 거리를 하한·상한 안에서 쓴다")
    void cluster() {
        List<double[]> town = new ArrayList<>();
        for (int i = 0; i < 30; i++) town.add(new double[]{38.20 + i * 0.001, 128.59});
        assertThat(TownResolver.cluster(town)).hasValueSatisfying(at -> {
            assertThat(at[0]).isBetween(38.20, 38.23);
            assertThat(at[2]).isEqualTo(TownResolver.MIN_RADIUS_KM);
        });

        List<double[]> scattered = new ArrayList<>(town.subList(0, 15));
        for (int i = 0; i < 15; i++) scattered.add(new double[]{35.0 + i * 0.01, 127.0});
        assertThat(TownResolver.cluster(scattered)).isEmpty();
        assertThat(TownResolver.cluster(town.subList(0, 5))).isEmpty();

        List<double[]> twoTowns = new ArrayList<>(town);
        for (int i = 0; i < 25; i++) twoTowns.add(new double[]{34.97 + i * 0.001, 128.32});
        twoTowns.addAll(town);
        twoTowns.addAll(town);
        assertThat(TownResolver.cluster(twoTowns)).as("멀리 한 마을만큼 더 있으면 같은 이름 마을이 둘").isEmpty();
    }
}
