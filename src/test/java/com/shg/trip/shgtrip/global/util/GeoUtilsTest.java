package com.shg.trip.shgtrip.global.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * estimateLeg — 일정 생성과 대안 선택 재계산(ItineraryService)이 공유하는
 * 이동 추정 공식. 두 경로의 표시가 어긋나지 않도록 단일 소스로 고정한다.
 */
class GeoUtilsTest {

    private static final double MAX_LEG = 200.0;

    @Test
    void dayAndOvernightCentersKeepBothSidesOfTheDateLineNearby() {
        var west = new double[]{0, 179.99};
        var east = new double[]{0, -179.99};
        var center = GeoUtils.sphericalCenter(List.of(west, east));
        assertThat(GeoUtils.haversine(west, center)).isBetween(1.0, 1.2);
        assertThat(GeoUtils.haversine(east, center)).isBetween(1.0, 1.2);
        assertThat(GeoUtils.sphericalCenter(List.of(new double[]{0, 90}, new double[]{0, -90})))
                .containsExactly(0, 90);
        assertThat(GeoUtils.haversine(-87.5, 0, 87.5, 180)).isBetween(20_010.0, 20_020.0);
        assertThat(Math.abs(GeoUtils.medianLongitude(List.of(-179.99, 179.99)))).isEqualTo(180);
        assertThat(Math.abs(GeoUtils.medianLongitude(List.of(-179.99, 179.99, 0.0)))).isGreaterThan(179);
        assertThat(GeoUtils.medianLongitude(List.of(-3.0, -2.0, 1.0))).isEqualTo(-2);
    }

    @Test
    @DisplayName("1km 미만은 WALK(비용 0), 이상은 CAR")
    void estimateLeg_modeByDistance() {
        // 약 0.5km (위도 0.0045도 ≈ 0.5km)
        GeoUtils.TransportLeg walk = GeoUtils.estimateLeg(
                new double[]{33.500, 126.500}, new double[]{33.5045, 126.500}, "any", MAX_LEG);
        assertThat(walk.mode()).isEqualTo("WALK");
        assertThat(walk.cost().signum()).isZero();

        // 약 11km
        GeoUtils.TransportLeg car = GeoUtils.estimateLeg(
                new double[]{33.500, 126.500}, new double[]{33.600, 126.500}, "any", MAX_LEG);
        assertThat(car.mode()).isEqualTo("CAR");
        assertThat(car.cost().signum()).isPositive();
    }

    @Test
    @DisplayName("car 선호는 유류 단가(300원/km), any는 혼합 단가(800원/km) — car가 더 저렴")
    void estimateLeg_carCheaperThanAny() {
        double[] from = {33.500, 126.500};
        double[] to = {33.600, 126.500}; // ~11km
        GeoUtils.TransportLeg car = GeoUtils.estimateLeg(from, to, "car", MAX_LEG);
        GeoUtils.TransportLeg any = GeoUtils.estimateLeg(from, to, "any", MAX_LEG);
        assertThat(car.cost().longValue()).isLessThan(any.cost().longValue());
    }

    @Test
    @DisplayName("표시 거리는 도로계수 1.3배가 적용된다 (직선보다 큼)")
    void estimateLeg_appliesRoadFactor() {
        double[] from = {33.500, 126.500};
        double[] to = {33.600, 126.500};
        double straight = GeoUtils.haversine(from, to);
        GeoUtils.TransportLeg leg = GeoUtils.estimateLeg(from, to, "any", MAX_LEG);
        assertThat(leg.distanceKm().doubleValue()).isGreaterThan(straight);
        assertThat(leg.distanceKm().doubleValue())
                .isCloseTo(straight * GeoUtils.ROAD_DISTANCE_FACTOR, org.assertj.core.data.Offset.offset(0.05));
    }

    @Test
    @DisplayName("해외 관문 공항 구간은 공항철도 속도·요금으로 잡고, 차량 여행은 유류 단가를 그대로 쓴다")
    void estimateLeg_hubTransfer() {
        double[] narita = {35.772, 140.3929};
        double[] ueno = {35.7138, 139.7773};

        GeoUtils.TransportLeg taxi = GeoUtils.estimateLeg(narita, ueno, "any", MAX_LEG);
        GeoUtils.TransportLeg rail = GeoUtils.estimateLeg(narita, ueno, "any", MAX_LEG, true);
        GeoUtils.TransportLeg car = GeoUtils.estimateLeg(narita, ueno, "car", MAX_LEG, true);

        assertThat(rail.cost().longValue()).isBetween(15_000L, 25_000L).isLessThan(taxi.cost().longValue());
        assertThat(rail.durationMin()).isBetween(60, 90).isLessThan(taxi.durationMin());
        assertThat(car.cost()).isEqualTo(GeoUtils.estimateLeg(narita, ueno, "car", MAX_LEG).cost());
    }

    @Test
    @DisplayName("비현실 구간(상한 초과)은 null 반환")
    void estimateLeg_nullOverMaxLeg() {
        GeoUtils.TransportLeg leg = GeoUtils.estimateLeg(
                new double[]{33.500, 126.500}, new double[]{37.500, 127.000}, "any", MAX_LEG);
        assertThat(leg).isNull();
    }
}
