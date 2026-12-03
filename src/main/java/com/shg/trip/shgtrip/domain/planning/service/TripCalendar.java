package com.shg.trip.shgtrip.domain.planning.service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Locale;
import java.util.ResourceBundle;

/**
 * 여행지 나라의 시간대와 공휴일. 공휴일 표가 없는 나라는 공휴일 없이 요일 휴무만 본다.
 * 시각은 모두 현지 시각이라 시간대가 틀리면 일출·일몰 판단이 그만큼 밀린다.
 */
final class TripCalendar {

    private static final ResourceBundle COUNTRY_ZONES = ResourceBundle.getBundle(
            "planning.country-time-zones", Locale.ROOT);

    private TripCalendar() {
    }

    /** 일정 데이터가 현지 시간대를 하나로 식별하는 지역만 나라 정책으로 해소한다. */
    static ZoneId zoneOf(String country) {
        if (country == null) return null;
        String key = country.strip().toUpperCase(Locale.ROOT);
        if (COUNTRY_ZONES.containsKey("alias." + key)) key = COUNTRY_ZONES.getString("alias." + key);
        return COUNTRY_ZONES.containsKey(key) ? ZoneId.of(COUNTRY_ZONES.getString(key)) : null;
    }

    /** 운행일의 24시 이후 시각을 보존하며, 두 번 나타나거나 존재하지 않는 벽시각은 추정하지 않는다. */
    static ZonedDateTime atLocalMinute(LocalDate date, int minute, ZoneId zone) {
        if (date == null || zone == null || minute < 0) return null;
        var time = date.atStartOfDay().plusMinutes(minute);
        var offsets = zone.getRules().getValidOffsets(time);
        return offsets.size() == 1 ? ZonedDateTime.ofStrict(time, offsets.getFirst(), zone) : null;
    }

    /** 공휴일 이름. 공휴일이 아니거나 표가 없는 나라면 null. */
    static String holidayName(String country, LocalDate date) {
        return isKorea(country) ? KoreanHolidays.nameOf(date) : null;
    }

    /** 실내 관람 시설 상당수가 쉬는 명절. */
    static boolean museumsClosed(String country, LocalDate date) {
        return isKorea(country) && KoreanHolidays.museumsClosed(date);
    }

    static boolean isKorea(String country) {
        return "KR".equals(normalize(country));
    }

    private static String normalize(String country) {
        return country == null || country.isBlank() ? "KR" : country.trim().toUpperCase(Locale.ROOT);
    }
}
