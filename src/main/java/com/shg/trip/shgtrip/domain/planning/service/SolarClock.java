package com.shg.trip.shgtrip.domain.planning.service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * 일출·일몰 시각(현지 시각, 자정부터 분). NOAA 근사식이라 국내에서 실제와 2~3분 안쪽으로 맞는다.
 * 야외 장소는 해 지기 전, 야경은 해 진 뒤라는 판단이 이 시각에 걸린다.
 */
final class SolarClock {

    private static final double SUN_ALTITUDE = 90.833;

    private SolarClock() {
    }

    static Integer sunset(LocalDate date, double lat, double lon, String country) {
        return eventMinute(date, lat, lon, TripCalendar.zoneOf(country), false);
    }

    static Integer sunrise(LocalDate date, double lat, double lon, String country) {
        return eventMinute(date, lat, lon, TripCalendar.zoneOf(country), true);
    }

    /** 시간대가 없거나 해가 뜨고 지는 사건이 없으면 벽시각을 만들지 않는다. */
    static Integer eventMinute(LocalDate date, double lat, double lon, ZoneId zone, boolean sunrise) {
        if (date == null || zone == null || !Double.isFinite(lat) || !Double.isFinite(lon)
                || Math.abs(lat) > 90 || Math.abs(lon) > 180) return null;
        double hourAngle = hourAngle(date, lat);
        if (!Double.isFinite(hourAngle)) return null;
        long minute = Math.round(720 - 4 * lon - equationOfTime(gamma(date)) + (sunrise ? -4 : 4) * hourAngle);
        var at = date.atStartOfDay(ZoneOffset.UTC).plusMinutes(minute);
        for (int dayOffset : new int[]{0, -1, 1}) {
            var local = at.plusDays(dayOffset).withZoneSameInstant(zone);
            if (date.equals(local.toLocalDate())) return local.getHour() * 60 + local.getMinute();
        }
        return null;
    }

    private static double gamma(LocalDate date) {
        return 2 * Math.PI / 365 * (date.getDayOfYear() - 1);
    }

    private static double equationOfTime(double g) {
        return 229.18 * (0.000075 + 0.001868 * Math.cos(g) - 0.032077 * Math.sin(g)
                - 0.014615 * Math.cos(2 * g) - 0.040849 * Math.sin(2 * g));
    }

    private static double hourAngle(LocalDate date, double lat) {
        double g = gamma(date);
        double decl = 0.006918 - 0.399912 * Math.cos(g) + 0.070257 * Math.sin(g) - 0.006758 * Math.cos(2 * g)
                + 0.000907 * Math.sin(2 * g) - 0.002697 * Math.cos(3 * g) + 0.00148 * Math.sin(3 * g);
        double latRad = Math.toRadians(lat);
        double cos = Math.cos(Math.toRadians(SUN_ALTITUDE)) / (Math.cos(latRad) * Math.cos(decl))
                - Math.tan(latRad) * Math.tan(decl);
        return Math.toDegrees(Math.acos(cos));
    }
}
