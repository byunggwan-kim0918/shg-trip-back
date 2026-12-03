package com.shg.trip.shgtrip.domain.planning.service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.regex.Pattern;

/** 상담의 예약 항목에 남은 공항 차량 반납 마감. 공항 좌표는 영업소·주유소의 위치를 보증하지 않는다. */
record AirportCarReturn(LocalTime by) {
    static final String NOTICE_PREFIX = "공항 영업소 차량 반납 마감";
    // 영업소와 주유소가 확정되기 전 확보하는 계획 여유. 실제 주행·대기시간으로 표시하지 않는다.
    private static final int HANDOFF_ALLOWANCE_MINUTES = 60;
    private static final Pattern TIME = Pattern.compile("(?<![\\d:])(?:[01]?\\d|2[0-3]):[0-5]\\d(?![\\d:])");
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern RETURN = Pattern.compile("(?:렌터카|렌트카|차량|대여차).{0,16}반납|반납.{0,16}(?:렌터카|렌트카|차량|대여차)");
    private static final Pattern LAST_DAY = Pattern.compile("마지막\\s*날[^/]{0,50}반납|반납[^/]{0,35}마지막\\s*날");

    static AirportCarReturn fromBooking(String description, LocalDate endDate) {
        if (description == null || endDate == null) return null;
        AirportCarReturn result = null;
        for (String section : description.split(" / ")) {
            if (!section.startsWith("예약: ") || !section.contains("공항") || !RETURN.matcher(section).find()
                    || !(section.contains("마감") || section.contains("까지")) || section.contains("취소")) continue;
            var date = DATE.matcher(section);
            if (date.find() ? !date.group().equals(endDate.toString()) || date.find()
                    : !LAST_DAY.matcher(description).find()) continue;
            var clock = TIME.matcher(section);
            if (!clock.find()) continue;
            String time = clock.group();
            if (clock.find() || result != null) return null;
            result = new AirportCarReturn(LocalTime.of(Integer.parseInt(time.substring(0, time.indexOf(':'))),
                    Integer.parseInt(time.substring(time.indexOf(':') + 1))));
        }
        return result;
    }

    int approachDeadline(int boardingDeadline) {
        return Math.min(boardingDeadline, by.toSecondOfDay() / 60 - HANDOFF_ALLOWANCE_MINUTES);
    }

    boolean tooShortForExtraVisits(int start, int latestLeave, int plannedMealMinutes) {
        return ScheduleTuning.tooShortForSightseeing(latestLeave - start - plannedMealMinutes);
    }

    String notice() {
        return NOTICE_PREFIX + "은 " + by + "예요. 주유·영업소 접근·인수 확인에 계획 여유 "
                + HANDOFF_ALLOWANCE_MINUTES + "분을 잡았어요. 공항 도착 시각과 별도로 주유소·반납 창구 위치와 셔틀을 확인해 주세요.";
    }
}
