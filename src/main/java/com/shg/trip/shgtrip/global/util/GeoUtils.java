package com.shg.trip.shgtrip.global.util;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class GeoUtils {

    private static final double EARTH_RADIUS_KM = 6371.0;

    private GeoUtils() {}

    /**
     * 요소 수가 짝수면 가운데 두 값의 평균이다. 입력은 비어 있지 않아야 한다.
     */
    public static double median(List<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int n = sorted.size();
        if (n % 2 == 1) {
            return sorted.get(n / 2);
        }
        return (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2.0;
    }

    /** 가장 큰 경도 간격에서 원을 펼쳐 날짜변경선 양쪽의 군집도 같은 동네로 본다. */
    public static double medianLongitude(List<Double> values) {
        var sorted = values.stream().sorted().toList();
        int n = sorted.size();
        double gap = 360 + sorted.getFirst() - sorted.getLast();
        int first = 0;
        for (int i = 1; i < n; i++) {
            double nextGap = sorted.get(i) - sorted.get(i - 1);
            if (nextGap > gap) {
                gap = nextGap;
                first = i;
            }
        }
        int lower = first + (n - 1) / 2;
        int upper = first + n / 2;
        double left = sorted.get(lower % n) + (lower >= n ? 360 : 0);
        double right = sorted.get(upper % n) + (upper >= n ? 360 : 0);
        double middle = (left + right) / 2;
        return middle > 180 ? middle - 360 : middle;
    }

    /** 대척점만 있어 중심을 정할 수 없으면 첫 방문지를 검색 기준으로 삼는다. */
    public static double[] sphericalCenter(List<double[]> points) {
        if (points.isEmpty()) return null;
        if (points.size() == 1) return points.getFirst().clone();
        double x = 0, y = 0, z = 0;
        for (double[] point : points) {
            double lat = Math.toRadians(point[0]), lng = Math.toRadians(point[1]);
            x += Math.cos(lat) * Math.cos(lng);
            y += Math.cos(lat) * Math.sin(lng);
            z += Math.sin(lat);
        }
        double horizontal = Math.hypot(x, y);
        if (Math.hypot(horizontal, z) < 1e-10) return points.getFirst().clone();
        return new double[]{Math.toDegrees(Math.atan2(z, horizontal)), Math.toDegrees(Math.atan2(y, x))};
    }

    /** 서쪽 경도가 동쪽보다 크면 날짜변경선을 가로지른다. */
    public record RadiusBounds(double south, double north, double west, double east, double maxHaversine) {}

    public static RadiusBounds radiusBounds(double latitude, double longitude, double radiusKm) {
        double angle = Math.min(Math.PI, radiusKm / EARTH_RADIUS_KM);
        double latDelta = Math.toDegrees(angle);
        double south = Math.max(-90, latitude - latDelta);
        double north = Math.min(90, latitude + latDelta);
        double maxHaversine = Math.pow(Math.sin(angle / 2), 2);
        if (south <= -90 || north >= 90) return new RadiusBounds(south, north, -180, 180, maxHaversine);
        double lngDelta = Math.toDegrees(Math.asin(Math.min(1, Math.sin(angle) / Math.cos(Math.toRadians(latitude)))));
        double west = longitude - lngDelta;
        double east = longitude + lngDelta;
        return new RadiusBounds(south, north, west < -180 ? west + 360 : west,
                east > 180 ? east - 360 : east, maxHaversine);
    }

    /** 두 좌표 간 거리(km). */
    public static double haversine(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        a = Math.clamp(a, 0.0, 1.0);
        return EARTH_RADIUS_KM * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    public static double haversine(double[] a, double[] b) {
        return haversine(a[0], a[1], b[0], b[1]);
    }

    public static boolean isZeroCoord(BigDecimal lat, BigDecimal lng) {
        return lat.compareTo(BigDecimal.ZERO) == 0 && lng.compareTo(BigDecimal.ZERO) == 0;
    }

    // 생성과 ItineraryService(대안 선택 재계산)가 같은 leg 추정을 써야 표시가 어긋나지 않는다.
    /** 직선거리 → 도로거리 환산 계수. 해안도로·중산간 우회를 반영한다. */
    public static final double ROAD_DISTANCE_FACTOR = 1.3;

    /** 이동 구간 추정 결과: 모드/시간(분)/도로거리(km)/비용(원). */
    public record TransportLeg(String mode, int durationMin, BigDecimal distanceKm, BigDecimal cost) {}

    /**
     * 두 좌표 사이 이동 추정. 직선 1km 미만은 도보(~4km/h), 이상은 차량(~40km/h).
     * 비용은 car 선호면 자차/렌터카 유류 추정(~300원/km), 그 외 택시·대중교통 혼합(~800원/km).
     * 시간·비용·표시거리는 도로환산(ROAD_DISTANCE_FACTOR) 기준.
     *
     * @param transportPref "car"이면 유류 단가, 그 외 혼합 단가
     * @return leg 추정. 좌표 불가/비현실 구간(maxLegKm 초과)이면 null
     */
    public static TransportLeg estimateLeg(double[] from, double[] to, String transportPref, double maxLegKm) {
        return estimateLeg(from, to, transportPref, maxLegKm, false);
    }

    /** 공항 연결 구간 평균 속도(km/h, 도로 환산 거리 기준). 고속도로·공항철도라 시내 40km/h로 잡으면 도착일이 1시간 가까이 밀린다. */
    private static final double HUB_TRANSFER_KMH = 60;
    /** 공항 연결 구간 단가(원/km, 도로 환산). 나리타·간사이·타오위안 공항철도 요금 수준이다. */
    private static final long HUB_TRANSFER_WON_PER_KM = 250L;

    /**
     * @param hubTransfer 해외 관문 공항을 오가는 구간이면 true. 택시 단가로 잡으면 나리타 편도가 6만 원이 된다.
     *                    차량 여행은 유류 단가를 그대로 쓴다.
     */
    public static TransportLeg estimateLeg(double[] from, double[] to, String transportPref, double maxLegKm,
                                           boolean hubTransfer) {
        if (from == null || to == null) return null;
        double dist = haversine(from, to);
        if (dist > maxLegKm) return null;
        double roadKm = dist * ROAD_DISTANCE_FACTOR;
        BigDecimal distanceKm = BigDecimal.valueOf(roadKm).setScale(2, java.math.RoundingMode.HALF_UP);
        if (dist < 1.0) {
            return new TransportLeg("WALK", Math.max(1, (int) Math.ceil(roadKm * 15)), distanceKm, BigDecimal.ZERO);
        }
        long wonPerKm = "car".equals(transportPref) ? 300L : hubTransfer ? HUB_TRANSFER_WON_PER_KM : 800L;
        double kmh = hubTransfer ? HUB_TRANSFER_KMH : 40;
        return new TransportLeg("CAR", (int) Math.ceil(roadKm / kmh * 60), distanceKm,
                BigDecimal.valueOf(roadKm * wonPerKm).setScale(0, java.math.RoundingMode.HALF_UP));
    }
}
