package com.shg.trip.shgtrip.domain.planning.service;

import com.shg.trip.shgtrip.domain.planning.dto.TransportRoute;
import com.shg.trip.shgtrip.domain.routing.LegMode;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;

/** 같은 조회 결과를 다른 출발 시각에 표시할 수 있는지 검사한다. 공급자 근거를 새로 확정하지 않는다. */
final class RouteTiming {
    private RouteTiming() {}

    static boolean sameDeparture(TransportRoute route, ZonedDateTime ready) {
        if (ready == null || route.departAt() == null) return false;
        try {
            return ready.toOffsetDateTime().equals(OffsetDateTime.parse(route.departAt()));
        } catch (DateTimeException invalid) {
            return false;
        }
    }

    static int minutes(OffsetDateTime start, OffsetDateTime end) {
        Duration elapsed = Duration.between(start, end);
        long whole = elapsed.toMinutes();
        return Math.toIntExact(whole + (elapsed.minusMinutes(whole).isPositive() ? 1 : 0));
    }

    static int waiting(int minutes, long movingSeconds) {
        return Math.toIntExact(Math.max(0, minutes - movingSeconds / 60));
    }

    record Adjustment(TransportLeg leg, String hold) {}

    static Adjustment adjust(TransportLeg used, ZonedDateTime ready) {
        TransportRoute r = used.route();
        if (!"FOUND".equals(r.status()) || r.unreachable() || r.legs().isEmpty()
                || r.departAt() == null || r.arriveAt() == null)
            return new Adjustment(used, "missing route timing");
        try {
            OffsetDateTime old = OffsetDateTime.parse(r.departAt());
            OffsetDateTime start = ready.toOffsetDateTime();
            if (!old.toLocalDate().equals(start.toLocalDate()) || !old.getOffset().equals(start.getOffset()))
                return new Adjustment(used, "departure date or offset changed");
            OffsetDateTime last = old;
            long moving = 0;
            int boardings = 0;
            for (var part : r.legs()) {
                if (part.mode() == null || part.departAt() == null || part.arriveAt() == null
                        || part.durationSeconds() == null || part.durationSeconds() < 0)
                    return new Adjustment(used, "missing leg timing");
                if (part.requiresBoardingCheck() || part.conditions() != null || Boolean.TRUE.equals(part.realtime()))
                    return new Adjustment(used, "boarding or live check required");
                OffsetDateTime departure = OffsetDateTime.parse(part.departAt());
                OffsetDateTime arrival = OffsetDateTime.parse(part.arriveAt());
                if (departure.isBefore(last) || !departure.plusSeconds(part.durationSeconds()).isEqual(arrival))
                    return new Adjustment(used, "inconsistent leg timing");
                if (LegMode.valueOf(part.mode()).isTransit()) boardings++;
                moving += part.durationSeconds();
                last = arrival;
            }
            if (!old.plusMinutes(used.durationMin()).isEqual(OffsetDateTime.parse(r.arriveAt()))
                    || minutes(old, last) != used.durationMin())
                return new Adjustment(used, "inconsistent route duration");

            TransportRoute shifted;
            int duration = used.durationMin();
            if (boardings > 0) {
                if (r.transfers() == null || r.transfers() != boardings - 1)
                    return new Adjustment(used, "inconsistent transfers");
                // waitMinutes가 없으면 두 끝점의 접근 시간을 따로 계산한 경로일 수 있다.
                if (!("GTFS_SCHEDULE".equals(r.basis()) || "OFFICIAL_SCHEDULE".equals(r.basis()))
                        || !r.basis().equals(r.confidence()) || r.waitMinutes() == null
                        || r.waitMinutes() != waiting(duration, moving))
                    return new Adjustment(used, "schedule or access not verified");
                if (start.isAfter(OffsetDateTime.parse(r.legs().getFirst().departAt())))
                    return new Adjustment(used, "missed access or boarding");
                duration = minutes(start, last);
                if (!start.plusMinutes(duration).isEqual(old.plusMinutes(used.durationMin())))
                    return new Adjustment(used, "unaligned schedule clock");
                shifted = r.waitingFrom(start.toString(), waiting(duration, moving) - r.waitMinutes());
            } else {
                shifted = r.walkAt(ready);
                if (shifted == null) return new Adjustment(used, "not a reusable walking route");
            }
            return new Adjustment(new TransportLeg(used.mode(), duration, used.distanceKm(), used.cost(),
                    shifted.downgraded("departure moved after check")), null);
        } catch (DateTimeException | IllegalArgumentException | ArithmeticException malformed) {
            return new Adjustment(used, "invalid route timing");
        }
    }
}
